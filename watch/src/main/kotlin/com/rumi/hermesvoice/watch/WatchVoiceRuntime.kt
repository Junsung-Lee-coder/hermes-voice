package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.core.content.ContextCompat
import com.rumi.hermesvoice.core.audio.CaptureEnd
import com.rumi.hermesvoice.core.audio.PcmCaptureLoop
import com.rumi.hermesvoice.core.audio.SilenceEndpoint
import com.rumi.hermesvoice.core.background.BackgroundNotice
import com.rumi.hermesvoice.core.background.BackgroundPort
import com.rumi.hermesvoice.core.background.BackgroundSession
import com.rumi.hermesvoice.core.background.BackgroundStatus
import com.rumi.hermesvoice.core.background.HoldReason
import com.rumi.hermesvoice.core.background.NotificationCapability
import com.rumi.hermesvoice.core.background.WatchVoiceCoordinator
import com.rumi.hermesvoice.core.background.WatchVoiceHost
import com.rumi.hermesvoice.core.background.WatchVoiceStatus
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.WakeArmInputs
import com.rumi.hermesvoice.core.wake.WakeBlock
import com.rumi.hermesvoice.core.wake.WakeClaimMessage
import com.rumi.hermesvoice.core.wake.WakeClaimPort
import com.rumi.hermesvoice.core.wake.WakeContract
import com.rumi.hermesvoice.core.wake.WakeDevicePort
import com.rumi.hermesvoice.core.wake.WakeLoop
import com.rumi.hermesvoice.core.wake.WakePresence
import com.rumi.hermesvoice.core.watchlink.CaptureCoordinator
import com.rumi.hermesvoice.core.watchlink.CapturePort
import com.rumi.hermesvoice.core.watchlink.CaptureStop
import com.rumi.hermesvoice.core.watchlink.HapticEvent
import com.rumi.hermesvoice.core.watchlink.TurnTrigger
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The Watch's one voice runtime, owned by the application: the wake flow ([WakeController]), the
 * capture lifecycle ([CaptureCoordinator]), the recorder, the wake claim and their timers. The
 * activity only shows its state and forwards taps and its own lifecycle; [WatchVoiceService] only
 * keeps the process in the foreground-service state. Nothing here is created per activity, so
 * showing, hiding or recreating the screen never adds a second listener or recorder.
 *
 * Without a background session the foreground-only rules hold (one wake window per show; leaving
 * the screen ends listening and any recording unsent). While a session the user started from the
 * visible app has its microphone armed, listening, recording and sending continue with the app
 * hidden and the screen off. Every decision about the session, its microphone and its CPU holds is
 * the tested [WatchVoiceCoordinator]'s; this class supplies the platform facts and does what it
 * decides. All calls are on the main thread.
 */
class WatchVoiceRuntime(private val app: WatchApp) {
    private val handler = Handler(Looper.getMainLooper())

    /** The Android recorder of the active capture; the lifecycle itself lives in [captures]. */
    private var recorder: WatchCapture? = null
    private val captures: CaptureCoordinator by lazy { CaptureCoordinator(capturePort) }

    private val _wakeListening = MutableStateFlow(false)
    val wakeListening: StateFlow<Boolean> = _wakeListening
    private val _wakeUnavailable = MutableStateFlow(false)
    val wakeUnavailable: StateFlow<Boolean> = _wakeUnavailable
    private val _keepScreenOn = MutableStateFlow(false)

    /** The visible activity keeps the screen on while recording, and while a foreground-only window listens; never for a whole background session. */
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn

    /** The wake claim of the hands-free capture in progress ("Both"), and of a recognized request being sent. */
    private var captureClaimId: String? = null
    private var recognizedClaimId: String? = null
    private var endedTrigger: TurnTrigger? = null
    private var talkPending = false

    /** R37: the user's Stop ([stopBackground]) is under way. */
    private var stopping = false

    private val handoffRunnable: Runnable = Runnable {
        if (!wake.wake.onHandoffDue(captureIdle = captures.activeId == null)) {
            Log.i(TAG, "wake handoff dropped gen=${wake.wake.generation}")
        }
    }
    private val claimTimer: Runnable = Runnable { wake.wake.onClaimTimer() }
    private val talkAfterRelease: Runnable = Runnable {
        talkPending = false
        if (presence.present && captures.activeId == null) startCapture(TurnTrigger.PUSH_TO_TALK)
    }

    /** The platform alarm that backs the idle gap between two windows (no wake lock is held in it). */
    private val standbyAlarm = StandbyScheduler(app)

    /** A gap is scheduled and not yet run: the handler and the alarm both carry it, and whichever comes first runs it once. */
    private var rearmScheduled = false

    /** The next window of an armed session. The Phone's reachability is the cached, event-driven fact, never queried here. */
    private val rearmRunnable: Runnable = Runnable {
        if (!rearmScheduled) return@Runnable
        rearmScheduled = false
        standbyAlarm.cancel()
        coordinator.onRearmDue()
    }

    /** The platform alarm of the gap was delivered (the handler may not have run: the CPU slept). A stale or repeated one does nothing. */
    fun onRearmAlarm() {
        handler.removeCallbacks(rearmRunnable)
        rearmRunnable.run()
    }

    /**
     * "Both": the Watch asks the Phone, the only coordinator, over the Data Layer before it records
     * or sends a wake request. No answer in time fails closed (see [WakeController.wake]).
     */
    private val claimPort: WakeClaimPort = object : WakeClaimPort {
        override fun newClaimId(): String = "w-" + UUID.randomUUID().toString()
        override fun epoch(): Long = app.wakeEpoch
        override fun request(claimId: String, settingsRevision: Long, generation: Long, epoch: Long) =
            app.sendWakeClaim(WakeClaimMessage(WakeClaimMessage.Op.CLAIM, claimId, settingsRevision, generation, epoch))
        override fun renew(claimId: String) = app.sendWakeClaim(WakeClaimMessage(WakeClaimMessage.Op.RENEW, claimId))
        override fun release(claimId: String) = app.sendWakeClaim(WakeClaimMessage(WakeClaimMessage.Op.RELEASE, claimId))

        override fun scheduleTimer(delayMs: Long) {
            handler.removeCallbacks(claimTimer)
            handler.postDelayed(claimTimer, delayMs)
        }

        override fun cancelTimer() = handler.removeCallbacks(claimTimer)
    }

    /** What the shared wake flow ([WakeController.wake]) does on this Watch. */
    private val wakePort: WakeDevicePort = object : WakeDevicePort {
        override fun windowChanged(open: Boolean) {
            _wakeListening.value = open
            if (open) _wakeUnavailable.value = false
            updateKeepScreenOn()
        }

        override fun scheduleHandoff(delayMs: Long) {
            // Give the recognizer's microphone a moment to be released before our recorder opens it.
            handler.removeCallbacks(handoffRunnable)
            handler.postDelayed(handoffRunnable, delayMs)
        }

        override fun cancelHandoff() = handler.removeCallbacks(handoffRunnable)

        override fun startRequestCapture(silenceMs: Long): Boolean = startRequestCapture(silenceMs, null)

        override fun startRequestCapture(silenceMs: Long, claimId: String?): Boolean {
            if (!hasMic()) {
                Log.i(TAG, "wake handoff refused reason=microphone_permission")
                app.notice("Watch microphone permission is required")
                return false
            }
            Log.i(TAG, "wake handoff contract=SECOND_UTTERANCE visible=${presence.visible} armed=${presence.armed} live=${app.settings.value.watchLiveEnabled}")
            captureClaimId = claimId
            return startCapture(TurnTrigger.WAKE_PHRASE, silenceMs).also { if (!it) captureClaimId = null }
        }

        override fun cancelRequestCapture(reason: String) {
            val active = recorder?.takeIf { it.trigger == TurnTrigger.WAKE_PHRASE } ?: return
            Log.i(TAG, "hands-free capture cancelled reason=$reason (not sent)")
            end(active.turnId, CaptureStop.LIFECYCLE)
        }

        override fun sendRecognized(request: String) = sendRecognized(request, null)

        override fun sendRecognized(request: String, claimId: String?) {
            Log.i(TAG, "wake handoff contract=RECOGNIZED_REQUEST visible=${presence.visible} armed=${presence.armed} live=${app.settings.value.watchLiveEnabled}")
            if (app.settings.value.watchLiveEnabled) { app.live.start(request, wakeTurn = true, wakeClaimId = claimId); return }
            // The recognizer's FINAL result had the request after a leading wake phrase: send it whole.
            val turnId = app.newTurn(TurnTrigger.WAKE_PHRASE)
            if (turnId == null) {
                // Busy meanwhile: say so instead of dropping it silently, and give the claim back.
                claimId?.let { app.sendWakeClaim(WakeClaimMessage(WakeClaimMessage.Op.RELEASE, it)) }
                return onWakeClosed("unfinished_request")
            }
            recognizedClaimId = claimId
            captures.sendRecognized(turnId, request)
        }

        override fun closed(reason: String) {
            Log.i(TAG, "wake window closed reason=$reason")
            onWakeClosed(reason)
        }

        override fun handoffBlocked(reason: String) {
            Log.i(TAG, "wake handoff refused reason=$reason visible=${presence.visible} armed=${presence.armed}")
        }

        // Platform facts only; the coordinator's port decides presence (visible, or an armed session).
        override fun armInputs() = WakeArmInputs(
            enabled = true,
            resumed = false,
            interactive = app.getSystemService(PowerManager::class.java)?.isInteractive == true && displayFullyOn(),
            ambient = false,
            permission = hasMic(),
            microphoneMuted = app.getSystemService(AudioManager::class.java)?.isMicrophoneMute == true,
            // R36: a Watch Live call being set up (pending) owns the microphone and audio route as much as an active one, as the
            // Live-state busy signal and reply playback already treat it: no wake window opens for either, a due gap re-arm included.
            // R37: nor while the user's Stop is under way.
            talkIdle = !stopping && app.talk.value.canArmWakePhrase && !app.live.state.value.let { it.active || it.pending },
            phoneReachable = app.phoneReachable.value,
            nowMs = SystemClock.elapsedRealtime(),
            cooldownUntilMs = cooldownUntilMs(),
            generation = 0,
            lastArmedGeneration = null,
        )

        override fun armBlocked(source: String, block: WakeBlock) {
            if (block != WakeBlock.DISABLED) Log.i(TAG, "wake window blocked source=$source reason=$block")
        }
    }

    private val capturePort: CapturePort = object : CapturePort {
        override fun stopRecorder(captureId: String, reason: CaptureStop): ByteArray? {
            val active = recorder?.takeIf { it.turnId == captureId }
            endedTrigger = active?.trigger
            recorder = null
            val wav = active?.stop()
            // CAPTURE is let go after the recording was handed on (upload) or dropped (discard): its successor holds first.
            active?.stats()?.let { stats ->
                // Aggregates only (no audio): proves whether the microphone delivered real, non-silent PCM.
                Log.i(TAG, "watch mic captured turn=${captureId.take(12)} trigger=${active.trigger} end=$reason " +
                    "pcm_bytes=${stats.pcmBytes} peak=${stats.peak} rms=${stats.rms} speech=${stats.speech} wav=${wav != null}" +
                    (if (stats.silenceMs >= 0) " vad_silence_ms=${stats.silenceMs} speech_end_ms=${stats.speechEndMs} " +
                        "end_ms=${stats.endMs} trailing_ms=${if (stats.speechEndMs >= 0) stats.endMs - stats.speechEndMs else -1}" else ""))
            }
            updateKeepScreenOn()
            return wav
        }

        override fun haptic(event: HapticEvent) {
            Log.i(TAG, "haptic $event")
            app.haptic(event)
        }

        override fun cue(line: String) = app.cue(line)
        override fun upload(captureId: String, trigger: TurnTrigger, wav: ByteArray) {
            val claimId = captureClaimId.takeIf { trigger == TurnTrigger.WAKE_PHRASE }
            if (trigger == TurnTrigger.WAKE_PHRASE) {
                captureClaimId = null
                wake.wake.onRequestCaptureEnded(sent = true)
            }
            app.upload(captureId, trigger, wav, claimId)
            app.holds.release(HoldReason.CAPTURE)
        }

        override fun uploadRecognized(turnId: String, text: String) = app.uploadRecognized(turnId, text, recognizedClaimId)

        override fun discard(message: String) {
            Log.i(TAG, "capture discarded: $message")
            if (endedTrigger == TurnTrigger.WAKE_PHRASE) {
                captureClaimId = null
                wake.wake.onRequestCaptureEnded(sent = false)
            }
            app.discard(message)
            app.holds.release(HoldReason.CAPTURE)
        }
    }

    private val host = object : WatchVoiceHost {
        override fun microphonePermission() = hasMic()
        override fun notifications() = notificationCapability()
        override fun recognizerAvailable() = wake.recognizerAvailable()
        override fun settings(): WatchSettings = app.settings.value

        override fun scheduleRearm(delayMs: Long) {
            Log.i(TAG, "wake window re-arms in $delayMs ms (background session)")
            rearmScheduled = true
            handler.removeCallbacks(rearmRunnable)
            handler.postDelayed(rearmRunnable, delayMs)
            standbyAlarm.schedule(delayMs)
        }

        override fun cancelRearm() {
            rearmScheduled = false
            handler.removeCallbacks(rearmRunnable)
            standbyAlarm.cancel()
        }

        override fun recordingActive(): Boolean = captures.activeId != null || talkPending

        override fun cancelCapture(reason: String) {
            captures.activeId?.let { end(it, CaptureStop.LIFECYCLE) }
        }

        override fun post(block: () -> Unit) {
            handler.post(block)
        }

        override fun statusChanged(status: WatchVoiceStatus) {
            Log.i(TAG, "background session wanted=${status.session.wanted} running=${status.session.running} " +
                "microphone=${status.session.microphone} notice=${status.session.notice} loop=${status.loop} notification=${status.notification}")
            _voiceStatus.value = status
            _background.value = status.session
            updateKeepScreenOn()
            WatchVoiceService.running?.refresh(status)
        }

        override fun log(line: String) {
            Log.i(TAG, line)
        }
    }

    private val servicePort: BackgroundPort = object : BackgroundPort {
        override fun startService(microphone: Boolean): Boolean = runCatching {
            ContextCompat.startForegroundService(app, WatchVoiceService.start(app, microphone))
        }.onFailure { Log.w(TAG, "background service start refused: ${it.javaClass.simpleName}") }.isSuccess

        override fun retypeService(microphone: Boolean): Boolean = WatchVoiceService.running?.retype(microphone) ?: false

        // Starting the service is only a request: WatchVoiceService reports its entry (onServiceEntered).
        override val confirmsEntry: Boolean get() = true

        // A service whose start is still on its way ends itself when it arrives (it must enter the foreground first).
        override fun stopService() {
            WatchVoiceService.running?.finish()
        }
    }

    /**
     * The background session composed with the wake flow: device-local opt-in, off unless the user
     * started it here; its microphone is armed only from the visible app when nothing blocks it.
     */
    val coordinator = WatchVoiceCoordinator(app.localStore, KEY_BACKGROUND, servicePort, host, app.holds, SystemClock::elapsedRealtime)

    val wake: WakeController = WakeController(app, coordinator.devicePort(wakePort), app.settings.value, claimPort) {
        coordinator.onRecognizerActivity()
    }.also { controller ->
        // One 20 ms pulse when listening for the wake phrase really starts (once per armed session).
        controller.onReadyCue = {
            Log.i(TAG, "haptic ${HapticEvent.WAKE_READY}")
            app.haptic(HapticEvent.WAKE_READY)
        }
    }

    /** Whether the wake flow follows the screen or an armed background session. */
    val presence: WakePresence get() = coordinator.presence

    val background: BackgroundSession get() = coordinator.session

    private val _background = MutableStateFlow(BackgroundStatus(false, false, false, BackgroundNotice.OFF))

    /** The opt-in background session as it really is now (not the saved wish alone). */
    val backgroundStatus: StateFlow<BackgroundStatus> = _background

    private val _voiceStatus = MutableStateFlow(WatchVoiceStatus(_background.value, WakeLoop.OFF, NotificationCapability.SHOWN))

    /** The session with its wake loop and whether its notification can be seen. */
    val voiceStatus: StateFlow<WatchVoiceStatus> = _voiceStatus

    /** Whether the session's notification (and its Stop) can be seen now, from the platform itself. */
    fun notificationCapability(): NotificationCapability {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return NotificationCapability.NOT_ALLOWED
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return NotificationCapability.APP_OFF
        val channel = manager.getNotificationChannel(WatchVoiceService.CHANNEL)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) return NotificationCapability.CHANNEL_OFF
        return NotificationCapability.SHOWN
    }

    /**
     * Background operation is on by default: called by the visible activity on every show and before it sends itself to
     * the back. Starts the session once per real open (never restarts, doubles or stops a running one; nothing after the
     * user's Stop until the next open). True when it started now.
     */
    fun ensureBackground(): Boolean = coordinator.ensureDefault().also { started ->
        if (started) Log.i(TAG, "background start (default) running=${background.status.running} microphone=${background.status.microphone}")
    }

    /** The user really opened the app (a launch, or the task brought back to the front), not a resume after a dialog. */
    fun onUserOpened() {
        chargingObserver.start()
        coordinator.onUserOpened()
    }

    /** WatchVoiceService entered the foreground for session [generation] (typed for the microphone or not). */
    fun onServiceEntered(generation: Long, microphone: Boolean) = coordinator.onServiceEntered(generation, microphone)

    /**
     * The user's Stop (the notification's), safe to repeat. The session is over until the user opens
     * the app again: the old wake window, capture/handoff, pending upload, playback and claims
     * end whether visible or hidden. A later explicit foreground PTT is a new operation.
     */
    fun stopBackground() {
        // R37: Live ends first (its capture settlement, not the wake teardown, settles a claim it may already have sent), which
        // publishes an idle Live state while the session is still armed: no wake window may open for it until the Stop is done.
        stopping = true
        app.live.end() // R146 F4: the shipped v44 service Stop ends media and wake but keeps accepted work and owed delivery (hangup)
        chargingObserver.stop()
        wake.wake.onChargingChanged(false)
        // Tombstone old turn/speaker identities before wake/capture teardown can clear talk state.
        app.cancelPendingUploads("Stopped")
        coordinator.stop()
        handler.removeCallbacks(handoffRunnable)
        handler.removeCallbacks(talkAfterRelease)
        talkPending = false
        captures.activeId?.let { end(it, CaptureStop.LIFECYCLE) }
        captureClaimId = null
        recognizedClaimId = null
        app.stopPlayback("stopped")
        app.holds.releaseAll()
        stopping = false
    }

    /** The service was started by the platform with the microphone type refused: the session plays replies only. */
    fun onMicrophoneRefused(generation: Long) = coordinator.onMicrophoneRefused(generation)

    /** The service is gone without the user's stop. */
    fun onServiceGone(generation: Long) {
        val current = background.isCurrent(generation)
        coordinator.onServiceGone(generation)
        if (current) {
            chargingObserver.stop()
            wake.wake.onChargingChanged(false)
        }
    }

    // ── activity ─────────────────────────────────────────────────────────────────────────────

    /** The activity is on screen. It reads the synced settings next and then calls [onSettingsPulled] with the returned visit. */
    fun onActivityResumed(): Long = coordinator.onActivityResumed().also { app.live.refresh() }

    /**
     * The settings read of [visit] finished. Applied only if that visit is still current: a read
     * that finishes after the app was hidden never arms anything (see [WatchVoiceCoordinator.onSettingsPulled]).
     */
    fun onSettingsPulled(visit: Long): Boolean = coordinator.onSettingsPulled(visit)

    fun onActivityPaused() {
        if (!presence.armed) {
            handler.removeCallbacks(handoffRunnable)
            handler.removeCallbacks(talkAfterRelease)
            talkPending = false
        }
        coordinator.onActivityPaused()
    }

    /** A permission prompt was answered (microphone or notifications): re-evaluated from the platform, never from the answer alone. */
    fun onPermissionResult() {
        wake.wake.onPermissionGranted()
        coordinator.onEligibilityChanged()
    }

    fun hasMic() = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** A Live episode accepted before OFF cannot become a legacy request at its delayed handoff.
     * Cancel synchronously at the applied setting boundary (StateFlow may conflate OFF -> ON). */
    internal fun onLiveModeRevoked() {
        wake.wake.onBusy()
        // R146 F7: the revoked episode left no window and no rearm (ALREADY_ARMED, "busy" schedules nothing); the coordinator's own idle
        // path opens the stable-OFF session's next window in a new generation. onBusy above keeps a Live-consumed claim unreleased.
        coordinator.onIdle()
    }

    /** False when the microphone permission has to be asked for first (the activity does that). */
    fun onTalkPressed(): Boolean {
        if (captures.activeId == null && (app.live.state.value.active || app.settings.value.watchLiveEnabled)) {
            if (!app.live.state.value.active && !hasMic()) return false
            coordinator.onBusy(); app.live.toggle(); return true
        }
        captures.activeId?.let {
            end(it, CaptureStop.TAP_SEND)
            return true
        }
        if (!hasMic()) return false
        if (talkPending) return true
        val listening = _wakeListening.value
        coordinator.onBusy()
        if (!listening) {
            startCapture(TurnTrigger.PUSH_TO_TALK)
            return true
        }
        // The wake window was open: the recognizer was just released; give its microphone the same
        // short pause as the wake handoff before push-to-talk opens it.
        talkPending = true
        Log.i(TAG, "talk tapped in the wake window: recognizer released, recording in ${WakeContract.MIC_HANDOFF_MS} ms")
        handler.postDelayed(talkAfterRelease, WakeContract.MIC_HANDOFF_MS)
        return true
    }

    val capturing: Boolean get() = captures.activeId != null

    /** A wake phrase was heard and its recording or request is about to start (a claim, a held handoff, the pause). */
    val wakeEpisodePending: Boolean get() = wake.wake.episodePending

    // ── capture ──────────────────────────────────────────────────────────────────────────────

    /**
     * Starts the app's recorder. There is no duration limit: push-to-talk ends when the user taps
     * (or on a lifecycle, microphone or storage failure), a wake-phrase request after [silenceMs] of
     * trailing silence (the setting when it started) or when the user taps.
     */
    private fun startCapture(trigger: TurnTrigger, silenceMs: Long = 0): Boolean {
        if (app.settings.value.watchLiveEnabled) {
            val wakeClaim = if (trigger == TurnTrigger.WAKE_PHRASE) captureClaimId else null
            captureClaimId = null
            return app.live.start(wakeTurn = trigger == TurnTrigger.WAKE_PHRASE, wakeClaimId = wakeClaim,
                captureEnded = if (trigger == TurnTrigger.WAKE_PHRASE) wake.wake.liveCaptureSettlement() else null)
        }
        val turnId = app.newTurn(trigger) ?: return false
        if (!captures.begin(turnId, trigger)) return false
        val wakeRequest = trigger == TurnTrigger.WAKE_PHRASE
        val endpoint = if (wakeRequest) SilenceEndpoint.forWatch(silenceMs = silenceMs, sampleRate = WatchCapture.SAMPLE_RATE) else null
        if (wakeRequest) Log.i(TAG, "hands-free capture turn=${turnId.take(12)} vad_silence_ms=$silenceMs")
        val started = WatchCapture(turnId, trigger, WatchCapture.FRAME_BOUND_PCM_BYTES, endpoint,
            object : PcmCaptureLoop.Listener {
                override fun onLive() { handler.post {
                    Log.i(TAG, "capture live turn=${turnId.take(12)} trigger=$trigger")
                    captures.onLive(turnId)
                } }

                override fun onCalibrated() { handler.post {
                    Log.i(TAG, "capture calibrated turn=${turnId.take(12)} (speak-now cue)")
                    captures.onCalibrated(turnId)
                } }

                override fun onEnd(reason: CaptureEnd) { handler.post { end(turnId, CaptureStop.of(reason)) } }
            })
        recorder = started
        app.holds.acquire(HoldReason.CAPTURE)
        if (!started.start()) {
            Log.w(TAG, "capture start failed turn=${turnId.take(12)} trigger=$trigger")
            end(turnId, CaptureStop.START_FAILED)
            return false
        }
        if (wakeRequest) app.cue("Get ready…")
        updateKeepScreenOn()
        return true
    }

    /** Ends [captureId] exactly once, whoever asks first (see [CaptureCoordinator]); stale requests do nothing. */
    private fun end(captureId: String, reason: CaptureStop) {
        captures.stop(captureId, reason)
    }

    // ── wake phrase ──────────────────────────────────────────────────────────────────────────

    private fun onWakeClosed(reason: String) {
        if (reason == "unavailable") _wakeUnavailable.value = true
        val notice = when (reason) {
            "unfinished_request" -> "Didn't catch that. Tap or say it again"
            "request_too_long" -> "That was too long for the watch. Use the phone"
            "unavailable" -> "Wake phrase unavailable on this watch"
            "wake_taken" -> "The phone answered that wake phrase"
            "wake_claim_timeout", "wake_claim_failed" -> "Couldn't confirm with the phone. Say it again"
            "wake_mode_changed" -> "Wake settings changed. Say it again"
            "recognizer_error_12", "recognizer_error_13" -> "The speech recognizer lacks the wake phrase language"
            else -> return
        }
        app.notice(notice)
    }

    private fun cooldownUntilMs(): Long = if (app.lastPlaybackEndedAtMs == 0L) 0L else app.lastPlaybackEndedAtMs + WakeContract.PLAYBACK_COOLDOWN_MS

    private fun updateKeepScreenOn() {
        _keepScreenOn.value = recorder != null || (_wakeListening.value && !presence.armed)
    }

    // ── screen, settings, talk state ─────────────────────────────────────────────────────────

    /** A display that is dimmed or in always-on/ambient (doze) mode is not "on": for the screen-off policy it is non-interactive. */
    private fun displayFullyOn(): Boolean =
        app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.state?.let { it == Display.STATE_ON } ?: true

    /** Display state changes (always-on/ambient included) are events too; nothing polls the display. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val on = displayFullyOn()
            handler.post { if (on) coordinator.onScreenOn() else coordinator.onScreenOff() }
        }
    }

    /** Only posts a signal; the microphone is never touched from the receiver. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> handler.post { coordinator.onScreenOff() }
                Intent.ACTION_SCREEN_ON -> handler.post { coordinator.onScreenOn() }
            }
        }
    }

    /**
     * Debug builds only, delivered without bringing the activity to the screen:
     * `adb shell am broadcast -a com.rumi.hermesvoice.QA_WATCH --es hv_qa_wake_heard "<text>" [--es hv_qa_wake_delay_ms <ms>]`
     * is a result of the simulated recognizer (see [WakeController.qaFixtureRecognizer]) for the open
     * window (it tests the flow, never recognition); `--es hv_qa_background stop` runs the same Stop
     * as the notification's action, which a test cannot tap while the notification is not allowed.
     */
    private val qaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra(QA_BACKGROUND) == "stop") {
                Log.i(TAG, "qa background stop (debug builds only; the notification's Stop path)")
                handler.post { stopBackground() }
                return
            }
            val heard = intent.getStringExtra(QA_WAKE_HEARD) ?: return
            val final = intent.getBooleanExtra(QA_WAKE_FINAL, true)
            val delay = intent.getStringExtra(QA_WAKE_DELAY)?.toLongOrNull()?.coerceIn(0L, WakeContract.BACKGROUND_WINDOW_MS - 300) ?: 0L
            // Heard by the window open now; reported [delay] later, like a slow recognizer.
            val generation = wake.wake.generation
            handler.postDelayed({ wake.qaHeard(heard, final, generation) }, delay)
        }
    }

    /** The app's or the session channel's notifications were switched on or off: the session is re-evaluated (it can only disarm while hidden). */
    private val notificationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handler.post { coordinator.onEligibilityChanged() }
        }
    }

    private val chargingObserver = LocalChargingObserver(app, handler) { charging ->
        wake.wake.onChargingChanged(charging)
        coordinator.onEligibilityChanged()
    }

    init {
        // A process started again owns no alarm of an earlier one: nothing stale may run a window.
        standbyAlarm.cancel(force = true)
        coordinator.attach(wake.wake)
        chargingObserver.start()
        val notificationChanges = IntentFilter().apply {
            addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(app, notificationReceiver, notificationChanges, ContextCompat.RECEIVER_NOT_EXPORTED)
        val screen = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(screenReceiver, screen, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(screenReceiver, screen)
        }
        app.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, handler)
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // Exported so `adb shell am broadcast` reaches it; never registered in a release build.
            ContextCompat.registerReceiver(app, qaReceiver, IntentFilter(QA_ACTION), ContextCompat.RECEIVER_EXPORTED)
        }
        app.wakeVerdictListener = { claimId, verdict -> wake.wake.onClaimVerdict(claimId, verdict) }
        app.wakeEpochListener = { epoch, claimId -> wake.wake.onEpisodeAnswered(epoch, claimId) }
        app.scope.launch {
            app.talk.collect {
                if (it.canArmWakePhrase) {
                    coordinator.onIdle()
                } else if (captures.activeId == null) {
                    coordinator.onBusy()
                }
            }
        }
        // The cached reachability of the Phone changed (a Data Layer event, a send or show result): a window waiting for it opens now.
        app.scope.launch {
            var first = true
            app.phoneReachable.collect {
                if (first) first = false else coordinator.onReachabilityChanged()
            }
        }
        // Phone-owned settings: a standby switch or mode that excludes the Watch stops listening and any hands-free capture at
        // once, and disarms a background session; including it again arms one only while the app is on screen.
        app.scope.launch {
            app.settings.collect { coordinator.onEligibilityChanged() }
        }
        // An output-only media holds the speaker, not the microphone: a wake episode under way goes on.
        app.scope.launch { app.live.state.collect { state -> if (state.active && state.listenOnly) coordinator.onPlaybackBusy() else if (state.active || state.pending) coordinator.onBusy() else coordinator.onIdle() } }
    }

    companion object {
        private const val TAG = "HermesVoiceWatch"
        const val KEY_BACKGROUND = "background_operation"
        const val QA_ACTION = "com.rumi.hermesvoice.QA_WATCH"
        const val QA_WAKE_HEARD = "hv_qa_wake_heard"
        const val QA_WAKE_FINAL = "hv_qa_wake_final"
        const val QA_WAKE_DELAY = "hv_qa_wake_delay_ms"
        const val QA_BACKGROUND = "hv_qa_background"
    }
}
