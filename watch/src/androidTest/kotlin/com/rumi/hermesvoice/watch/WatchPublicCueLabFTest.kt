package com.rumi.hermesvoice.watch

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.HeadsetClassifier
import com.rumi.hermesvoice.core.watchlink.LiveAccountItem
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.DigestOutputStream
import java.security.MessageDigest

internal class WatchLabJRun(private val trial: WatchLabReceiptTrial = WatchLabReceiptTrial.J) {
    fun publicCue() {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("lab_mode")
        val mSlot = WatchLabMSlot.values().singleOrNull { trial.allows(it) && it.arg == mode }
        val wakeMode = if (trial.pinnedSlots) mSlot?.mode else WatchLabHMode.values().singleOrNull { it.arg == mode }
        assumeTrue("Public cue lab is disabled by default", mode == "offline" || wakeMode != null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as? WatchApp
            ?: error("Watch application required")
        val packages = app.packageManager
        val testContext = instrumentation.context
        check(app.packageName == TARGET_PACKAGE && testContext.packageName == TEST_PACKAGE &&
            app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            packages.hasSystemFeature(PackageManager.FEATURE_WATCH)
        ) { "Debuggable Watch and dedicated test package required" }
        check(
            Process.is64Bit() && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                Build.MANUFACTURER == "unknown" && Build.BRAND == "google" &&
                Build.PRODUCT == "sdk_gwear_x86_64" && Build.MODEL == "sdk_gwear_x86_64" &&
                Build.DEVICE == "emu64xa" && Build.HARDWARE == "ranchu" &&
                Build.VERSION.SDK_INT == 36 && Build.FINGERPRINT == WATCH_FINGERPRINT
        ) { "Pinned Android 16 x86_64 Wear emulator image required" }

        // The instrumentation runs under the target UID. Resolve the test signer from the
        // framework-provided APK path so this check does not depend on package visibility.
        val target = packages.getPackageInfo(TARGET_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
        check(target.longVersionCode == trial.targetVersion) { "Watch${trial.targetVersion} required" }
        val test = packages.getPackageArchiveInfo(
            testContext.applicationInfo.sourceDir, PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val targetSigner = target.signingInfo?.apkContentsSigners?.singleOrNull()
        val testSigner = test?.signingInfo?.apkContentsSigners?.singleOrNull()
        check(test?.packageName == TEST_PACKAGE && targetSigner != null && targetSigner == testSigner &&
            sha256(targetSigner.toByteArray()) == WATCH_SIGNER_SHA
        ) { "Pinned same-signer Watch${trial.targetVersion} and test APK required" }

        if (mode == "offline") {
            offline(readCue(testContext.assets, "watch-public-cue/live.pcm", CUE_BYTES, CUE_SHA))
            checkLabHOffline()
            checkLabJOffline()
            if (trial.pinnedSlots) {
                WatchLabMSlot.values().filter(trial::allows).forEach { it.readCue(testContext.assets) }
                checkLabMOffline()
            }
            return
        }

        check(args.getString("live_opt_in") == trial.optIn) { "Lab Live opt-in missing" }
        check(args.getString("pair_review") == "approved_public_idle_pair") { "Pair approval missing" }
        checkNotNull(wakeMode)
        check(args.getString("cue_sha256") == (mSlot?.cueSha ?: wakeMode.cueSha)) { "Expected cue binding missing" }
        val input = WatchLabHInput.authorized(wakeMode, args.getString("operator_nonce").orEmpty(),
            args.getString("wake_b64"), args.getString("wake_sha256"), args.getString("approval_hash"), trial, mSlot)
        val cue = mSlot?.readCue(testContext.assets) ?: if (wakeMode == WatchLabHMode.REQUEST) byteArrayOf()
            else readCue(testContext.assets, "watch-public-cue/live.pcm", CUE_BYTES, CUE_SHA)
        val liveStatus = if (trial == WatchLabReceiptTrial.Q && wakeMode == WatchLabHMode.REQUEST) {
            LabLiveStatusCategories()
        } else null
        try {
            val p2w = if (args.containsKey("p2w_watch_live")) {
                checkNotNull(liveStatus)
                runBlocking { withContext(Dispatchers.Main.immediate) { WatchP2WProbe(app, liveStatus) } }
            } else null
            if (p2w != null && !p2w.liveOn) p2w.off(input) else runLive(app, cue, input, p2w, liveStatus)
        } finally {
            liveStatus?.stop()
        }
    }

    private fun runLive(app: WatchApp, cue: ByteArray, hInput: WatchLabHInput, p2w: WatchP2WProbe?,
                        liveStatus: LabLiveStatusCategories?) = runBlocking {
        val deadline = SystemClock.elapsedRealtime() + if (p2w == null) 47_000 else 105_000
        val pcm = PublicCueFAudio(cue, deadline, captureFromStartup = hInput.mode == WatchLabHMode.REQUEST)
        val run = withContext(Dispatchers.Main.immediate) { LiveRun(app, pcm, hInput, p2w, liveStatus) }
        var result = "time_limit"
        try {
            result = withTimeoutOrNull(if (p2w == null) 45_000 else 100_000) {
                withContext(Dispatchers.Main.immediate) {
                    try {
                        run.execute()
                    } finally {
                        run.stopPreRoll()
                    }
                }
            } ?: "time_limit"
        } catch (cancelled: CancellationException) {
            result = "cancelled"
            if (p2w == null) throw cancelled
        } catch (_: Exception) {
            result = "lab_refused"
        } finally {
            // Fence the native callbacks before waiting for main-thread teardown.
            pcm.stop()
            if (pcm.settled()) result = "signals_settled"
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.Main.immediate) { run.finish(pcm.settled()) }
                } catch (_: Exception) {
                    run.teardownFailed = true
                }
                if (run.spent) {
                    try {
                        run.writeEvidence(result)
                    } catch (_: Exception) {
                        if (p2w == null) error("Lab Live report could not be written")
                        run.teardownFailed = true
                    }
                }
            }
        }
        try {
            check(result == "signals_settled") { "Lab audio signals did not settle ($result)" }
            check(run.evidenceSaved) { "Lab settled audio evidence was not saved" }
            if (p2w == null) {
                check(run.closeConfirmed && run.controlEnded && !run.teardownFailed) {
                    "Lab audio evidence was saved with incomplete session finalization or Watch control teardown"
                }
            }
            check(pcm.failure() == null) { "Lab media failed during finalization" }
            if (hInput.trial == WatchLabReceiptTrial.P && hInput.slot == WatchLabMSlot.RECALL.arg) {
                check(run.recallObserved()) { "Prior voice recall was not observed" }
            }
            if (p2w != null) withContext(Dispatchers.Main.immediate) {
                check(run.controlEnded && !run.teardownFailed)
                p2w.requestForwarded()
                p2w.waitForDelivery()
            }
        } finally {
            if (p2w != null) withContext(NonCancellable + Dispatchers.Main.immediate) {
                try { p2w.cleanup() } finally { run.finishP2WActivity() }
            }
        }
    }

    private class LiveRun(private val app: WatchApp, private val pcm: PublicCueFAudio, private val hInput: WatchLabHInput,
                          private val p2w: WatchP2WProbe?, private val liveStatus: LabLiveStatusCategories?) {
        private val runtime = app.live
        private val voice = app.voice
        private val fence = RuntimeFence(runtime)
        private val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
        private val trialQ = hInput.trial == WatchLabReceiptTrial.Q
        private val directory = hInput.evidenceDirectory(app.cacheDir)
        private val providerProbe = WatchLabIProviderProbe(pcm.beganMs,
            reportSemantics = hInput.trial.pinnedSlots || trialQ, reportFrameless = trialQ)
        fun recallObserved(): Boolean {
            val report = providerProbe.report()
            val input = report.getJSONObject("input")
            val output = report.getJSONObject("output")
            return output.getBoolean("gold") && output.getBoolean("key") &&
                !(input.getBoolean("gold") && input.getBoolean("key"))
        }

        private val originalFactory = runtime.mediaFactory
        private val originalRecognizer = voice.wake.qaFixtureRecognizer
        private val hPort = WatchLabHWakePort(voice.wake.wake)
        private var hHandoff: WatchLabHHandoff? = null
        private val activities = ActivityLifecycleMonitorRegistry.getInstance()
        private var lifecycleInstalled = false
        private var launchRequested = false
        private var submitted = false
        private var wakeGeneration: Long? = null
        private var hControlMatches = false
        private var finished = false
        private var revision = -1L
        private var control: Any? = null
        private var media: WatchLabFWebRtcMedia? = null
        private var preRollGeneration: Long? = null
        private var preRoll: AudioTrack? = null
        private val preRollZeros = ByteArray(PublicCueFAudio.RATE / 10 * 2)
        private var gracefulCloseStarted = false
        private var gracefulCloseSent = false
        private var exportAllowed = true
        var evidenceSaved = false
            private set
        var teardownFailed = false
        var closeConfirmed = false
            private set
        var controlEnded = false
            private set
        var spent = false
            private set

        // Keep fixture recognition in place until the Activity launched by the lab has paused.
        private val lifecycle = ActivityLifecycleCallback { activity, stage ->
            if (finished && p2w == null && activity is WatchActivity) {
                if (stage == Stage.CREATED || stage == Stage.RESUMED) activity.finish()
                if (stage == Stage.PAUSED || stage == Stage.STOPPED || stage == Stage.DESTROYED) restoreRecognizer()
            }
        }

        suspend fun execute(): String {
            check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) { "Lab cache was already used" }
            check(!app.isInForeground && watchActivities().isEmpty() && !voice.wakeListening.value &&
                !voice.backgroundStatus.value.microphone && idleBeforeStart()
            ) { "Watch must start idle with no Activity, Live control or recognizer window" }
            if (p2w != null) withTimeoutOrNull(20_000) { while (!policy()) delay(100) }
            check(policy()) { "Existing account, Watch wake, microphone and ordinary audio approval required" }
            check(Build.VERSION.SDK_INT < 33 ||
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) { "Existing Watch notification permission required" }

            activities.addLifecycleCallback(lifecycle)
            lifecycleInstalled = true
            voice.wake.qaFixtureRecognizer = true
            app.startActivity(Intent(app, WatchActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("hv_qa_recognizer", "fixture"))
            launchRequested = true
            if (p2w != null) {
                withTimeoutOrNull(8_000) { while (!focusedWatch()) delay(25) }
                p2w.selectTarget()
            }
            val ready = withTimeoutOrNull(8_000) {
                while (!readyForWake()) delay(25)
                true
            } ?: false
            if (!ready) return "wake_window_unavailable"

            revision = app.settings.value.revision
            val expected = hInput.expectedRequest(app.settings.value.wakePatterns)
            hInput.claimNonce(app.cacheDir)
            if (trialQ) {
                val slotDirectory = checkNotNull(directory.parentFile)
                slotDirectory.mkdir()
                check(Files.isDirectory(slotDirectory.toPath(), NOFOLLOW_LINKS)) { "Lab cache slot unavailable" }
            }
            check(directory.mkdir()) { "Lab cache is occupied or unavailable" }
            check(File(directory, "spent").createNewFile()) { "Lab spent marker could not be created" }
            spent = true
            val requestFactory: () -> WatchLiveMedia = {
                val generation = fence.generation()
                check(!finished && media == null && control != null && control === fence.control() &&
                    hControlMatches && hHandoff?.refused == false &&
                    fence.directOnly() && runtime.isCurrent(generation) && policy(revision) &&
                    app.isInForeground && speakerSelected() && !runtime.listenOnlyMedia()
                ) { "Public cue media is outside the owned ordinary direct call" }
                WatchLabFWebRtcMedia(app, pcm, providerProbe,
                    runtimeTranscriptRelay = hInput.trial.pinnedSlots || trialQ, controllerOwnsInvalidRequest = trialQ) {
                    val settings = app.settings.value
                    runtime.isCurrent(generation) && app.isInForeground && settings.revision == revision &&
                        settings.watchLiveEnabled && settings.watchWakeEnabled && !settings.privateAudio &&
                        !runtime.state.value.listenOnly && microphoneAllowed() && speakerSelected()
                }.also {
                    media = it
                    preRollGeneration = generation
                }
            }
            if (p2w != null) p2w.installFactory(requestFactory, fence::automaticMedia)
            else runtime.mediaFactory = requestFactory

            val generation = voice.wake.wake.generation
            hHandoff = hPort.observe(hInput.mode, expected, allowed = {
                submitted && !finished && !pcm.stopped() && policy(revision) && focusedWatch() &&
                    app.phoneReachable.value == true && fence.control() == null &&
                    !runtime.state.value.active && !runtime.state.value.pending && !voice.capturing
            }) {
                if (runtime.state.value.pending) {
                    control = fence.control()
                    hControlMatches = control != null &&
                        fence.hasWakeSettlement() == (hInput.mode == WatchLabHMode.BARE)
                }
            }
            check(readyForWake() && policy(revision) && voice.wake.wake.generation == generation) {
                "Wake window changed before lab submission"
            }
            wakeGeneration = generation
            submitted = true
            liveStatus?.start(runtime.state)
            voice.wake.qaHeard(hInput.text, final = true, generation = generation)
            val requested = withTimeoutOrNull(6_000) {
                while (control == null && hHandoff?.refused != true && policy(revision) && app.isInForeground) {
                    delay(25)
                }
                control != null
            } ?: false
            if (hHandoff?.refused == true || (control != null && !hControlMatches)) {
                return "wake_handoff_refused"
            }
            if (!requested) return "wake_start_unconfirmed"

            while (true) {
                if (!app.isInForeground || !policy(revision)) {
                    pcm.revoke("authority_lost")
                    return "authority_lost"
                }
                if (pcm.failure() != null) return "media_revoked"
                if (hHandoff?.refused == true) return "wake_handoff_refused"
                val state = runtime.state.value
                if (control !== fence.control() || (!state.active && !state.pending)) return "owned_control_ended"
                if (pcm.stopped()) return "media_stopped"
                feedPreRoll(state)
                val currentMedia = media
                if (currentMedia?.settle() == true) {
                    if (p2w != null) return "signals_settled"
                    gracefulCloseStarted = true
                    try {
                        gracefulCloseSent = currentMedia.beginGracefulClose()
                    } catch (_: Exception) {
                        teardownFailed = true
                    }
                    return "signals_settled"
                }
                delay(25)
            }
        }

        private fun feedPreRoll(state: WatchLiveState) {
            val generation = preRollGeneration ?: return
            // The WebRTC playback tap records real playout independently of this silent track.
            if (pcm.report().getJSONObject("playback").getLong("samples") > 0) {
                preRollGeneration = null
                stopPreRoll()
                return
            }
            if (state.focusPaused || state.muted || state.listenOnly || runtime.listenOnlyMedia() ||
                !runtime.isCurrent(generation) || !fence.directOnly() || hHandoff?.refused != false ||
                !speakerSelected() || pcm.stopped()
            ) {
                stopPreRoll()
                return
            }

            // The runtime already owns communication mode, focus and the speaker route.
            val track = preRoll ?: createPreRoll().also { preRoll = it }
            check(track.state == AudioTrack.STATE_INITIALIZED) { "Lab pre-roll track unavailable" }
            val written = track.write(preRollZeros, 0, preRollZeros.size, AudioTrack.WRITE_NON_BLOCKING)
            check(written >= 0) { "Lab pre-roll write failed" }
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                check(written > 0) { "Lab pre-roll could not queue silence" }
                track.play()
            }
        }

        private fun createPreRoll(): AudioTrack {
            val minBufferBytes = AudioTrack.getMinBufferSize(
                PublicCueFAudio.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minBufferBytes > 0) { "Lab pre-roll buffer unavailable" }
            return AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(PublicCueFAudio.RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(preRollZeros.size.coerceAtLeast(minBufferBytes))
                .build()
        }

        fun stopPreRoll() {
            val track = preRoll ?: return
            preRoll = null
            try {
                runCatching { track.pause() }
                runCatching { track.flush() }
            } finally {
                if (runCatching { track.release() }.isFailure) teardownFailed = true
            }
        }

        private fun idleBeforeStart(): Boolean {
            val live = runtime.state.value
            val talk = app.talk.value
            return fence.control() == null && !live.active && !live.pending && !voice.capturing &&
                !voice.wakeEpisodePending && talk.phase == WatchPhase.IDLE &&
                talk.speakingTurnId == null && talk.earlier.isEmpty() && talk.replayingTurnId == null
        }

        private fun focusedWatch() = app.isInForeground &&
            activities.getActivitiesInStage(Stage.RESUMED).any { it is WatchActivity && it.hasWindowFocus() }

        private fun readyForWake() = focusedWatch() &&
            voice.wake.qaFixtureRecognizer && idleBeforeStart() && policy() &&
            app.phoneReachable.value == true && voice.wake.wake.enabledHere && voice.wakeListening.value

        private fun policy(expectedRevision: Long = -1): Boolean {
            val settings = app.settings.value
            return settings.revision > 0 && (expectedRevision == -1L || settings.revision == expectedRevision) &&
                settings.watchLiveEnabled && settings.watchWakeEnabled && !settings.privateAudio &&
                app.localStore.getString("live_account_v1")?.let { LiveAccountItem.parse(it) }?.signedIn == true &&
                microphoneAllowed() && audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none {
                    it.isSink && HeadsetClassifier.isPersonalOutput(AudioEndpoint(it.id, it.type, ""))
                }
        }

        private fun microphoneAllowed() =
            app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                !audio.isMicrophoneMute

        private fun speakerSelected() = audio.mode == AudioManager.MODE_IN_COMMUNICATION &&
            if (Build.VERSION.SDK_INT >= 31) {
                audio.communicationDevice?.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn
            }

        suspend fun finish(graceful: Boolean) {
            finished = true
            try {
                if (submitted) {
                    if (graceful && (!policy(revision) || !app.isInForeground)) exportAllowed = false
                    try {
                        if (gracefulCloseSent && exportAllowed) {
                            closeConfirmed = media?.awaitSessionClosed() == true
                            if (!app.isInForeground || !policy(revision)) exportAllowed = false
                        }
                    } finally {
                        if (control != null && control === fence.control()) {
                            if (p2w != null && graceful) {
                                // Preserve the admitted control for the Phone's earlier work.
                                p2w.requestEnding()
                                runtime.hangup()
                            } else runtime.end()
                        } else if (control == null && fence.control() == null && voice.wakeEpisodePending) {
                            // Cancel the fixture wake handoff before restoring the factory.
                            voice.wake.wake.onBusy()
                        }
                    }
                }
            } finally {
                val state = runtime.state.value
                controlEnded = control != null && (if (p2w == null) fence.control() == null else fence.control() === control) &&
                    !state.active && !state.pending && !state.inputActive
                // P2W owns the factory until its final evidence and cleanup, even on failure.
                if (spent && p2w == null) runtime.mediaFactory = originalFactory
                hHandoff?.let { observer ->
                    if (runCatching { hPort.restore(observer) }.isFailure) teardownFailed = true
                }
                if (lifecycleInstalled && p2w == null) {
                    val ownedActivities = watchActivities()
                    ownedActivities.forEach { it.finish() }
                    if (!app.isInForeground && (!launchRequested || ownedActivities.isNotEmpty())) restoreRecognizer()
                }
            }
        }

        fun finishP2WActivity() {
            if (lifecycleInstalled) activities.removeLifecycleCallback(lifecycle)
            if (launchRequested) watchActivities().forEach { it.finish() }
        }

        private fun watchActivities() = Stage.values().filter { it != Stage.DESTROYED }
            .flatMap { activities.getActivitiesInStage(it) }.filterIsInstance<WatchActivity>().distinct()

        private fun restoreRecognizer() {
            // Standby can open another wake window after the Activity pauses. Keep that window in
            // fixture mode until AndroidJUnitRunner exits this process, if standby was approved.
            if (!app.settings.value.watchBackgroundWakeEnabled && !app.settings.value.watchWakeWhileCharging) {
                voice.wake.qaFixtureRecognizer = originalRecognizer
            }
            activities.removeLifecycleCallback(lifecycle)
        }

        fun writeEvidence(result: String) {
            val report = pcm.report().put("mode", hInput.slot)
                .put("trial", hInput.trial.id)
                .put("result", result).put("cue_sha256", hInput.cueSha)
                .put("wake_submitted", submitted).put("wake_control_claimed", control != null)
                .put("direct_peer_created", media?.peerCreated == true)
                .put("remote_description_applied", media?.remoteDescriptionApplied == true)
                .put("media_setup_step", media?.setupStep?.name ?: JSONObject.NULL)
                .put("provider_error", media?.providerError?.report() ?: JSONObject.NULL)
                .put("graceful_close_started", gracefulCloseStarted)
                .put("close_attempted", media?.closeAttempted == true)
                .put("close_sent", media?.closeSent == true).put("close_confirmed", closeConfirmed)
                .put("provider_closed_observed", media?.providerClosedObserved == true)
                .put("control_ended", controlEnded).put("teardown_failed", teardownFailed)
                .put("wake_sha256", hInput.wakeSha).put("wake_generation", wakeGeneration ?: JSONObject.NULL)
                .put("wake_classification", hHandoff?.classification?.arg ?: JSONObject.NULL)
                .put("wake_handoff_count", hHandoff?.handoffs ?: 0)
                .put("recognized_forward_count", if (hHandoff?.recognizedSha != null) 1 else 0)
                .put("recognized_sha256", hHandoff?.recognizedSha ?: JSONObject.NULL)
                .put("capture_from_startup", pcm.captureFromStartup)
                .put("request_started_signal", pcm.startupPlaybackSignalFrames() >= 3)
                .put("request_playback_signal_frames", pcm.startupPlaybackSignalFrames())
                .put("provider_transcripts", providerProbe.report())
            val evidence = when {
                !pcm.settled() -> "unsettled"
                !exportAllowed || !policy(revision) -> "authority_lost"
                hInput.trial.pinnedSlots || trialQ -> {
                    if (!pcm.captureFromStartup) pcm.checkInjectedCue()
                    "saved"
                }
                else -> saveWavs(report)
            }
            report.put("evidence", evidence)
            writeAtomically("report.json") {
                val bytes = (report.toString(2) + "\n").toByteArray(Charsets.UTF_8)
                check(bytes.size <= 8_192)
                if (liveStatus != null) {
                    // Keep the original report size check and append only the bounded status fields.
                    liveStatus.appendTo(report, pcm.beganMs)
                    it.write((report.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                } else it.write(bytes)
            }
            evidenceSaved = evidence == "saved"
        }

        private fun saveWavs(report: JSONObject): String {
            val names = if (pcm.captureFromStartup) listOf("decoded", "playback") else listOf("cue", "decoded", "playback")
            val hashes = try {
                names.map { name ->
                    saveWav("$name.wav") { if (name == "cue") pcm.writeCueWav(it) else pcm.writeOutputWav(name == "playback", it) }
                }
            } catch (_: Exception) {
                names.forEach { AtomicFile(File(directory, "$it.wav")).delete() }
                return "wav_export_failed"
            }
            names.zip(hashes).forEach { (name, hash) -> report.put("${name}_wav_sha256", hash) }
            return "saved"
        }

        private fun saveWav(name: String, write: (OutputStream) -> Unit): String {
            val digest = MessageDigest.getInstance("SHA-256")
            writeAtomically(name) { write(DigestOutputStream(it, digest)) }
            return hex(digest.digest())
        }

        private fun writeAtomically(name: String, write: (OutputStream) -> Unit) {
            val file = AtomicFile(File(directory, name))
            val out = file.startWrite()
            try {
                write(out)
                file.finishWrite(out)
            } catch (error: Exception) {
                file.failWrite(out)
                throw error
            }
        }
    }

    /**
     * Watch46 source is pinned. The hook is called for relay and direct media alike. These are
     * local lifecycle flags and an opaque control object used only for null/reference checks.
     * No credential, claim, peer address, media identifier or signaling field is inspected here.
     */
    private class RuntimeFence(private val runtime: WatchLiveVoiceRuntime) {
        private val control = field("id")
        private val generation = field("generation")
        private val direct = field("direct")
        private val automatic = field("automaticMedia")
        private val privateOutput = field("privateOwned")
        private val wakeSettlement = field("wakeCaptureEnded")

        fun control(): Any? = control.get(runtime)
        fun generation() = generation.getLong(runtime)
        fun automaticMedia() = automatic.getBoolean(runtime)
        fun directOnly() = direct.getBoolean(runtime) &&
            !automatic.getBoolean(runtime) && !privateOutput.getBoolean(runtime)
        fun hasWakeSettlement() = wakeSettlement.get(runtime) != null

        private fun field(name: String) = WatchLiveVoiceRuntime::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }
    }

    private fun offline(cue: ByteArray) {
        var now = 1L
        val pcm = PublicCueFAudio(cue, now + 47_000) { now }
        val buffer = ByteBuffer.allocateDirect(PublicCueFAudio.FRAME_BYTES)
        val frame = ByteArray(buffer.capacity())
        fun step(output: PublicCueFAudio = pcm, rate: Int = PublicCueFAudio.RATE, authorized: Boolean = true): Long {
            now += 10
            val timestamp = output.fill(buffer, AudioFormat.ENCODING_PCM_16BIT, 1, rate, 0) { authorized }
            buffer.get(frame)
            return timestamp
        }
        fun zero() = check(frame.all { it == 0.toByte() })
        fun tap(fromPlayback: Boolean, sample: Int) {
            val rate = if (fromPlayback) 8_000 else 48_000
            val frames = rate / 100
            val samples = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames) { samples.putShort(sample.toShort()) }
            samples.flip()
            pcm.receive(fromPlayback, samples, 16, rate, 1, frames) { true }
        }

        pcm.output(true)
        tap(false, 999)
        val first = step()
        zero()
        pcm.started()
        check(step() - first >= 10_000_000)
        zero()
        pcm.mute(true)
        pcm.output(true)
        step()
        zero()
        pcm.focusPaused(true)
        pcm.mute(false)
        step()
        zero()
        pcm.focusPaused(false)
        tap(false, 300)
        tap(true, 400)
        repeat(PublicCueFAudio.PREROLL_FRAMES) { step(); zero() }

        val digest = MessageDigest.getInstance("SHA-256")
        for (offset in cue.indices step frame.size) {
            step()
            val length = minOf(frame.size, cue.size - offset)
            digest.update(frame, 0, length)
            if (length < frame.size) check(frame.copyOfRange(length, frame.size).all { it == 0.toByte() })
            if (offset == 600 * frame.size) {
                repeat(3) {
                    tap(false, 500)
                    tap(true, 600)
                }
                check(!pcm.settle { true })
            }
        }
        check(hex(digest.digest()) == CUE_SHA)
        pcm.started() // a duplicate event cannot rewind the source
        step()
        zero()
        now += 1_589 // 1,599 ms after the cue's final callback
        check(!pcm.settle { true })
        // More than 2 MiB of native 48 kHz PCM. Preserve its full duration and both ends.
        repeat(2_400) {
            now += 10
            tap(false, 0)
            tap(true, 0)
        }
        tap(true, 700)
        now += 1_599
        check(!pcm.settle { true })
        now++
        check(pcm.settle { true })
        tap(false, 999)
        tap(true, 999)
        step(rate = 44_100) // Late callbacks during teardown stay silent without changing the outcome.
        zero()
        fun wav(expectedRate: Int, expectedPcmBytes: Int, write: (OutputStream) -> Unit): ByteArray {
            val out = ByteArrayOutputStream()
            write(out)
            val bytes = out.toByteArray()
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            check(bytes.size == 44 + expectedPcmBytes && bytes.size <= PublicCueFAudio.MAX_WAV_BYTES &&
                header.getInt(4) == 36 + expectedPcmBytes &&
                header.getShort(20).toInt() == 1 && header.getShort(22).toInt() == 1 &&
                header.getInt(24) == expectedRate && header.getShort(34).toInt() == 16 &&
                header.getInt(40) == expectedPcmBytes)
            return bytes.copyOfRange(44, bytes.size)
        }
        check(wav(PublicCueFAudio.RATE, cue.size, pcm::writeCueWav).contentEquals(cue))
        val decoded = wav(16_000, 2_404 * 320) { pcm.writeOutputWav(false, it) }
        val playback = wav(16_000, 2_405 * 320) { pcm.writeOutputWav(true, it) }
        fun checkSamples(bytes: ByteArray, first: Short, beforeCueEnd: Short, last: Short) {
            val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            check(samples.getShort(0) == first && samples.getShort(320) == beforeCueEnd &&
                samples.getShort(bytes.size - 2) == last)
        }
        checkSamples(decoded, 300, 500, 0)
        checkSamples(playback, 400, 600, 700)
        val report = pcm.report()
        check(report.isNull("input_transcript_ms") && report.isNull("output_transcript_ms") &&
            report.isNull("failure"))
        check(report.getJSONObject("input").getLong("samples") == CUE_BYTES / 2L)
        check(report.getJSONObject("decoded").getLong("samples") == 2_404 * 480L)
        check(report.getJSONObject("decoded").getInt("signal_frames_after_input") == 3)
        check(report.getJSONObject("playback").getInt("signal_frames_after_input") == 4)

        val revoked = PublicCueFAudio(cue, SystemClock.elapsedRealtime() + 2_000)
        revoked.started()
        revoked.output(true)
        step(revoked, authorized = false)
        zero()
        step(revoked) // an authority loss is terminal
        zero()
        check(revoked.failure() == "authority_lost")
        val wrongFormat = PublicCueFAudio(cue, SystemClock.elapsedRealtime() + 2_000)
        step(wrongFormat, rate = 44_100)
        zero()
        check(wrongFormat.failure() == "input_format")
        val wrongOutput = PublicCueFAudio(cue, SystemClock.elapsedRealtime() + 2_000)
        wrongOutput.started()
        wrongOutput.output(true)
        wrongOutput.receive(false, ByteBuffer.wrap(byteArrayOf(0, 0)), 8, 48_000, 1, 1) { true }
        check(wrongOutput.failure() == "output_format" && !wrongOutput.settle { true })
        checkProviderErrorReport()
    }

    private fun checkProviderErrorReport() {
        val event = JSONObject().put("error", JSONObject().put("type", "invalid_request_error")
            .put("param", "type").put("code", "invalid_value").put("client_event_id", "fixture-event")
            .put("message", "fixture text"))
        val known = PublicCueFProviderError.from(event).report()
        check(known.length() == 4 && known.getString("provider_class") == "INVALID_REQUEST" &&
            known.getBoolean("command_correlated") && known.getString("provider_field") == "TYPE" &&
            known.getString("provider_code") == "INVALID_VALUE")
        val unknown = PublicCueFProviderError.from(JSONObject().put("error", JSONObject()
            .put("type", "unknown-fixture-type").put("param", "unknown-fixture-field"))).report()
        check(unknown.length() == 4 && unknown.getString("provider_class") == "UNKNOWN" &&
            !unknown.getBoolean("command_correlated") && unknown.getString("provider_field") == "OTHER" &&
            unknown.getString("provider_code") == "ABSENT")
    }

    companion object {
        private const val TARGET_PACKAGE = "com.rumi.hermesvoice"
        private const val TEST_PACKAGE = "com.rumi.hermesvoice.test"
        private const val WATCH_FINGERPRINT =
            "google/sdk_gwear_x86_64/emu64xa:16/BP2A.250605.006.E4/13659021:user/release-keys"
        private const val WATCH_SIGNER_SHA = "70e2cc5e9388c345b51d4b0a358677d85d4a5d515f2eeb66d98f73e76adc66b3"
        private const val CUE_BYTES = 811_008
        private const val CUE_SHA = PUBLIC_CUE_SHA

        private fun sha256(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
