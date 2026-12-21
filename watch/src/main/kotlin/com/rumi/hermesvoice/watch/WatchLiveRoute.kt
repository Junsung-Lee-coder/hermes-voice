package com.rumi.hermesvoice.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.HeadsetClassifier
import com.rumi.hermesvoice.core.live.LiveRouteRecovery
import com.rumi.hermesvoice.core.live.LiveRouteRecovery.Action
import com.rumi.hermesvoice.core.live.LiveRouteRecovery.Event
import com.rumi.hermesvoice.core.live.LiveRouteRecovery.Status

internal interface WatchLiveRoute:AutoCloseable { fun open():Boolean; fun valid():Boolean
    fun observeFocus(listener:(Boolean)->Unit) {}
    /** R32: which of its checks made the last [open] return false (the setup observation's step); null when it did not refuse. */
    val refusal:WatchLiveSetupStep? get()=null
}

/** Owns the communication route for the physical output selected when this call opened. */
internal class WatchNativeLiveRoute(private val app: WatchApp, private val lost: () -> Unit) : WatchLiveRoute {
    private val audio = app.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var active = false
    @Volatile private var chosen: AudioEndpoint? = null
    private var speakerRoute = false
    private var transientFocus = false
    @Volatile private var routePaused = false
    private var focusObserver: ((Boolean) -> Unit)? = null
    private var oldMode = audio.mode
    private var oldSpeaker = audio.isSpeakerphoneOn
    private var modeOwned = false
    private var listener: Any? = null
    private var focus: AudioFocusRequest? = null
    private var recovery: LiveRouteRecovery? = null

    private fun AudioDeviceInfo.endpoint() = AudioEndpoint(id, type, address.orEmpty())
    private fun personalOutputs() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.endpoint() }
        .filter(HeadsetClassifier::isPersonalOutput)

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = routeChanged(Event.DEVICES)
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = routeChanged(Event.REMOVED)
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!active || intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            if (speakerRoute) report(Event.NOISY, Action.IGNORED) else routeChanged(Event.NOISY)
        }
    }
    @Volatile private var refusedAt: WatchLiveSetupStep? = null
    override val refusal: WatchLiveSetupStep? get() = refusedAt

    private fun refused(step: WatchLiveSetupStep): Boolean {
        refusedAt = step
        return false
    }

    private fun focusChanged(change: Int) {
        if (!active) return
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> terminate()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val notify = !transientFocus && !routePaused
                transientFocus = true
                if (notify) focusObserver?.invoke(false)
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (transientFocus) {
                if (status() != Status.READY) routeChanged(Event.COMM_MOVED)
                transientFocus = false
                if (active && !routePaused) focusObserver?.invoke(true)
            }
        }
    }

    private fun pauseForRoute(paused: Boolean) {
        routePaused = paused
        if (!transientFocus) focusObserver?.invoke(!paused)
    }

    override fun observeFocus(listener: (Boolean) -> Unit) {
        focusObserver = listener
        if (active && (transientFocus || routePaused)) listener(false)
    }

    override fun open(): Boolean {
        refusedAt = null
        if (app.settings.value.privateAudio) return refused(WatchLiveSetupStep.ROUTE_PRIVATE_SELECTED)
        val personal = personalOutputs().firstOrNull()
        speakerRoute = personal == null
        if (Build.VERSION.SDK_INT < 31 && personal != null) return refused(WatchLiveSetupStep.ROUTE_PERSONAL_OUTPUT)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(::focusChanged, handler)
            .build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return refused(WatchLiveSetupStep.ROUTE_FOCUS_DENIED)
        focus = request
        oldMode = audio.mode
        oldSpeaker = audio.isSpeakerphoneOn
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        modeOwned = true
        var requestedAt: Long? = null
        if (Build.VERSION.SDK_INT >= 31) {
            val target = initialTarget(personal)
            if (target == null) { close(); return refused(WatchLiveSetupStep.ROUTE_NO_DEVICE) }
            if (!audio.setCommunicationDevice(target)) { close(); return refused(WatchLiveSetupStep.ROUTE_DEVICE_REFUSED) }
            requestedAt = SystemClock.uptimeMillis()
            chosen = target.endpoint()
            val changed = AudioManager.OnCommunicationDeviceChangedListener { routeChanged(Event.COMM_MOVED) }
            listener = changed
            audio.addOnCommunicationDeviceChangedListener(app.mainExecutor, changed)
        } else audio.isSpeakerphoneOn = true
        audio.registerAudioDeviceCallback(devices, handler)
        ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        val initialStatus = status()
        val waitingForDevice = initialStatus == Status.MOVED && requestedAt != null
        if (initialStatus != Status.READY && !waitingForDevice) {
            close()
            return refused(WatchLiveSetupStep.ROUTE_NOT_VALID)
        }
        val routeRecovery = LiveRouteRecovery(
            SystemClock::uptimeMillis, { task, delay -> handler.postDelayed(task, delay) }, handler::removeCallbacks,
            ::status, ::reassert, ::pauseForRoute, ::report,
            initialRequestAt = requestedAt
        )
        recovery = routeRecovery
        active = true
        if (waitingForDevice) routeRecovery.check(Event.COMM_MOVED, knownStatus = initialStatus)
        return true
    }

    @android.annotation.TargetApi(31)
    private fun initialTarget(personal: AudioEndpoint?): AudioDeviceInfo? {
        val available = audio.availableCommunicationDevices
        if (personal == null) return available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val candidates = available.filter {
            if (personal.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || HeadsetClassifier.needsCommunicationLink(personal)) {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            } else HeadsetClassifier.outputFamily(it.type) == HeadsetClassifier.outputFamily(personal.type)
        }
        candidates.firstOrNull { personal.sameDevice(it.endpoint()) }?.let { return it }
        if (personal.address.isNotBlank()) {
            val matching = candidates.filter { it.address == personal.address }
            return matching.firstOrNull { it.type == personal.type } ?: matching.firstOrNull()
        }
        return candidates.singleOrNull { it.type == personal.type } ?: candidates.singleOrNull()
    }

    @android.annotation.TargetApi(31)
    private fun attachedTarget(): AudioDeviceInfo? {
        val binding = chosen ?: return null
        val available = audio.availableCommunicationDevices
        return available.firstOrNull { binding.sameDevice(it.endpoint()) }
            ?: available.firstOrNull { binding.samePhysicalDevice(it.endpoint()) }
    }

    private fun status(): Status {
        if (Build.VERSION.SDK_INT < 31) return if (audio.isSpeakerphoneOn) Status.READY else Status.MOVED
        val target = attachedTarget() ?: return Status.REMOVED
        return if (target.id == chosen?.id &&
            audio.communicationDevice?.let { target.endpoint().sameDevice(it.endpoint()) } == true) Status.READY else Status.MOVED
    }

    override fun valid(): Boolean = active && !routePaused && status() == Status.READY

    private fun routeChanged(event: Event) {
        if (!active) return
        recovery?.check(event)
    }

    private fun reassert(): Boolean {
        if (Build.VERSION.SDK_INT < 31) {
            audio.isSpeakerphoneOn = true
            return true
        }
        val target = attachedTarget() ?: return false
        if (runCatching { audio.clearCommunicationDevice() }.isFailure) return false
        runCatching {
            if (audio.setCommunicationDevice(target)) chosen = target.endpoint()
        }
        return true
    }

    private fun report(event: Event, action: Action) {
        Log.i("HermesVoiceRoute", "route_event side=watch kind=${event.label} action=${action.label}")
        if (action == Action.ENDED) terminate()
    }

    private fun terminate() {
        active = false
        recovery?.stop()
        lost()
    }

    override fun close() {
        active = false
        recovery?.stop()
        recovery = null
        routePaused = false
        transientFocus = false
        focusObserver = null
        runCatching { audio.unregisterAudioDeviceCallback(devices) }
        runCatching { app.unregisterReceiver(noisy) }
        if (Build.VERSION.SDK_INT >= 31) {
            (listener as? AudioManager.OnCommunicationDeviceChangedListener)?.let { audio.removeOnCommunicationDeviceChangedListener(it) }
            listener = null
            if (chosen != null) runCatching { audio.clearCommunicationDevice() }
            chosen = null
        } else if (modeOwned && audio.isSpeakerphoneOn) audio.isSpeakerphoneOn = oldSpeaker
        if (modeOwned && audio.mode == AudioManager.MODE_IN_COMMUNICATION) audio.mode = oldMode
        modeOwned = false
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
    }
}
