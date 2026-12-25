package com.rumi.hermesvoice.field

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.diag.DiagConn
import com.rumi.hermesvoice.core.diag.DiagSource
import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.headset.HeadsetClassifier
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import java.io.File

/** Observers only. No device name, address, node id or network identity crosses the storage boundary. */
object AndroidFieldTrace {
    fun install(app: Application, source: DiagSource) {
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        runCatching {
            val trace = FieldTrace(File(app.noBackupFilesDir, "field-trace"), source, SystemClock::elapsedRealtime,
                bootCount = { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) },
                apiStatus = { (it as? ApiException)?.statusCode })
            FieldTrace.current = trace
            trace.submit {
                val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode }.getOrDefault(0)
                trace.event("process_start", "version" to version, "sdk" to Build.VERSION.SDK_INT)
                runCatching { exits(app, trace) }
                runCatching { network(app, trace) }
                runCatching { audio(app, trace) }
                runCatching { peer(app, trace, source) }
            }
        }
    }

    private fun exits(app: Application, trace: FieldTrace) {
        if (Build.VERSION.SDK_INT < 30) return
        val cursor = File(app.noBackupFilesDir, "field-trace-last-exit")
        val since = runCatching { cursor.readText().toLong() }.getOrDefault(0L)
        val history = app.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(app.packageName, 0, 0)
            .filter { it.timestamp > since }.sortedBy { it.timestamp }
        for (exit in history) {
            trace.event("process_exit", "exit_reason" to exit.reason, "status" to exit.status,
                "importance" to exit.importance, "exit_w" to exit.timestamp)
        }
        // Advance only behind the queued exit records.
        history.lastOrNull()?.timestamp?.let { last -> trace.submit { cursor.writeText(last.toString()) } }
    }

    fun connectivity(context: Context): DiagConn = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        when {
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true -> DiagConn.VALIDATED
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true -> DiagConn.UNVALIDATED
            else -> DiagConn.NONE
        }
    }.getOrDefault(DiagConn.UNKNOWN)

    private fun network(app: Application, trace: FieldTrace) {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        var previous: Triple<String, Boolean, Boolean>? = null
        fun report(caps: NetworkCapabilities?) {
            val word = when {
                caps == null -> "none"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
            val state = Triple(word, caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false)
            if (state == previous) return
            previous = state
            trace.transport = word
            trace.event("network", "transport" to word, "validated" to state.second, "metered" to state.third)
        }
        report(manager.getNetworkCapabilities(manager.activeNetwork))
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            override fun onAvailable(network: Network) { current = network }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (network == current) report(caps)
            }
            override fun onLost(network: Network) { if (current == network) { current = null; report(null) } }
        })
    }

    private fun peer(app: Application, trace: FieldTrace, source: DiagSource) {
        val client = Wearable.getCapabilityClient(app)
        val capability = if (source == DiagSource.PHONE) WatchLinkPaths.CAPABILITY_WATCH else WatchLinkPaths.CAPABILITY_PHONE
        var previous: Pair<Boolean, Boolean>? = null
        fun report(info: CapabilityInfo) {
            val value = info.nodes.isNotEmpty() to info.nodes.any { it.isNearby }
            if (value == previous) return
            previous = value
            trace.event("reachability", "reachable" to value.first, "nearby" to value.second)
        }
        client.addListener(CapabilityClient.OnCapabilityChangedListener { report(it) }, capability)
        client.getCapability(capability, CapabilityClient.FILTER_REACHABLE).addOnSuccessListener { if (previous == null) report(it) }
    }

    private fun audio(app: Application, trace: FieldTrace) {
        app.getSystemService(AudioManager::class.java).registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(devices: Array<out AudioDeviceInfo>) = report("audio_added", devices)
            override fun onAudioDevicesRemoved(devices: Array<out AudioDeviceInfo>) = report("audio_removed", devices)
            private fun report(name: String, devices: Array<out AudioDeviceInfo>) {
                for (device in devices) trace.submit {
                    val family = if (device.isSink) HeadsetClassifier.outputFamily(device.type) else HeadsetClassifier.inputFamily(device.type)
                    val code = runCatching { bluetoothClass(app, device) }.getOrNull()
                    trace.event(name, "type" to device.type, "sink" to device.isSink, "source" to device.isSource,
                        "family" to (family?.name?.lowercase() ?: "none"), "bt_class" to code,
                        "watch_class" to (code == BluetoothClass.Device.WEARABLE_WRIST_WATCH),
                        "car_class" to (code == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO || code == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE))
                }
            }
        }, null)
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothClass(app: Application, device: AudioDeviceInfo): Int? {
        if (Build.VERSION.SDK_INT < 31 || app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
        val address = device.address?.takeIf { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it.uppercase()) } ?: return null
        return app.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address.uppercase())?.bluetoothClass?.deviceClass
    }
}
