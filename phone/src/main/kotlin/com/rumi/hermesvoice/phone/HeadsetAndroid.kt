package com.rumi.hermesvoice.phone

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.BluetoothHeadset
import com.rumi.hermesvoice.core.headset.BluetoothHeadset.DeviceClass
import com.rumi.hermesvoice.core.headset.BluetoothHeadset.WatchBasis
import com.rumi.hermesvoice.core.headset.HeadsetClassifier
import com.rumi.hermesvoice.core.headset.CommsLink
import com.rumi.hermesvoice.core.headset.HeadsetDevices
import com.rumi.hermesvoice.core.headset.LinkResult
import com.rumi.hermesvoice.core.headset.OutputKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

internal fun AudioDeviceInfo.headsetEndpoint() = AudioEndpoint(id, type, address.orEmpty(), productName?.toString().orEmpty())

/** The live audio endpoints of this phone (`AudioManager.getDevices`) and their changes (an `AudioDeviceCallback`, main thread). */
class AndroidHeadsetDevices(context: Context) : HeadsetDevices {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val watchers = CopyOnWriteArrayList<() -> Unit>()
    private val nodeRefreshLock = Any()
    @Volatile private var nodeNames = emptySet<String>()
    private var nodeRefreshAt: Long? = null
    private var nodeRefreshPending = false
    private data class CachedClass(val value: DeviceClass, val readAt: Long)
    private val classes = ConcurrentHashMap<String, CachedClass>()
    private val exclusionLock = Any()
    private var lastExcluded = emptySet<AudioEndpoint>()
    private var lastEligibility = emptyMap<Int, Boolean>()
    private var lastCounts = emptyMap<Pair<String, Boolean>, Int>()

    init { refreshNodes(force = true) }

    override fun outputs(): List<AudioEndpoint> = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.headsetEndpoint() }

    override fun inputs(): List<AudioEndpoint> = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).map { it.headsetEndpoint() }

    override fun isWearPeer(key: OutputKey): Boolean {
        refreshNodes()
        return BluetoothHeadset.classifyBluetooth(key.address, key.name, nodeNames, ::deviceClass).watch != null
    }

    override fun isSpeaker(key: OutputKey): Boolean =
        BluetoothHeadset.classifyBluetooth(key.address, key.name, emptySet(), ::deviceClass).deviceClass == DeviceClass.SPEAKER

    override fun headsetExclusions(endpoints: List<AudioEndpoint>): Set<AudioEndpoint> {
        refreshNodes()
        val names = nodeNames
        val decisions = endpoints.mapNotNull { endpoint ->
            BluetoothHeadset.classify(endpoint, names, ::deviceClass)?.let { endpoint to it }
        }.toMap()
        val peers = decisions.filterValues { it.watch != null }
        val identities = peers.keys.map { it.copy(name = "") }.toSet()
        synchronized(exclusionLock) {
            // A fresh lookup can resolve an earlier UNKNOWN without any audio-device
            // event. Re-evaluate subscribers off this stack, using the latest devices.
            val eligibility = decisions.entries.associate { (endpoint, decision) -> endpoint.id to !decision.excluded }
            if (eligibility.any { (id, eligible) -> lastEligibility[id]?.let { it != eligible } == true }) {
                main.post { watchers.forEach { it() } }
            }
            lastEligibility = eligibility
            FieldTrace.current?.let { trace ->
                // Count eligible and excluded endpoints by class, only when the classification changes.
                val counts = endpoints.mapNotNull { endpoint ->
                    val decision = decisions[endpoint]
                    val kind = decision?.deviceClass?.name ?: HeadsetClassifier.outputFamily(endpoint.type)?.name ?: return@mapNotNull null
                    kind.lowercase() to (decision?.excluded != true)
                }.groupingBy { it }.eachCount()
                if (counts != lastCounts) {
                    lastCounts = counts
                    counts.forEach { (key, count) ->
                        trace.event("headset_classified", "class" to key.first, "headset" to key.second, "count" to count)
                    }
                }
            }
            if (lastExcluded != identities) {
                lastExcluded = identities
                val byClass = peers.values.any { it.watch != WatchBasis.NODE }
                val byNode = peers.values.any { it.watch != WatchBasis.CLASS }
                val basis = when {
                    byClass && byNode -> "both"
                    byClass -> "class"
                    byNode -> "node"
                    else -> "none"
                }
                Log.i(ROUTE_TAG, "headset_peer_excluded count=${identities.size} basis=$basis")
            }
        }
        return decisions.filterValues { it.excluded }.keys
    }

    /** Android 10/11 use the install-time Bluetooth permission. Android 12+ requires Nearby devices. */
    @SuppressLint("MissingPermission") // Checked on each decision, including after a permission change.
    private fun deviceClass(address: String): DeviceClass {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_CONNECT
            else Manifest.permission.BLUETOOTH
        val permitted = runCatching {
            ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!permitted) {
            classes.clear()
            return DeviceClass.UNKNOWN
        }
        val now = SystemClock.elapsedRealtime()
        classes[address]?.takeIf { now - it.readAt < CACHE_MS }?.let { return it.value }
        val deviceClass = runCatching {
            app.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)?.bluetoothClass?.deviceClass
        }.getOrNull() ?: return DeviceClass.UNKNOWN
        val value = when (deviceClass) {
            BluetoothClass.Device.WEARABLE_WRIST_WATCH -> DeviceClass.WRIST_WATCH
            BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> DeviceClass.CAR_AUDIO
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> DeviceClass.HANDSFREE
            BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER -> DeviceClass.SPEAKER
            else -> DeviceClass.OTHER
        }
        classes[address] = CachedClass(value, now)
        return value
    }

    private fun refreshNodes(force: Boolean = false) {
        synchronized(nodeRefreshLock) {
            val now = SystemClock.elapsedRealtime()
            if (nodeRefreshPending || (!force && nodeRefreshAt?.let { now - it < CACHE_MS } == true)) return
            nodeRefreshPending = true
        }
        nodeExecutor.execute {
            try {
                Wearable.getNodeClient(app).connectedNodes.addOnCompleteListener(nodeExecutor) { task ->
                    val names = runCatching {
                        if (task.isSuccessful) task.result.map { it.displayName.trim() }.filter { it.isNotEmpty() }.toSet() else null
                    }.getOrNull()
                    finishNodeRefresh(names)
                }
            } catch (_: Exception) {
                finishNodeRefresh(null)
            }
        }
    }

    private fun finishNodeRefresh(names: Set<String>?) {
        val changed = synchronized(nodeRefreshLock) {
            val changed = names != null && names != nodeNames
            if (names != null) nodeNames = names
            nodeRefreshAt = SystemClock.elapsedRealtime()
            nodeRefreshPending = false
            changed
        }
        if (changed) main.post { watchers.forEach { it() } }
    }

    /**
     * Registers the callback for one observer, such as a clip, capture, Settings or the private-output
     * monitor. Closing the handle releases the callback. No polling or background service is needed.
     */
    override fun watch(onChange: () -> Unit): AutoCloseable {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onChange()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onChange()
        }
        audio.registerAudioDeviceCallback(callback, main)
        watchers += onChange
        refreshNodes(force = true)
        return AutoCloseable {
            watchers -= onChange
            audio.unregisterAudioDeviceCallback(callback)
        }
    }

    override fun mediaSilent(endpoint: AudioEndpoint): Boolean = runCatching {
        val applies = if (Build.VERSION.SDK_INT >= 33) {
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            audio.getAudioDevicesForAttributes(media).singleOrNull()?.id == endpoint.id
        } else HeadsetClassifier.isPersonalOutput(endpoint) && endpoint !in headsetExclusions(listOf(endpoint))
        applies && mediaSilent()
    }.getOrDefault(false)

    override fun mediaSilent(): Boolean = runCatching { !audio.isVolumeFixed && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 }.getOrDefault(false)

    private companion object {
        const val CACHE_MS = 30_000L
        const val ROUTE_TAG = "HermesVoiceRoute"
        val nodeExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "HermesWearNodes").apply { isDaemon = true } }
    }
}

/** What the speaker sink needs of a player: a `MediaPlayer` on the phone, a fake in tests. All calls on the main thread. */
interface PlayerPort {
    /**
     * Gives the player its clip without starting it; [play] with the same path then starts it. A clip for one fixed output is
     * opened first: until it has a source, a `MediaPlayer` refuses [setPreferredDevice] and reports no route change
     * (AOSP `mediaplayer.cpp`, NO_INIT). Throws when the source can't be set.
     */
    fun open(path: String) {}

    /** Asks Android to play on the output with [deviceId]; false when there is no such output. Never evidence of routing. */
    fun setPreferredDevice(deviceId: Int): Boolean

    /** The id of the output Android reports the running player is on, or null when it names none (yet). */
    fun routedDeviceId(): Int?

    /** Silences (or restores) the player's own output level; set before [play] it keeps the clip inaudible wherever Android routes it. */
    fun setMuted(muted: Boolean)

    /**
     * Calls [onChange] (main thread) on every output-route change Android reports for this player, and [onNoisy] - a distinct,
     * unconditional loss signal - on a "becoming noisy" broadcast (the personal output was pulled), whatever the readback still
     * says; close the handle to stop. Throws when the subscription cannot be made.
     */
    fun watchRoute(onChange: () -> Unit, onNoisy: () -> Unit): AutoCloseable

    /** Plays [path]; the callbacks end it: exactly one of completed / error. Throws when the source can't be set. */
    fun play(path: String, onStarted: () -> Unit, onCompleted: () -> Unit, onError: (what: Int, extra: Int) -> Unit)

    /** Real players override this to authorize after asynchronous preparation. */
    fun playAuthorized(path: String, authorize: () -> Boolean, onDenied: () -> Unit,
                       onStarted: () -> Unit, onCompleted: () -> Unit, onError: (Int, Int) -> Unit) {
        if (authorize()) play(path, onStarted, onCompleted, onError) else onDenied()
    }

    fun stop()

    fun release()
}

fun interface PlayerFactory {
    fun create(attributes: AudioAttributes): PlayerPort
}

class AndroidPlayer(private val context: Context, attributes: AudioAttributes) : PlayerPort {
    private val player = MediaPlayer()
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private var opened: String? = null

    init {
        player.setAudioAttributes(attributes)
        // The player keeps the CPU awake while it plays, screen on or off.
        player.setWakeMode(context.applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
    }

    override fun open(path: String) {
        player.setDataSource(path)
        opened = path
    }

    override fun setPreferredDevice(deviceId: Int): Boolean {
        val device = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == deviceId } ?: return false
        return player.setPreferredDevice(device)
    }

    override fun routedDeviceId(): Int? = runCatching { player.routedDevice?.id }.getOrNull()

    override fun setMuted(muted: Boolean) {
        val level = if (muted) 0f else 1f
        player.setVolume(level, level)
    }

    override fun watchRoute(onChange: () -> Unit, onNoisy: () -> Unit): AutoCloseable {
        val app = context.applicationContext
        val routing = AudioRouting.OnRoutingChangedListener { onChange() }
        player.addOnRoutingChangedListener(routing, Handler(Looper.getMainLooper()))
        val noisy = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = onNoisy()
        }
        try {
            ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (error: RuntimeException) {
            runCatching { player.removeOnRoutingChangedListener(routing) }
            throw error
        }
        return AutoCloseable {
            runCatching { player.removeOnRoutingChangedListener(routing) }
            runCatching { app.unregisterReceiver(noisy) }
        }
    }

    override fun play(path: String, onStarted: () -> Unit, onCompleted: () -> Unit, onError: (what: Int, extra: Int) -> Unit) =
        playAuthorized(path, { true }, {}, onStarted, onCompleted, onError)

    override fun playAuthorized(path: String, authorize: () -> Boolean, onDenied: () -> Unit,
                                onStarted: () -> Unit, onCompleted: () -> Unit, onError: (Int, Int) -> Unit) {
        player.setOnCompletionListener { onCompleted() }
        player.setOnErrorListener { _, what, extra -> onError(what, extra); true }
        if (opened != path) open(path)
        player.setOnPreparedListener {
            if (authorize()) { it.start(); onStarted() } else onDenied()
        }
        player.prepareAsync()
    }

    override fun stop() {
        runCatching { player.stop() }
    }

    override fun release() {
        runCatching { player.release() }
    }
}

object AndroidPlayers {
    fun factory(context: Context) = PlayerFactory { attributes -> AndroidPlayer(context, attributes) }
}

/** What a recorder needs of the microphone: an `AudioRecord` on the phone, a fake in tests. */
interface RecordPort {
    val initialized: Boolean

    /** Asks Android to record from the input with [deviceId]; false when there is no such input. Never evidence of routing. */
    fun setPreferredDevice(deviceId: Int): Boolean

    /** The id of the input Android reports the running recorder is on, or null when it names none. */
    fun routedDeviceId(): Int?

    /** True when it is recording. */
    fun start(): Boolean

    fun read(buffer: ByteArray, offset: Int, length: Int): Int

    fun stop()

    fun release()
}

fun interface RecordFactory {
    fun create(bufferBytes: Int): RecordPort?
}

@SuppressLint("MissingPermission") // Callers request RECORD_AUDIO first.
class AndroidRecord(context: Context, bufferBytes: Int) : RecordPort {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, bufferBytes)

    override val initialized: Boolean get() = record.state == AudioRecord.STATE_INITIALIZED

    override fun setPreferredDevice(deviceId: Int): Boolean {
        val device = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == deviceId } ?: return false
        return record.setPreferredDevice(device)
    }

    override fun routedDeviceId(): Int? = runCatching { record.routedDevice?.id }.getOrNull()

    override fun start(): Boolean = runCatching { record.startRecording() }.isSuccess && record.recordingState == AudioRecord.RECORDSTATE_RECORDING

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = record.read(buffer, offset, length)

    override fun stop() {
        runCatching { record.stop() }
    }

    override fun release() {
        runCatching { record.release() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
    }
}

object AndroidRecords {
    fun factory(context: Context) = RecordFactory { bufferBytes -> runCatching { AndroidRecord(context, bufferBytes) }.getOrNull() }
}

/**
 * The two-way link a Bluetooth headset microphone needs, owned by the app only for one capture: a communication device on
 * Android 12+, legacy Bluetooth SCO before. It changes the audio mode only when it is MODE_NORMAL (a call or another app's
 * communication mode is never taken over), and on close puts back exactly what it changed. Every wait is bounded by [timeoutMs].
 * Playback never uses it.
 */
class AndroidCommsLink(private val context: Context, private val timeoutMs: Long = LINK_TIMEOUT_MS) : CommsLink {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    @SuppressLint("NewApi")
    override fun acquire(input: AudioEndpoint, onResult: (LinkResult) -> Unit): AutoCloseable {
        val link = Link(onResult)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(app, android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            link.finish(LinkResult.PERMISSION)
            return link
        }
        if (audio.mode != AudioManager.MODE_NORMAL) {
            link.finish(LinkResult.IN_USE)
            return link
        }
        link.takeMode()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) link.startCommunicationDevice(input) else link.startLegacySco()
        return link
    }

    private inner class Link(private val onResult: (LinkResult) -> Unit) : AutoCloseable {
        private var done = false
        private var savedMode: Int? = null
        private var deviceSet = false
        private var scoStarted = false
        private var receiver: BroadcastReceiver? = null
        private var listener: Any? = null
        private val timeout = Runnable { finish(LinkResult.TIMEOUT) }

        fun takeMode() {
            savedMode = audio.mode
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
        }

        @Synchronized
        fun finish(result: LinkResult) {
            if (done) return
            done = true
            main.removeCallbacks(timeout)
            if (result != LinkResult.READY) undo()
            onResult(result)
        }

        @Suppress("NewApi")
        fun startCommunicationDevice(input: AudioEndpoint) {
            // Communication routing takes a SINK handle; AudioRecord's SOURCE id may differ.
            // Match the same Bluetooth family/address, never the first available headset or a speaker.
            val candidates = audio.availableCommunicationDevices.filter { it.isSink && it.type == input.type }
            val exact = if (input.address.isBlank()) emptyList() else candidates.filter { it.address == input.address }
            val device = if (exact.isNotEmpty()) exact.singleOrNull() else candidates.singleOrNull()?.takeIf {
                input.address.isBlank() || it.address.isNullOrBlank()
            }
            if (device == null) return finish(LinkResult.UNAVAILABLE)
            val changed = AudioManager.OnCommunicationDeviceChangedListener { current -> if (current?.id == device.id) main.post { finish(LinkResult.READY) } }
            listener = changed
            audio.addOnCommunicationDeviceChangedListener(ContextCompat.getMainExecutor(app), changed)
            if (!audio.setCommunicationDevice(device)) return finish(LinkResult.UNAVAILABLE)
            deviceSet = true
            if (audio.communicationDevice?.id == device.id) return finish(LinkResult.READY)
            main.postDelayed(timeout, timeoutMs)
        }

        @Suppress("DEPRECATION")
        fun startLegacySco() {
            if (!audio.isBluetoothScoAvailableOffCall) return finish(LinkResult.UNAVAILABLE)
            val scoReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) == AudioManager.SCO_AUDIO_STATE_CONNECTED) finish(LinkResult.READY)
                }
            }
            receiver = scoReceiver
            ContextCompat.registerReceiver(app, scoReceiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED), ContextCompat.RECEIVER_NOT_EXPORTED)
            scoStarted = true
            audio.startBluetoothSco()
            main.postDelayed(timeout, timeoutMs)
        }

        @Synchronized
        override fun close() {
            done = true
            main.removeCallbacks(timeout)
            undo()
        }

        /** Puts back only what this link changed, in reverse order; safe to run twice. */
        @Suppress("NewApi", "DEPRECATION")
        private fun undo() {
            (listener as? AudioManager.OnCommunicationDeviceChangedListener)?.let { runCatching { audio.removeOnCommunicationDeviceChangedListener(it) } }
            listener = null
            if (deviceSet) runCatching { audio.clearCommunicationDevice() }
            deviceSet = false
            if (scoStarted) runCatching { audio.stopBluetoothSco() }
            scoStarted = false
            receiver?.let { runCatching { app.unregisterReceiver(it) } }
            receiver = null
            savedMode?.let { saved -> if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) audio.mode = saved }
            savedMode = null
        }
    }

    companion object {
        const val LINK_TIMEOUT_MS = 4_000L
    }
}
