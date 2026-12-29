package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.headset.VoiceRoute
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
import com.rumi.hermesvoice.core.live.LiveRouteRecovery
import com.rumi.hermesvoice.core.live.LiveRouteRecovery.Action
import com.rumi.hermesvoice.core.live.LiveRouteRecovery.Event
import com.rumi.hermesvoice.core.live.LiveRouteRecovery.Status
import com.rumi.hermesvoice.phone.PhoneApp

/** A call's audio focus as its one owner holds it now: requested and granted for exactly that call and neither lost nor given back since.
 *  A borrower plays only while [held] and never requests or abandons that focus itself. */
fun interface LiveFocusHold {
    fun held(): Boolean
    /** Temporarily withheld by Android, not a terminal route loss. Borrowers must be quiet. */
    fun paused(): Boolean = false
}

/** Owns only this call's focus/mode/device. Private admission never falls back to a public output. */
class LiveAudioRoute internal constructor(private val app: PhoneApp, private val lost: () -> Unit, private val trace: LiveAudioTrace? = null) : LiveRoute {
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var focus: AudioFocusRequest? = null
    private var previousMode = audio.mode
    private var previousSpeaker = audio.isSpeakerphoneOn
    @Volatile private var chosen: AudioEndpoint? = null
    private var privateOutput: AudioEndpoint? = null
    private var headsetEnabledAtOpen = false
    private var transientFocus = false
    @Volatile private var routePaused = false
    @Volatile private var active = false
    /** Read by this call's private output on its audio thread. */
    @Volatile private var focusHeld = false
    @Volatile private var focusPaused = false
    private var focusObserver: ((Boolean) -> Unit)? = null
    private val hold = object : LiveFocusHold {
        override fun held() = active && focusHeld && !routePaused
        override fun paused() = active && (focusPaused || routePaused)
    }
    private var modeOwned = false
    private var communicationListener: Any? = null
    private var recovery: LiveRouteRecovery? = null
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = routeChanged(Event.REMOVED)
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = routeChanged(Event.DEVICES)
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            when {
                active && privateOutput == null -> report(Event.NOISY, Action.IGNORED)
                active && status() == Status.POLICY_CHANGED -> report(Event.NOISY, Action.ENDED)
                else -> routeChanged(Event.NOISY)
            }
        }
    }

    private fun Event.signal() = when (this) {
        Event.COMM_MOVED -> LiveAudioTrace.Signal.ROUTE_COMMUNICATION_DEVICE
        Event.NOISY -> LiveAudioTrace.Signal.ROUTE_NOISY
        Event.DEVICES, Event.REMOVED -> LiveAudioTrace.Signal.ROUTE_DEVICES
    }

    private fun routeChanged(event: Event) {
        if (!active) {
            trace?.signal(event.signal(), active = false)
            return
        }
        recovery?.check(event)
    }

    private fun report(event: Event, action: Action) {
        Log.i("HermesVoiceRoute", "route_event side=phone kind=${event.label} action=${action.label}")
        if (action == Action.ENDED) {
            trace?.signal(event.signal(), active = true)
            terminate()
        }
    }

    /** The controller revalidates intent, account and permissions before resuming media. */
    private fun focusChanged(change: Int) {
        val loss = change == AudioManager.AUDIOFOCUS_LOSS
        val temporary = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        val acting = active
        trace?.signal(LiveAudioTrace.Signal.ROUTE_FOCUS, change, active = acting, loss = loss)
        if (!acting) return
        // A borrower reads held() before paused(). Publish the pause before clearing held.
        if (temporary) focusPaused = true
        if (loss || temporary) focusHeld = false
        if (temporary && !transientFocus) {
            transientFocus = true
            if (!routePaused) focusObserver?.invoke(false)
        }
        if (loss) {
            focusPaused = false
            active = false
            recovery?.stop()
        }
        if (loss && acting) lost()
        if (change == AudioManager.AUDIOFOCUS_GAIN && transientFocus) {
            if (privateOutput == null && status() != Status.READY) routeChanged(Event.COMM_MOVED)
            transientFocus = false
            if (active) {
                focusHeld = true
                focusPaused = false
                if (!routePaused) focusObserver?.invoke(true)
            }
        }
    }

    private fun pauseForRoute(paused: Boolean) {
        routePaused = paused
        if (!transientFocus) focusObserver?.invoke(!paused)
    }

    override fun open(): Boolean {
        headsetEnabledAtOpen = app.headset.enabled
        val output = app.headset.route()
        if (output is VoiceRoute.Blocked) return false
        privateOutput = output.privateEndpoint
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(::focusChanged, main)
            .build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            trace?.step(LiveAudioTrace.Step.ROUTE_FOCUS_REFUSED)
            return false
        }
        focus = request
        focusHeld = true
        trace?.step(LiveAudioTrace.Step.ROUTE_FOCUS_GRANTED)
        previousMode = audio.mode
        previousSpeaker = audio.isSpeakerphoneOn
        var requestedAt: Long? = null
        // Private PCM still requires AudioTrack readback before any audible write.
        if (privateOutput == null) {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            modeOwned = true
            if (Build.VERSION.SDK_INT >= 31) {
                val target = audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (target == null || !audio.setCommunicationDevice(target)) { close(); return false }
                requestedAt = SystemClock.uptimeMillis()
                chosen = target.endpoint()
                val listener = AudioManager.OnCommunicationDeviceChangedListener { routeChanged(Event.COMM_MOVED) }
                audio.addOnCommunicationDeviceChangedListener(app.mainExecutor, listener)
                communicationListener = listener
            } else audio.isSpeakerphoneOn = true
        }
        recovery = LiveRouteRecovery(
            SystemClock::uptimeMillis, { task, delay -> main.postDelayed(task, delay) }, main::removeCallbacks,
            ::status, ::reassert, ::pauseForRoute, ::report,
            initialRequestAt = requestedAt
        )
        active = true
        audio.registerAudioDeviceCallback(devices, main)
        ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        return true
    }

    override fun focusHold(): LiveFocusHold = hold

    override fun observeFocus(listener: (Boolean) -> Unit) {
        focusObserver = listener
        if (hold.paused()) listener(false)
    }

    private fun AudioDeviceInfo.endpoint() = AudioEndpoint(id, type, address.orEmpty())

    @android.annotation.TargetApi(31)
    private fun attachedSpeaker(): AudioDeviceInfo? {
        val binding = chosen ?: return null
        return audio.availableCommunicationDevices.firstOrNull { binding.samePhysicalDevice(it.endpoint()) }
    }

    private fun status(): Status {
        if (app.headset.enabled != headsetEnabledAtOpen) return Status.POLICY_CHANGED
        val bound = privateOutput
        if (bound != null) {
            if (app.headset.connected(bound)) return Status.READY
            // The private transport and PCM cannot rebind after the selected output disappears.
            val selected = app.headset.route().privateEndpoint ?: return Status.POLICY_CHANGED
            if (bound.samePhysicalDevice(selected)) return Status.READY
            if (bound.address.isBlank() || bound.address != selected.address) return Status.POLICY_CHANGED
            return if (bound.id == selected.id ||
                (Build.VERSION.SDK_INT >= 31 && audio.communicationDevice?.id == selected.id)) Status.READY else Status.MOVED
        }
        if (Build.VERSION.SDK_INT < 31) return if (audio.isSpeakerphoneOn) Status.READY else Status.MOVED
        val target = attachedSpeaker() ?: return Status.REMOVED
        return if (target.id == chosen?.id && audio.communicationDevice?.id == target.id) Status.READY else Status.MOVED
    }

    override fun valid(): Boolean = active && !routePaused && status() == Status.READY

    private fun reassert(): Boolean {
        if (privateOutput != null) return false
        if (Build.VERSION.SDK_INT < 31) {
            audio.isSpeakerphoneOn = true
            return true
        }
        val target = attachedSpeaker() ?: return false
        if (runCatching { audio.clearCommunicationDevice() }.isFailure) return false
        runCatching {
            if (audio.setCommunicationDevice(target)) chosen = target.endpoint()
        }
        return true
    }

    private fun terminate() {
        active = false
        focusHeld = false
        recovery?.stop()
        lost()
    }

    override fun close() {
        active = false
        recovery?.stop()
        LiveStartTiming.after("route_recovery_stopped")
        recovery = null
        focusHeld = false
        focusPaused = false
        transientFocus = false
        routePaused = false
        focusObserver = null
        runCatching { audio.unregisterAudioDeviceCallback(devices) }
        LiveStartTiming.after("route_device_callback_unregistered")
        runCatching { app.unregisterReceiver(noisy) }
        LiveStartTiming.after("route_receiver_unregistered")
        if (Build.VERSION.SDK_INT >= 31) {
            (communicationListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let { audio.removeOnCommunicationDeviceChangedListener(it) }
            LiveStartTiming.after("route_communication_listener_removed")
            communicationListener = null
            if (chosen != null) runCatching { audio.clearCommunicationDevice() }
            LiveStartTiming.after("route_communication_device_cleared")
            chosen = null
        } else if (modeOwned && audio.isSpeakerphoneOn) audio.isSpeakerphoneOn = previousSpeaker
        if (modeOwned && audio.mode == AudioManager.MODE_IN_COMMUNICATION) audio.mode = previousMode
        LiveStartTiming.after("route_audio_mode_restored")
        modeOwned = false
        focus?.let { audio.abandonAudioFocusRequest(it); trace?.step(LiveAudioTrace.Step.ROUTE_FOCUS_ABANDONED) }
        LiveStartTiming.after("route_focus_abandoned")
        focus = null
    }
}
