package com.rumi.hermesvoice.phone.live

import android.content.*
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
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
    private var chosen: Int? = null
    private var previousDevice: AudioDeviceInfo? = null
    private var privateId: Int? = null
    private var privateAddress: String = ""
    @Volatile private var active = false
    /** Read by this call's private output on its audio thread. */
    @Volatile private var focusHeld = false
    @Volatile private var focusPaused = false
    private var focusObserver: ((Boolean) -> Unit)? = null
    private val hold = object : LiveFocusHold {
        override fun held() = active && focusHeld
        override fun paused() = active && focusPaused
    }
    private var modeOwned = false
    private var communicationListener: Any? = null
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = deviceSetChanged(LiveAudioTrace.Signal.ROUTE_DEVICES)
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = deviceSetChanged(LiveAudioTrace.Signal.ROUTE_DEVICES)
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            val acting = active
            trace?.signal(LiveAudioTrace.Signal.ROUTE_NOISY, active = acting)
            if (acting) lost()
        }
    }
    /** A device change ends this call only when it leaves the route invalid, as before; one reaching a closed route is stale. */
    private fun deviceSetChanged(signal: LiveAudioTrace.Signal) {
        if (!active) { trace?.signal(signal, active = false); return }
        if (!valid()) { trace?.signal(signal, active = true); lost() }
    }
    /** Only a temporary interruption's matching gain can offer this still-open call a resume;
     * the controller revalidates intent, account and permissions before using it. */
    private fun focusChanged(change: Int) {
        val loss = change == AudioManager.AUDIOFOCUS_LOSS
        val temporary = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        val acting = active
        // The cause is recorded before the lost focus is published to the call's output: an output write that sees the loss can then never be
        // recorded as the call's first cause instead. Recording is bounded and in memory; the refusal and teardown below are unchanged.
        trace?.signal(LiveAudioTrace.Signal.ROUTE_FOCUS, change, active = acting, loss = loss)
        // R146 F5: a borrower reads held() and then paused(); a temporary loss publishes paused BEFORE it clears held, so no write can see
        // the focus neither held nor paused and refuse as a terminal loss. A permanent loss below still clears both and ends the call.
        if (temporary && acting) focusPaused = true
        if (loss || temporary) focusHeld = false
        if (temporary && acting) focusObserver?.invoke(false)
        if (loss) focusPaused = false
        if (loss && acting) lost()
        if (change == AudioManager.AUDIOFOCUS_GAIN && acting && focusPaused) {
            focusHeld = true; focusPaused = false; focusObserver?.invoke(true)
        }
    }
    override fun open(): Boolean {
        val personal = app.headset.output()
        privateId = personal?.id
        privateAddress=personal?.address.orEmpty()
        // PhoneDeviceLiveTransport uses zero-level per-AudioTrack confirmation for private output,
        // independently of whether that media sink has a communication input (including A2DP).
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change -> focusChanged(change) }, main).build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { trace?.step(LiveAudioTrace.Step.ROUTE_FOCUS_REFUSED); return false }
        focus = request; focusHeld = true; trace?.step(LiveAudioTrace.Step.ROUTE_FOCUS_GRANTED)
        previousMode = audio.mode; previousSpeaker = audio.isSpeakerphoneOn
        if(personal==null){audio.mode = AudioManager.MODE_IN_COMMUNICATION;modeOwned=true}
        if (personal==null && Build.VERSION.SDK_INT >= 31) {
            previousDevice = audio.communicationDevice
            val target = if (personal == null) audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                else audio.availableCommunicationDevices.firstOrNull { it.id == personal.id ||
                    (it.type == personal.type && it.address == personal.address && personal.address.isNotBlank()) }
            if (target == null || !audio.setCommunicationDevice(target)) { close(); return false }
            chosen = target.id
            val listener = AudioManager.OnCommunicationDeviceChangedListener { deviceSetChanged(LiveAudioTrace.Signal.ROUTE_COMMUNICATION_DEVICE) }
            audio.addOnCommunicationDeviceChangedListener(app.mainExecutor, listener); communicationListener = listener
        } else if(personal==null) audio.isSpeakerphoneOn = true
        active = true
        audio.registerAudioDeviceCallback(devices, main)
        androidx.core.content.ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        return true
    }
    /** This call's focus while this route holds it: lent to the call's own private output so it never makes a second request. */
    override fun focusHold(): LiveFocusHold = hold
    override fun observeFocus(listener: (Boolean) -> Unit) {
        focusObserver = listener
        if (active && focusPaused) listener(false)
    }
    override fun valid(): Boolean {
        if (!active) return false
        if (privateId != null && app.headset.output()?.id != privateId) {
            val current=app.headset.output()?:return false
            if(Build.VERSION.SDK_INT<31||privateAddress.isBlank()||current.address!=privateAddress||audio.communicationDevice?.id!=current.id)return false
        }
        if (privateId == null && app.headset.output() != null) return false // a new private policy requires a new explicit call.
        if(privateId!=null)return true // actual private AudioTrack readback is mandatory before nonzero PCM
        return if (Build.VERSION.SDK_INT >= 31) audio.communicationDevice?.id == chosen else privateId == null && audio.isSpeakerphoneOn
    }
    override fun close() {
        active = false; focusHeld = false; focusPaused = false; focusObserver = null
        runCatching { audio.unregisterAudioDeviceCallback(devices) }
        runCatching { app.unregisterReceiver(noisy) }
        if (Build.VERSION.SDK_INT >= 31) {
            (communicationListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let { audio.removeOnCommunicationDeviceChangedListener(it) }
            communicationListener = null
            if (chosen!=null) runCatching { audio.clearCommunicationDevice() } // OUR accepted request, including a not-yet-active one
            chosen=null
        } else if (audio.isSpeakerphoneOn) audio.isSpeakerphoneOn = previousSpeaker
        if (modeOwned && audio.mode == AudioManager.MODE_IN_COMMUNICATION) audio.mode = previousMode
        modeOwned=false
        focus?.let { audio.abandonAudioFocusRequest(it); trace?.step(LiveAudioTrace.Step.ROUTE_FOCUS_ABANDONED) }; focus = null
    }
}
