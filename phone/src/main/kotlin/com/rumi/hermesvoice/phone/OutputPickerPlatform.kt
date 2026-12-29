package com.rumi.hermesvoice.phone

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaRouter2
import android.os.Build
import androidx.core.content.ContextCompat
import com.rumi.hermesvoice.core.headset.OutputKey
import com.rumi.hermesvoice.core.headset.OutputKind

/** A2DP can report connected devices that Android does not expose as routable audio endpoints. */
internal interface OutputPickerPlatform {
    fun watchA2dp(changed: () -> Unit): AutoCloseable
    fun connectedA2dp(): List<OutputKey>
    val supportsSwitcher: Boolean
    fun showOutputSwitcher(): Boolean
}

internal class AndroidOutputPicker(private val context: Context) : OutputPickerPlatform {
    private var profile: BluetoothProfile? = null

    private fun permitted() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // Recheck before each read in case permission was revoked.
    override fun connectedA2dp(): List<OutputKey> {
        if (!permitted()) return emptyList()
        return runCatching {
            profile?.connectedDevices.orEmpty().map { OutputKey(OutputKind.BLUETOOTH, it.address.orEmpty(), it.name.orEmpty()) }
        }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    override fun watchA2dp(changed: () -> Unit): AutoCloseable {
        if (!permitted()) return AutoCloseable {}
        val bluetooth = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return AutoCloseable {}
        val app = context.applicationContext
        var closed = false
        var owned: BluetoothProfile? = null
        fun release(proxy: BluetoothProfile) {
            runCatching { bluetooth.closeProfileProxy(BluetoothProfile.A2DP, proxy) }
        }
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(type: Int, proxy: BluetoothProfile) {
                // Binding is asynchronous. The section can disappear before the first callback.
                if (closed) return release(proxy)
                owned?.takeUnless { it === proxy }?.let(::release)
                owned = proxy
                profile = proxy
                changed()
            }

            override fun onServiceDisconnected(type: Int) {
                if (closed) return
                profile = null
                changed()
            }
        }
        if (!runCatching { bluetooth.getProfileProxy(app, listener, BluetoothProfile.A2DP) }.getOrDefault(false))
            return AutoCloseable {}
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!closed && intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) changed()
            }
        }
        // Bluetooth broadcasts can come from a separate privileged process. Read the proxy, never intent extras.
        val registered = runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
        return AutoCloseable {
            closed = true
            if (registered) runCatching { app.unregisterReceiver(receiver) }
            profile = null
            owned?.let(::release)
            owned = null
        }
    }

    override val supportsSwitcher get() = Build.VERSION.SDK_INT >= 34

    override fun showOutputSwitcher(): Boolean = Build.VERSION.SDK_INT >= 34 && runCatching {
        MediaRouter2.getInstance(context).showSystemOutputSwitcher()
    }.getOrDefault(false)
}
