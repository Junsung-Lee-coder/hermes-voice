package com.rumi.hermesvoice.watch

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import com.rumi.hermesvoice.core.live.LiveTranscriptNormalizer
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The paired Watch's own settings replica, player and direct provider media. */
@RunWith(AndroidJUnit4::class)
class WatchProactiveLabTest {
    @Test fun observeForeignReply() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("p93_nonce").orEmpty()
        val mode = args.getString("p93_mode").orEmpty()
        val watchLive = args.getString("p93_watch_live") == "on"
        val before = args.getString("p93_before").orEmpty()
        val revision = args.getString("p93_before_revision")?.toLongOrNull() ?: -1
        check(nonce.matches(Regex("[a-f0-9]{32}")) && before.matches(Regex("[a-f0-9]{64}")) &&
            revision >= 0 && mode in setOf("transcribe", "live", "structured") &&
            (mode == "structured" || watchLive == (mode == "live")))
        val app = WatchApp.from(instrument.targetContext)
        val report = JSONObject().put("nonce", nonce).put("completed", false).put("provider_observer_attached", false)
        val passed = try {
            runBlocking { withContext(Dispatchers.Main.immediate) { observe(app, nonce, mode, watchLive, before, revision, report) } }
        } catch (_: Throwable) { false }
        report.put("completed", passed)
        instrument.sendStatus(2, Bundle().apply { putString("j84_report", report.toString()) })
        check(passed) { "P93 Watch observer failed; see numeric report" }
    }

    private suspend fun observe(app: WatchApp, nonce: String, mode: String, watchLive: Boolean,
                                before: String, revision: Long, report: JSONObject): Boolean = coroutineScope {
        val dir = File(app.cacheDir, "p93-lab/$nonce")
        check(dir.mkdirs())
        fun hash() = labSha256(app.settings.value.copy(revision = 0).toJson().toByteArray(Charsets.UTF_8))
        fun idle() = !app.live.state.value.active && !app.live.state.value.pending && !app.voice.capturing &&
            !app.voice.wakeEpisodePending && app.talk.value.phase == WatchPhase.IDLE && app.talk.value.speakingTurnId == null
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        val oldNotifications = manager.activeNotifications.map { it.key }.toSet()
        val sentence = "Public test notice ${nonce.take(8)} reached the voice app."
        val priorFactory = app.live.mediaFactory
        val media = mutableListOf<ObservedMedia>()
        val playing = mutableSetOf<String>()
        var liveSeen = false
        var callStartedAt: Long? = null
        var noCapture = true
        var posted = 0
        var ownsControl = false
        var ownsActivity = false
        var observer: Job? = null
        var talkObserver: Job? = null
        var notificationObserver: Job? = null
        var passed = false
        fun reportMedia(): Int {
            val observed = media.singleOrNull()
            if (observed != null) return observed.proof(report, nonce.take(8))
            report.put("provider_report_sent", false).put("provider_playout", false)
                .put("provider_output_activity_count", 0).put("provider_assistant_done", false)
                .put("provider_output_quiet_ms", -1L).put("provider_observer_error_count", 0)
                .put("provider_raw_assistant_caption_event_count", 0)
            return ProactiveProviderCaptions().report(report, nonce.take(8), null)
        }
        fun finish() = dir.listFiles()?.singleOrNull { it.name.startsWith("finish-") }
        try {
            check(idle() && !app.isInForeground && hash() == before && app.settings.value.revision == revision)
            report.put("idle_at_start", true).put("settings_before_sha256", before).put("settings_revision_before", revision)
            check(File(dir, "started").createNewFile())
            val markerPattern = Regex("setup-([a-f0-9]{64})-(\\d{1,19})-([a-f0-9]{64})")
            val setupMarker = withTimeout(145_000) {
                while (true) {
                    check(finish() == null)
                    val marker = dir.listFiles()?.mapNotNull { markerPattern.matchEntire(it.name) }?.singleOrNull()
                    if (marker != null) return@withTimeout marker
                    delay(100)
                }
                error("unreachable")
            }
            val setupHash = setupMarker.groupValues[1]
            val setupRevision = setupMarker.groupValues[2].toLong()
            check(setupRevision > revision)
            withTimeout(30_000) {
                while (hash() != setupHash || app.settings.value.revision != setupRevision) {
                    check(finish() == null)
                    delay(100)
                }
            }
            withTimeout(10_000) { app.refreshPhoneReachable() }
            check(!app.settings.value.phoneLiveEnabled && app.settings.value.watchLiveEnabled == watchLive &&
                !app.settings.value.privateAudio && app.settings.value.wakeLocation == WakeLocation.OFF &&
                !app.settings.value.lateReplyLiveMic && app.phoneSignedIn && app.phoneReachable.value == true)
            report.put("settings_setup_sha256", setupHash).put("settings_revision_setup", setupRevision)
                .put("watch_live", app.settings.value.watchLiveEnabled)
            val node = withTimeout(10_000) { Wearable.getNodeClient(app).localNode.await().id }
            // Live's automatic reopen consumes a retained real Watch control. Open Talk
            // and hang up when the paired Watch receives the media open, before the test stimulus.
            check(labSha256(node.toByteArray(Charsets.UTF_8)) == setupMarker.groupValues[3])
            if (watchLive) {
                app.startActivity(Intent(app, WatchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ownsActivity = true
                withTimeout(15_000) { while (!app.isInForeground) delay(100) }
                check(app.live.start())
                ownsControl = true
                withTimeout(45_000) { while (!app.live.state.value.active) delay(50) }
                app.live.hangup()
                withTimeout(15_000) { while (!idle()) delay(100) }
            }
            // Observe real production callbacks from this point. The warm-up control
            // and its media never count as delivery for the forthcoming foreign row.
            app.live.mediaFactory = { ObservedMedia(priorFactory(), sentence, callStartedAt).also { media += it } }
            observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                app.live.state.collect { state ->
                    if (state.active) {
                        if (!liveSeen) callStartedAt = SystemClock.elapsedRealtime()
                        liveSeen = true
                        noCapture = noCapture && state.listenOnly && !state.inputActive
                    }
                }
            }
            talkObserver = launch(start = CoroutineStart.UNDISPATCHED) {
                app.talk.collect { state -> state.speakingTurnId?.let { playing += it } }
            }
            notificationObserver = launch(start = CoroutineStart.UNDISPATCHED) {
                while (true) {
                    posted = maxOf(posted, manager.activeNotifications.count {
                        it.key !in oldNotifications && it.tag?.endsWith("#proactive") == true
                    })
                    delay(100)
                }
            }
            check(hash() == setupHash && app.settings.value.revision == setupRevision && idle())
            val armedFile = File(dir, "armed.json.new")
            armedFile.writeText(JSONObject().put("nonce", nonce).put("settings_sha256", setupHash)
                .put("revision", setupRevision).put("watch_fingerprint", labSha256(node.toByteArray(Charsets.UTF_8))).toString())
            check(armedFile.renameTo(File(dir, "armed.json")))
            report.put("armed", true)
            withTimeout(750_000) { while (finish() == null) delay(100) }
            withTimeout(25_000) { while (hash() != before || !idle()) delay(100) }
            val sentenceCount = reportMedia()
            noCapture = noCapture && media.none { it.hasInput() }
            report.put("live_seen", liveSeen).put("no_capture", noCapture).put("live_media_count", media.size)
                .put("tts_turn_count", playing.size).put("follow_turns_only", playing.all { it.startsWith("follow-") })
                .put("notification_count", posted)
            passed = noCapture && posted == 0 && when (mode) {
                "transcribe" -> playing.size == 1 && playing.all { it.startsWith("follow-") } && !liveSeen && media.isEmpty()
                "live" -> liveSeen && media.size == 1 && playing.isEmpty() && sentenceCount == 1 &&
                    report.optBoolean("provider_report_sent") && report.optBoolean("provider_playout")
                else -> playing.isEmpty() && !liveSeen && media.isEmpty()
            }
        } finally {
            withContext(NonCancellable) {
                if (!report.has("provider_caption_event_count")) reportMedia()
                observer?.cancelAndJoin(); talkObserver?.cancelAndJoin(); notificationObserver?.cancelAndJoin()
                app.live.mediaFactory = priorFactory
                if (ownsControl) app.live.end()
                val tag = finish()?.name?.removePrefix("finish-")?.takeIf { it.matches(Regex("t[a-f0-9]{32}#proactive")) }
                fun ours() = manager.activeNotifications.filter {
                    (tag != null && it.tag == tag) || (it.tag?.endsWith("#proactive") == true &&
                        it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == sentence)
                }
                val removed = ours()
                for (notice in removed) manager.cancel(notice.tag, notice.id)
                withTimeoutOrNull(5_000) { while (ours().isNotEmpty()) delay(100) }
                report.put("notification_removed", ours().isEmpty()).put("notification_count", maxOf(posted, removed.size))
                withTimeoutOrNull(25_000) { while (hash() != before) delay(100) }
                report.put("settings_restored", hash() == before).put("settings_after_sha256", hash())
                    .put("settings_revision_restore", app.settings.value.revision)
                if (ownsActivity) Stage.values().filter { it != Stage.DESTROYED }
                    .flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                    .filterIsInstance<WatchActivity>().distinct().forEach { it.finish() }
            }
        }
        passed && report.optBoolean("notification_removed") && report.getInt("notification_count") == 0 &&
            report.optBoolean("settings_restored")
    }

    /** Same real-adapter observation pattern as P2W, with the public sentence as the witness. */
    private class ObservedMedia(private val actual: WatchLiveMedia, private val sentence: String,
                                private val callStartedAt: Long?) : WatchLiveMedia by actual {
        private val sent = StringBuilder()
        private val captions = ProactiveProviderCaptions()
        // Decode raw provider events here, before the Watch relays them to the Phone.
        // LiveDialogue preserves turn boundaries and replaces provisional captions on a corrected final.
        private val dialogue = LiveDialogue("p93-watch-media", "p93-lab").apply { dialect = LiveDialect.FRAMELESS }
        private var inputActivity = false
        private var outputs = 0
        private var lastOutput = 0L
        private var assistantDone = false
        private var observerErrors = 0
        private var observerAttached = false
        private var rawAssistantCaptions = 0
        private fun matched() = ProactiveProviderCaptions.normalized(sent.toString())
            .contains(ProactiveProviderCaptions.normalized(sentence))
        override fun send(json: String): Boolean {
            val packet = runCatching { JSONObject(json) }.getOrNull()
            val content = when {
                packet?.optString("type") == "session.context.append" && packet.optString("channel") == "speakable" ->
                    packet.optJSONArray("content")?.optJSONObject(0)?.optString("text")
                packet?.optString("type") == "session.commentary.append" -> packet.optString("content")
                else -> null
            }
            val ok = actual.send(json)
            if (ok && content != null) synchronized(this) { sent.append(content) }
            return ok
        }
        override suspend fun connect(signal: suspend (String) -> String, event: (String) -> Unit) {
            synchronized(this) { observerAttached = true }
            actual.connect(signal) { raw ->
                val receivedAt = SystemClock.elapsedRealtime()
                synchronized(this) {
                    try {
                        val packet = runCatching { JSONObject(raw) }.getOrNull()
                        val type = packet?.optString("type").orEmpty()
                        if (type in outputCaptionTypes) rawAssistantCaptions++
                        if (type == "turn.created" || LiveTranscriptNormalizer.isTranscriptType(type)) {
                            for (caption in dialogue.receiveAll(raw).filterIsInstance<LiveEvent.Transcript>()) {
                                captions.observe(caption, receivedAt)
                            }
                        }
                        if (packet != null && type == "turn.done") {
                            val turn = packet.optJSONObject("turn") ?: packet
                            val final = (turn.opt("assistant_transcript") as? String) ?:
                                (turn.opt("transcript") as? String).takeIf { turn.optString("role") == "assistant" }
                            if (final != null) rawAssistantCaptions++
                            if (matched() && final?.isNotBlank() == true) assistantDone = true
                        }
                    } catch (_: Exception) {
                        // Report the observer failure without interfering with production event delivery.
                        observerErrors++
                    }
                    Unit
                }
                event(raw)
            }
        }
        override fun observeActivity(listener: (Boolean) -> Unit) {
            actual.observeActivity { capture ->
                synchronized(this) {
                    if (capture) inputActivity = true
                    else if (matched()) { outputs++; lastOutput = SystemClock.elapsedRealtime() }
                }
                listener(capture)
            }
        }
        @Synchronized fun hasInput() = inputActivity || captions.inputSeen

        @Synchronized fun proof(report: JSONObject, nonce: String): Int {
            val count = captions.report(report, nonce, callStartedAt)
            val quietMs = if (outputs > 0) SystemClock.elapsedRealtime() - lastOutput else -1L
            report.put("provider_report_sent", matched())
                .put("provider_output_activity_count", outputs).put("provider_assistant_done", assistantDone)
                .put("provider_output_quiet_ms", quietMs).put("provider_observer_error_count", observerErrors)
                .put("provider_observer_attached", observerAttached)
                .put("provider_raw_assistant_caption_event_count", rawAssistantCaptions)
                // A complete caption assembled from deltas can be delivered before turn.done.
                // In either case, the real adapter must witness output and its quiet interval.
                .put("provider_playout", matched() && !hasInput() && outputs >= 3 &&
                    (assistantDone || count == 1) && quietMs >= 2_000 && observerErrors == 0)
            return count
        }

        private companion object {
            val outputCaptionTypes = setOf("session.output_transcript.delta", "output_transcript.added",
                "response.output_audio_transcript.delta", "response.output_audio_transcript.done",
                "response.audio_transcript.delta", "response.audio_transcript.done")
        }
    }
}
