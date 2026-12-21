package com.rumi.hermesvoice.watch

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Optional continuation of the existing Q request driver. Only the automatic media is
 * observed here. All media methods, events, audio and route admission use the original adapter. */
internal class WatchP2WProbe(private val app: WatchApp, private val liveStatus: LabLiveStatusCategories) {
    private val args = InstrumentationRegistry.getArguments()
    private val nonce = args.getString("operator_nonce").orEmpty()
    val liveOn = args.getString("p2w_watch_live") == "on"
    private val target = args.getString("p2w_watch_target").orEmpty()
    private val before = args.getString("p2w_before").orEmpty()
    private val setup = args.getString("p2w_setup").orEmpty()
    private val revision = args.getString("p2w_revision")?.toLongOrNull() ?: -1L
    private val pieces = args.getString("p2w_pieces").orEmpty().split(',')
    private val dir = File(app.cacheDir, "p2w-lab/$nonce")
    private val prior = app.reader.value
    private val priorFactory = app.live.mediaFactory
    private val priorRecognizer = app.voice.wake.qaFixtureRecognizer
    private val report = JSONObject().put("nonce", nonce)
        .put("watch_live", if (liveOn) "on" else "off")
    private val media = mutableListOf<ObservedMedia>()
    private var installedFactory: (() -> WatchLiveMedia)? = null
    private var openObserver: Job? = null
    private var automaticOpenSeen = false
    private var requestEnded = false
    private var playoutObserved = false
    private var selectionChanged = false
    private var ownsActivity = false

    init {
        check(nonce.matches(Regex("[0-9a-f]{32}")) && args.getString("p2w_watch_live") in setOf("on", "off"))
        check((listOf(target, before, setup) + pieces).all { it.matches(Regex("[0-9a-f]{64}")) })
        check(pieces.size in 1..32 && revision > 0 && dir.mkdirs())
    }

    private fun hash(text: String) = labSha256(text.toByteArray(Charsets.UTF_8))
    private fun settingsHash() = hash(app.settings.value.copy(revision = 0).toJson())

    suspend fun selectTarget() {
        withTimeout(20_000) {
            while (app.settings.value.revision != revision || settingsHash() != setup) delay(100)
        }
        check(app.settings.value.watchLiveEnabled == liveOn && !app.settings.value.privateAudio)
        report.put("settings_setup_sha256", settingsHash()).put("settings_revision_setup", revision)
            .put("watch_live_effective", app.settings.value.watchLiveEnabled)
            .put("private_audio", app.settings.value.privateAudio)
            .put("late_reply_live_mic", app.settings.value.lateReplyLiveMic)
            .put("live_idle_seconds", app.settings.value.liveIdleSeconds)
        app.openSelector()
        app.refreshSessionTitlesOnResume()
        withTimeout(30_000) {
            while (app.reader.value.sessions.status != LoadStatus.READY ||
                app.reader.value.sessions.pendingReqId != null ||
                app.reader.value.sessions.rows.none { hash(it.id) == target }) delay(100)
        }
        val row = app.reader.value.sessions.rows.single { hash(it.id) == target }
        selectionChanged = true
        app.selectSession(row.id)
        withTimeout(15_000) {
            while (app.reader.value.selectedSessionId != row.id ||
                app.reader.value.selectedHistory?.status != LoadStatus.READY) delay(100)
        }
        report.put("watch_request_target_sha256", hash(row.id))

        // The foreground fixture window may have expired during the reader round trips.
        // Replace even a still-open window so both P2W modes have a full window to submit.
        val voice = app.voice
        check(app.isInForeground && voice.wake.qaFixtureRecognizer && app.settings.value.revision == revision &&
            !voice.capturing && !voice.wakeEpisodePending && !app.live.state.value.active &&
            !app.live.state.value.pending && app.talk.value.phase == WatchPhase.IDLE
        ) { "P2W fixture refresh requires the idle selected Watch" }
        voice.wake.wake.onBusy()
        voice.wake.wake.rearm("p2w_selection")
    }

    /** Keep one factory installed from before the Q request through the automatic call.
     * The runtime has already classified the open before invoking its media factory. */
    fun installFactory(requestFactory: () -> WatchLiveMedia, isAutomatic: () -> Boolean) {
        check(liveOn && installedFactory == null && app.live.mediaFactory === priorFactory)
        val factory: () -> WatchLiveMedia = {
            when {
                isAutomatic() -> {
                    automaticOpenSeen = true
                    ObservedMedia(priorFactory(), pieces).also { media += it }
                }
                requestEnded -> priorFactory()
                else -> requestFactory()
            }
        }
        app.live.mediaFactory = factory
        installedFactory = factory
        // Observe the published open even if admission fails before media construction.
        openObserver = app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            app.live.state.collect { state ->
                if (state.active && isAutomatic()) automaticOpenSeen = true
            }
        }
    }

    fun requestEnding() {
        check(installedFactory != null && app.live.mediaFactory === installedFactory)
        requestEnded = true
    }

    suspend fun waitForDelivery() {
        check(File(dir, "request-done").createNewFile())
        if (liveOn) {
            withTimeout(220_000) {
                while (media.none { it.playoutObserved() }) delay(100)
            }
            playoutObserved = true
            Log.i("HermesVoiceP2W", "watch report_playout nonce=$nonce")
            check(File(dir, "watch-played").createNewFile())
        }
        // The Phone verifies the exact original-session receipt and then hangs up. Keep this
        // instrumentation/Activity alive until the revised original settings arrive.
        withTimeout(150_000) { while (!File(dir, "finish").isFile) delay(100) }
        withTimeout(25_000) { while (settingsHash() != before) delay(100) }
        report.put("settings_restored", true).put("settings_after_sha256", settingsHash())
        report.put("settings_revision_restore", app.settings.value.revision)
        if (liveOn) {
            check(media.size in 1..2 && media.last().playoutObserved() &&
                media.dropLast(1).all { it.silent() })
        }
        report.put("completed", true)
    }

    /** Q's Live-only policy does not apply to this branch. The same authorized recognized
     * request goes through the real WatchVoiceRuntime legacy wake/turn upload path. */
    fun off(input: WatchLabHInput) = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            var observer: WatchLabHHandoff? = null
            val port = WatchLabHWakePort(app.voice.wake.wake)
            try {
                check(!liveOn && !app.isInForeground && !app.live.state.value.active &&
                    app.talk.value.phase == WatchPhase.IDLE && !app.voice.capturing)
                app.voice.wake.qaFixtureRecognizer = true
                app.startActivity(Intent(app, WatchActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("hv_qa_recognizer", "fixture"))
                ownsActivity = true
                withTimeout(15_000) { while (!app.isInForeground) delay(100) }
                selectTarget()
                withTimeout(15_000) { while (!app.voice.wakeListening.value || app.phoneReachable.value != true) delay(50) }
                val expected = input.expectedRequest(app.settings.value.wakePatterns)
                input.claimNonce(app.cacheDir)
                var forwarded = false
                observer = port.observe(input.mode, expected, allowed = {
                    app.isInForeground && app.settings.value.revision == revision &&
                        !app.settings.value.watchLiveEnabled && !app.voice.capturing
                }) { forwarded = true }
                liveStatus.start(app.live.state)
                app.voice.wake.qaHeard(input.text, final = true, generation = app.voice.wake.wake.generation)
                withTimeout(15_000) { while (!forwarded) delay(50) }
                check(!observer.refused && observer.handoffs == 1)
                report.put("request_forwarded", true)
                // Wait for the real turn's result. The Phone's separate owner admission marker
                // is required by the orchestrator even if the Watch turn has already finished.
                withTimeout(100_000) {
                    while (app.talk.value.phase != WatchPhase.IDLE || app.talk.value.waitingCount != 0 ||
                        app.voice.wakeEpisodePending || app.talk.value.speakingTurnId != null) delay(100)
                }
                waitForDelivery()
            } finally {
                withContext(NonCancellable) {
                    observer?.let(port::restore)
                    cleanup()
                }
            }
        }
    }

    fun requestForwarded() { report.put("request_forwarded", true) }

    suspend fun cleanup() {
        val factoryRetained = installedFactory != null && app.live.mediaFactory === installedFactory
        openObserver?.cancel()
        try {
            // End only the request/automatic media owned by this run, then restore the UI selection.
            try {
                if (liveOn && report.optBoolean("request_forwarded")) app.live.end()
                else if (liveOn && (app.live.state.value.active || app.live.state.value.pending)) app.live.hangup()
            } finally {
                app.live.mediaFactory = priorFactory
            }
            if (selectionChanged) {
                app.openSelector()
                val selected = prior.selectedSessionId
                if (selected != null) {
                    app.selectSession(selected)
                    if (prior.surface == ReaderSurface.SESSIONS) app.openSelector()
                } else {
                    app.openFixedReader(prior.fixed?.kind ?: FixedReader.ROUTING)
                    if (prior.fixed == null) app.closeFixedReader()
                }
            }
            report.put("selection_restored", app.reader.value.selectedSessionId == prior.selectedSessionId)
            // Failure paths also wait briefly for the Phone's finally-published settings.
            withTimeoutOrNull(25_000) { while (settingsHash() != before) delay(100) }
            report.put("settings_restored", settingsHash() == before)
                .put("settings_after_sha256", settingsHash()).put("settings_revision_restore", app.settings.value.revision)
        } finally {
            if (liveOn) reportAutomatic(factoryRetained)
            app.voice.wake.qaFixtureRecognizer = priorRecognizer
            if (ownsActivity) Stage.values().filter { it != Stage.DESTROYED }
                .flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                .filterIsInstance<WatchActivity>().distinct().forEach { it.finish() }
            liveStatus.appendTo(report)
            File(dir, "watch-report.json").writeText(report.toString())
        }
    }

    /** Preserve all partial evidence, including a timeout before watch-played or finish. */
    private fun reportAutomatic(factoryRetained: Boolean) {
        val observed = media.map { it.snapshot() }
        val last = observed.lastOrNull()
        val outputSeen = observed.any { it.getInt("raw_output_signals") > 0 }
        val stage = when {
            installedFactory == null -> "factory_not_installed"
            !factoryRetained -> "factory_replaced"
            !automaticOpenSeen -> "automatic_open_missing"
            observed.isEmpty() -> "media_not_wrapped"
            observed.size !in 1..2 || media.dropLast(1).any { !it.silent() } -> "unexpected_media_count"
            last == null -> "media_not_wrapped"
            !last.getBoolean("activity_observer_installed") -> "activity_observer_missing"
            !last.getBoolean("result_pieces_matched") -> "result_pieces_unmatched"
            !outputSeen -> "output_not_seen"
            last.getInt("output_signals") < 3 -> "matched_output_insufficient"
            last.getInt("assistant_done") == 0 -> "assistant_done_missing"
            !playoutObserved -> "playout_not_settled"
            else -> "playout_observed"
        }
        report.put("factory_installed", installedFactory != null)
            .put("factory_retained", factoryRetained)
            .put("automatic_open_seen", automaticOpenSeen)
            .put("media_wrapped", observed.isNotEmpty())
            .put("output_seen", outputSeen)
            .put("playout_stage", stage)
            .put("automatic_media_count", observed.size)
            .put("media", JSONArray(observed))
    }

    /** A successful send is observed after the real adapter accepts it. Speech energy is
     * measured by the production adapter's own post-playout/AudioTrack activity callback. */
    private class ObservedMedia(private val actual: WatchLiveMedia, private val pieces: List<String>) : WatchLiveMedia by actual {
        private val sends = mutableListOf<String>()
        private var outputSignals = 0
        private var lastSignal = 0L
        private var assistantDone = 0
        private var rawOutputSignals = 0
        private var rawTurnDone = 0
        private var activityObserverInstalled = false

        override fun send(json: String): Boolean {
            val event = runCatching { JSONObject(json) }.getOrNull()
            val content = when {
                event?.optString("type") == "session.context.append" && event.optString("channel") == "speakable" ->
                    event.optJSONArray("content")?.optJSONObject(0)?.optString("text")
                event?.optString("type") == "session.commentary.append" -> event.optString("content")
                else -> null
            }
            val digest = content?.takeIf { it.isNotEmpty() }?.let { labSha256(it.toByteArray(Charsets.UTF_8)) }
            val sent = actual.send(json)
            if (sent && digest != null) synchronized(this) {
                sends += digest
            }
            return sent
        }

        override suspend fun connect(signal: suspend (String) -> String, event: (String) -> Unit) =
            actual.connect(signal) { raw ->
                synchronized(this) {
                    val packet = runCatching { JSONObject(raw) }.getOrNull()
                    if (packet != null && packet.optString("type") == "turn.done") {
                        rawTurnDone++
                        val turn = packet.optJSONObject("turn") ?: packet
                        if (matched() &&
                            ((turn.opt("assistant_transcript") as? String)?.isNotBlank() == true ||
                                (turn.optString("role") == "assistant" && (turn.opt("transcript") as? String)?.isNotBlank() == true))) assistantDone++
                    }
                }
                event(raw)
            }

        override fun observeActivity(listener: (Boolean) -> Unit) {
            actual.observeActivity { input ->
                synchronized(this) {
                    if (!input) {
                        rawOutputSignals++
                        if (matched()) {
                            outputSignals++
                            lastSignal = SystemClock.elapsedRealtime()
                        }
                    }
                }
                listener(input)
            }
            synchronized(this) { activityObserverInstalled = true }
        }

        private fun matched() = pieces.all { it in sends }
        @Synchronized fun silent() = rawOutputSignals == 0 && assistantDone == 0
        @Synchronized fun playoutObserved() = matched() && outputSignals >= 3 && assistantDone >= 1 &&
            SystemClock.elapsedRealtime() - lastSignal >= 2_000

        @Synchronized fun snapshot() = JSONObject().put("speakable_hashes", JSONArray(sends))
            .put("result_piece_counts", JSONArray(pieces.map { expected -> sends.count { it == expected } }))
            .put("result_pieces_matched", matched()).put("activity_observer_installed", activityObserverInstalled)
            .put("raw_output_signals", rawOutputSignals).put("raw_turn_done", rawTurnDone)
            .put("output_signals", outputSignals).put("assistant_done", assistantDone)
    }
}

/** Observe the pre-run replica before Phone changes any of its settings. */
@RunWith(AndroidJUnit4::class)
class WatchP2WBaselineTest {
    @Test fun snapshot() {
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("lab_nonce").orEmpty()
        check(nonce.matches(Regex("[0-9a-f]{32}")))
        val app = WatchApp.from(InstrumentationRegistry.getInstrumentation().targetContext)
        val snapshot = withContextOnMain(app)
        val file = File(app.cacheDir, "p2w-baseline-$nonce.json")
        check(file.createNewFile())
        file.writeText(snapshot.put("nonce", nonce).toString())
    }

    private fun withContextOnMain(app: WatchApp) = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            check(!app.isInForeground && !app.live.state.value.active && !app.live.state.value.pending &&
                !app.voice.capturing && !app.voice.wakeEpisodePending && app.talk.value.phase == WatchPhase.IDLE)
            val settings = app.settings.value
            JSONObject().put("settings_sha256", labSha256(settings.copy(revision = 0).toJson().toByteArray(Charsets.UTF_8)))
                .put("revision", settings.revision).put("watch_live", settings.watchLiveEnabled)
        }
    }
}
