package com.rumi.hermesvoice.watch

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.HeadsetClassifier
import com.rumi.hermesvoice.core.settings.WakePhrasePatterns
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
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestOutputStream
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class WatchPublicCueLabETest {
    @Test
    fun publicCue() {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("lab_mode")
        assumeTrue("Public cue lab is disabled by default", mode == "offline" || mode == "live")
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
        check(target.longVersionCode == 46L) { "Watch46 required" }
        val test = packages.getPackageArchiveInfo(
            testContext.applicationInfo.sourceDir, PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val targetSigner = target.signingInfo?.apkContentsSigners?.singleOrNull()
        val testSigner = test?.signingInfo?.apkContentsSigners?.singleOrNull()
        check(test?.packageName == TEST_PACKAGE && targetSigner != null && targetSigner == testSigner &&
            sha256(targetSigner.toByteArray()) == WATCH_SIGNER_SHA
        ) { "Pinned same-signer Watch46 and test APK required" }

        val cue = ByteArray(CUE_BYTES)
        DataInputStream(testContext.assets.open("watch-public-cue/live.pcm")).use {
            it.readFully(cue)
            check(it.read() == -1) { "Unexpected public cue length" }
        }
        check(sha256(cue) == CUE_SHA) { "Public cue hash mismatch" }
        if (mode == "offline") {
            offline(cue)
            return
        }

        check(args.getString("live_opt_in") == "watch46_public_cue_e_once") { "E Live opt-in missing" }
        check(args.getString("pair_review") == "approved_public_idle_pair") { "Pair approval missing" }
        check(args.getString("cue_sha256") == CUE_SHA) { "Expected public cue hash missing" }
        val nonce = args.getString("operator_nonce").orEmpty()
        check(nonce.matches(Regex("[0-9a-f]{32}"))) { "Operator nonce missing or malformed" }
        val approval = sha256("watch46-public-live-v55-e:$nonce:$CUE_SHA".toByteArray()).take(24)
        check(args.getString("approval_hash") == approval) { "Operator approval hash mismatch" }
        runLive(app, cue)
    }

    private fun runLive(app: WatchApp, cue: ByteArray) = runBlocking {
        val deadline = SystemClock.elapsedRealtime() + 47_000
        val pcm = PublicCueAudio(cue, deadline)
        val run = withContext(Dispatchers.Main.immediate) { LiveRun(app, pcm) }
        var result = "time_limit"
        try {
            result = withTimeoutOrNull(45_000) {
                withContext(Dispatchers.Main.immediate) { run.execute() }
            } ?: "time_limit"
        } catch (cancelled: CancellationException) {
            result = "cancelled"
            throw cancelled
        } catch (_: Exception) {
            result = "lab_refused"
        } finally {
            // Fence the native callbacks before waiting for main-thread teardown.
            pcm.stop()
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.Main.immediate) { run.finish(result == "both_signals") }
                } catch (_: Exception) {
                    result = "teardown_failed"
                }
                if (result == "both_signals") {
                    result = when {
                        pcm.failure() != null -> "media_revoked"
                        !run.closeConfirmed -> "finalization_unconfirmed"
                        !run.controlEnded -> "teardown_failed"
                        else -> result
                    }
                }
                if (run.spent) {
                    result = try {
                        run.writeEvidence(result)
                    } catch (_: Exception) {
                        error("E Live report could not be written")
                    }
                }
            }
        }
        check(result == "both_signals" && pcm.failure() == null) {
            "E Live did not complete ($result)"
        }
    }

    private class LiveRun(private val app: WatchApp, private val pcm: PublicCueAudio) {
        private val runtime = app.live
        private val voice = app.voice
        private val fence = RuntimeFence(runtime)
        private val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
        private val directory = File(app.cacheDir, "watch-public-cue-v55-e")
        private val originalFactory = runtime.mediaFactory
        private val originalRecognizer = voice.wake.qaFixtureRecognizer
        private val activities = ActivityLifecycleMonitorRegistry.getInstance()
        private var lifecycleInstalled = false
        private var launchRequested = false
        private var submitted = false
        private var finished = false
        private var revision = -1L
        private var control: Any? = null
        private var media: WatchLabWebRtcMedia? = null
        var closeConfirmed = false
            private set
        var controlEnded = false
            private set
        var spent = false
            private set

        // Keep fixture recognition in place until the Activity launched by the lab has paused.
        private val lifecycle = ActivityLifecycleCallback { activity, stage ->
            if (finished && activity is WatchActivity) {
                if (stage == Stage.CREATED || stage == Stage.RESUMED) activity.finish()
                if (stage == Stage.PAUSED || stage == Stage.STOPPED || stage == Stage.DESTROYED) restoreRecognizer()
            }
        }

        suspend fun execute(): String {
            check(!app.isInForeground && watchActivities().isEmpty() && !voice.wakeListening.value &&
                !voice.backgroundStatus.value.microphone && idleBeforeStart()
            ) { "Watch must start idle with no Activity, Live control or recognizer window" }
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
            val ready = withTimeoutOrNull(8_000) {
                while (!readyForWake()) delay(25)
                true
            } ?: false
            if (!ready) return "wake_window_unavailable"

            revision = app.settings.value.revision
            check(directory.mkdir()) { "E cache is occupied or unavailable" }
            check(File(directory, "spent").createNewFile()) { "E spent marker could not be created" }
            spent = true
            runtime.mediaFactory = {
                claimWakeControl()
                val generation = fence.generation()
                check(!finished && media == null && control != null && control === fence.control() &&
                    fence.directOnly() && runtime.isCurrent(generation) && policy(revision) &&
                    app.isInForeground && speakerSelected() && !runtime.listenOnlyMedia()
                ) { "Public cue media is outside the owned ordinary direct call" }
                WatchLabWebRtcMedia(app, pcm) {
                    val settings = app.settings.value
                    runtime.isCurrent(generation) && app.isInForeground && settings.revision == revision &&
                        settings.watchLiveEnabled && settings.watchWakeEnabled && !settings.privateAudio &&
                        !runtime.state.value.listenOnly && microphoneAllowed() && speakerSelected()
                }.also { media = it }
            }

            val generation = voice.wake.wake.generation
            submitted = true
            voice.wake.qaHeard("루미야", final = true, generation = generation)
            val requested = withTimeoutOrNull(6_000) {
                while (control == null && policy(revision) && app.isInForeground) {
                    claimWakeControl()
                    if (control == null) delay(25)
                }
                control != null
            } ?: false
            if (!requested) return "wake_start_unconfirmed"

            while (true) {
                if (!app.isInForeground || !policy(revision)) {
                    pcm.revoke("authority_lost")
                    return "authority_lost"
                }
                if (pcm.failure() != null) return "media_revoked"
                val state = runtime.state.value
                if (control !== fence.control() || (!state.active && !state.pending)) return "owned_control_ended"
                if (pcm.stopped()) return "media_stopped"
                if (pcm.responseSettled(SystemClock.elapsedRealtime())) return "both_signals"
                delay(25)
            }
        }

        /** The only process-local capture settlement installed by the phrase-only wake Start. */
        private fun claimWakeControl() {
            if (submitted && control == null && runtime.state.value.pending && fence.hasWakeSettlement()) {
                control = fence.control()
            }
        }

        private fun idleBeforeStart(): Boolean {
            val live = runtime.state.value
            val talk = app.talk.value
            return fence.control() == null && !live.active && !live.pending && !voice.capturing &&
                !voice.wakeEpisodePending && talk.phase == WatchPhase.IDLE &&
                talk.speakingTurnId == null && talk.earlier.isEmpty() && talk.replayingTurnId == null
        }

        private fun readyForWake() = app.isInForeground &&
            activities.getActivitiesInStage(Stage.RESUMED).any { it is WatchActivity && it.hasWindowFocus() } &&
            voice.wake.qaFixtureRecognizer && idleBeforeStart() && policy() &&
            app.phoneReachable.value == true && voice.wake.wake.enabledHere && voice.wakeListening.value &&
            WakePhrasePatterns.leadingRequest(app.settings.value.wakePatterns, "루미야") == ""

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
                    claimWakeControl()
                    if (control != null && control === fence.control()) {
                        try {
                            if (graceful && pcm.failure() == null && policy(revision) &&
                                app.isInForeground && speakerSelected()
                            ) {
                                closeConfirmed = media?.finalizeSession() == true
                                if (!app.isInForeground || !policy(revision)) pcm.revoke("authority_lost")
                            }
                        } finally {
                            if (control === fence.control()) runtime.end()
                            val state = runtime.state.value
                            controlEnded = control !== fence.control() && !state.active && !state.pending &&
                                !state.inputActive
                        }
                    } else if (control == null && fence.control() == null && voice.wakeEpisodePending) {
                        // Cancel only the still-pending fixture wake handoff. It must not fire after restoring the factory.
                        voice.wake.wake.onBusy()
                    }
                }
            } finally {
                if (spent) runtime.mediaFactory = originalFactory
                if (lifecycleInstalled) {
                    val ownedActivities = watchActivities()
                    ownedActivities.forEach { it.finish() }
                    if (!app.isInForeground && (!launchRequested || ownedActivities.isNotEmpty())) restoreRecognizer()
                }
            }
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

        fun writeEvidence(result: String): String {
            var outcome = result
            val report = pcm.report().put("mode", "live_wake_fixture").put("trial", "v55-e")
                .put("cue_sha256", CUE_SHA)
                .put("wake_submitted", submitted).put("wake_control_claimed", control != null)
                .put("direct_peer_created", media?.peerCreated == true)
                .put("remote_description_applied", media?.remoteDescriptionApplied == true)
                .put("media_setup_step", media?.setupStep?.name ?: JSONObject.NULL)
                .put("provider_error", media?.providerError?.report() ?: JSONObject.NULL)
                .put("close_sent", media?.closeSent == true).put("close_confirmed", closeConfirmed)
                .put("provider_closed_observed", media?.providerClosedObserved == true)
                .put("control_ended", controlEnded)
            if (result == "both_signals") {
                if (!policy(revision)) {
                    outcome = "authority_lost"
                } else {
                    val wavs = runCatching { saveWav("decoded.wav", false) to saveWav("playback.wav", true) }
                    wavs.onSuccess { (decoded, playback) ->
                        report.put("decoded_wav_sha256", decoded).put("playback_wav_sha256", playback)
                    }.onFailure { outcome = "wav_export_failed" }
                }
            }
            report.put("result", outcome)
            writeAtomically("report.json") { it.write((report.toString(2) + "\n").toByteArray()) }
            return outcome
        }

        private fun saveWav(name: String, fromPlayback: Boolean): String {
            val digest = MessageDigest.getInstance("SHA-256")
            writeAtomically(name) { pcm.writeWav(fromPlayback, DigestOutputStream(it, digest)) }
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
        fun directOnly() = direct.getBoolean(runtime) &&
            !automatic.getBoolean(runtime) && !privateOutput.getBoolean(runtime)
        fun hasWakeSettlement() = wakeSettlement.get(runtime) != null

        private fun field(name: String) = WatchLiveVoiceRuntime::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }
    }

    private fun offline(cue: ByteArray) {
        val pcm = PublicCueAudio(cue, SystemClock.elapsedRealtime() + 16_000)
        val buffer = ByteBuffer.allocateDirect(PublicCueAudio.FRAME_BYTES)
        val frame = ByteArray(buffer.capacity())
        fun step(output: PublicCueAudio = pcm, rate: Int = PublicCueAudio.RATE, authorized: Boolean = true): Long {
            val timestamp = output.fill(buffer, AudioFormat.ENCODING_PCM_16BIT, 1, rate, 0) { authorized }
            buffer.get(frame)
            return timestamp
        }
        fun zero() = check(frame.all { it == 0.toByte() })

        pcm.output(true)
        pcm.providerInputReceived { true }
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
        repeat(PublicCueAudio.PREROLL_FRAMES) { step(); zero() }

        val digest = MessageDigest.getInstance("SHA-256")
        for (offset in cue.indices step frame.size) {
            step()
            val length = minOf(frame.size, cue.size - offset)
            digest.update(frame, 0, length)
            if (length < frame.size) check(frame.copyOfRange(length, frame.size).all { it == 0.toByte() })
        }
        check(pcm.cueComplete() && hex(digest.digest()) == CUE_SHA)
        check(pcm.report().isNull("provider_input_ms"))
        pcm.providerInputReceived { true }
        check(!pcm.report().isNull("provider_input_ms"))
        pcm.started() // a duplicate event cannot rewind the source
        step()
        zero()
        val decoded = ByteBuffer.wrap(byteArrayOf(1, 0, 2, 0))
        val playback = ByteBuffer.wrap(byteArrayOf(3, 0))
        pcm.receive(false, decoded, 16, 16_000, 1, 2) { true }
        pcm.receive(true, playback, 16, 48_000, 1, 1) { true }
        pcm.receive(true, playback, 8, 48_000, 1, 1) { true }
        pcm.stop()
        pcm.receive(false, decoded, 16, 16_000, 1, 2) { true }
        pcm.output(true)
        step(rate = 44_100) // Late callbacks during teardown stay silent without changing the outcome.
        zero()
        fun wav(fromPlayback: Boolean, expectedRate: Int, expectedPcm: ByteArray) {
            val out = ByteArrayOutputStream()
            pcm.writeWav(fromPlayback, out)
            val bytes = out.toByteArray()
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            check(bytes.size == 44 + expectedPcm.size && header.getInt(4) == 36 + expectedPcm.size &&
                header.getShort(20).toInt() == 1 && header.getShort(22).toInt() == 1 &&
                header.getInt(24) == expectedRate && header.getShort(34).toInt() == 16 &&
                header.getInt(40) == expectedPcm.size && bytes.copyOfRange(44, bytes.size).contentEquals(expectedPcm))
        }
        wav(false, 16_000, decoded.array())
        wav(true, 48_000, playback.array())
        val report = pcm.report()
        check(report.getJSONObject("input").getLong("samples") == CUE_BYTES / 2L)
        check(report.getJSONObject("decoded").getLong("sum_abs") == 3L)
        check(report.getJSONObject("playback").getLong("rejected_frames") == 1L)

        val revoked = PublicCueAudio(cue, SystemClock.elapsedRealtime() + 2_000)
        revoked.started()
        revoked.output(true)
        step(revoked, authorized = false)
        zero()
        step(revoked) // an authority loss is terminal
        zero()
        check(revoked.failure() == "authority_lost")
        val wrongFormat = PublicCueAudio(cue, SystemClock.elapsedRealtime() + 2_000)
        step(wrongFormat, rate = 44_100)
        zero()
        check(wrongFormat.failure() == "input_format")
        checkProviderErrorReport()
    }

    private fun checkProviderErrorReport() {
        val event = JSONObject().put("error", JSONObject().put("type", "invalid_request_error")
            .put("param", "type").put("code", "invalid_value").put("client_event_id", "fixture-event")
            .put("message", "fixture text"))
        val known = PublicCueProviderError.from(event).report()
        check(known.length() == 4 && known.getString("provider_class") == "INVALID_REQUEST" &&
            known.getBoolean("command_correlated") && known.getString("provider_field") == "TYPE" &&
            known.getString("provider_code") == "INVALID_VALUE")
        val unknown = PublicCueProviderError.from(JSONObject().put("error", JSONObject()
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
        private const val WATCH_SIGNER_SHA = "6577673923c79a156a11d49ef6a9fa4625209d43575874f8e0afddc5c331da07"
        private const val CUE_BYTES = 811_008
        private const val CUE_SHA = "bb2e15de95d80e1c06533b7c030c3c8ac9a290b8bd374889703f1d9b4c2847b9"

        private fun sha256(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
