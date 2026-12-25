package com.rumi.hermesvoice.phone.live

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.background.DeviceLocalFlags
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveWire
import com.rumi.hermesvoice.core.net.HermesConversationPort
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.net.OutgoingAttachment
import com.rumi.hermesvoice.core.net.SubmittedTurn
import com.rumi.hermesvoice.core.net.TurnAcceptance
import com.rumi.hermesvoice.core.sessions.AppSessionRepository
import com.rumi.hermesvoice.core.sessions.HermesSessionsApi
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WakePhrasePatterns
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.RecipientEvent
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeClaim
import com.rumi.hermesvoice.core.wake.wakeDiagnosticTag
import com.rumi.hermesvoice.phone.MainActivity
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.ReplyAlertNotifier
import com.rumi.hermesvoice.phone.flushPhoneLabSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gates only the real results of the isolated session. Both the direct completion and the
 * independent history/reconciliation readers must wait, or the latter can speak the same row
 * before the former is released. Nothing is fabricated or delivered by this test.
 */
private class ResultGate(private val sessions: AppSessionRepository) {
    @Volatile private var target: String? = null
    @Volatile private var frontier = 0L
    @Volatile private var watchTarget: String? = null
    fun select(id: String, baseline: Long, watchId: String) {
        check(target == null)
        frontier = baseline
        watchTarget = watchId
        target = id
    }
    private val portField = AppSessionRepository::class.java.getDeclaredField("conversations").apply { isAccessible = true }
    private val apiField = AppSessionRepository::class.java.getDeclaredField("api").apply { isAccessible = true }
    private val port = portField.get(sessions) as HermesConversationPort
    val originalApi = apiField.get(sessions) as HermesSessionsApi
    val release = CompletableDeferred<Unit>()
    val completion = CompletableDeferred<RecipientEvent.Complete>()
    val forwarded = CompletableDeferred<Unit>()
    val submissions = AtomicInteger()
    val completeForwards = AtomicInteger()
    val historyHolds = AtomicInteger()
    val otherTargetSubmissions = AtomicInteger()
    val watchSubmissions = AtomicInteger()
    val watchLiveSubmissions = AtomicInteger()

    private fun held(turn: SubmittedTurn) = object : SubmittedTurn by turn {
        override suspend fun collect(timeoutMs: Long, onEvent: suspend (RecipientEvent) -> Unit) {
            turn.collect(timeoutMs) { event ->
                if (event is RecipientEvent.Complete) {
                    completion.complete(event)
                    release.await()
                    completeForwards.incrementAndGet()
                    onEvent(event)
                    forwarded.complete(Unit)
                } else onEvent(event)
            }
        }
    }

    private val wrappedPort = object : HermesConversationPort by port {
        override suspend fun submitLive(storedSessionId: String, text: String, voiceContext: String): SubmittedTurn {
            if (storedSessionId == watchTarget) watchLiveSubmissions.incrementAndGet()
            if (storedSessionId != target) return port.submitLive(storedSessionId, text, voiceContext)
            submissions.incrementAndGet()
            return held(port.submitLive(storedSessionId, text, voiceContext))
        }
        override suspend fun submit(storedSessionId: String, text: String, attachments: List<OutgoingAttachment>): SubmittedTurn {
            if (storedSessionId == target) otherTargetSubmissions.incrementAndGet()
            if (storedSessionId == watchTarget) watchSubmissions.incrementAndGet()
            val turn = port.submit(storedSessionId, text, attachments)
            return if (storedSessionId == target) held(turn) else turn
        }
        override suspend fun reattach(storedSessionId: String, acceptance: TurnAcceptance): SubmittedTurn {
            val turn = port.reattach(storedSessionId, acceptance)
            return if (storedSessionId == target) held(turn) else turn
        }
    }

    private suspend fun holdPage(session: String, page: HistoryPage): HistoryPage {
        if (session == target && !release.isCompleted &&
            page.messages.any { it.rowId > frontier && it.role == "assistant" && it.received }) {
            historyHolds.incrementAndGet()
            release.await()
        }
        return page
    }

    private val wrappedApi = object : HermesSessionsApi by originalApi {
        override suspend fun getMessages(sessionId: String, limit: Int, offset: Int) =
            holdPage(sessionId, originalApi.getMessages(sessionId, limit, offset))
        override suspend fun getReconciliationMessages(sessionId: String, limit: Int, offset: Int) =
            holdPage(sessionId, originalApi.getReconciliationMessages(sessionId, limit, offset))
    }

    fun install() {
        apiField.set(sessions, wrappedApi)
        portField.set(sessions, wrappedPort)
        check(apiField.get(sessions) === wrappedApi && portField.get(sessions) === wrappedPort) { "gate_install" }
    }

    fun restore() {
        release.complete(Unit) // Includes failure before the orchestrator has provided a signal.
        portField.set(sessions, port)
        apiField.set(sessions, originalApi)
        check(portField.get(sessions) === port && apiField.get(sessions) === originalApi) { "gate_restore" }
    }
}

@RunWith(AndroidJUnit4::class)
class PhoneP2WLabTest {
    @Test fun delayedReport() {
        val args = InstrumentationRegistry.getArguments()
        val nonce = args.getString("lab_nonce").orEmpty()
        val mode = args.getString("p2w_watch_live").orEmpty()
        check(nonce.matches(Regex("[0-9a-f]{32}")) && mode in setOf("on", "off"))
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as PhoneApp
        val dir = File(app.cacheDir, "p2w-lab/$nonce")
        check(dir.mkdirs())
        abort = File(dir, "abort")
        val report = JSONObject().put("nonce", nonce).put("watch_live", mode)
        val liveStatus = LabLiveStatusCategories()
        val initialSelection = app.selectedConversationId
        var failure: String? = null
        var activity: ActivityScenario<MainActivity>? = null
        try {
            // Observe an already-created controller without bringing forward its lazy initialization.
            app.existingLive()?.let { liveStatus.start(it.state) }
            val original = app.settings.watchSettings()
            check(settingsHash(original) == args.getString("p2w_before") &&
                original.revision == args.getString("p2w_before_revision")?.toLongOrNull()) { "watch_baseline_mismatch" }
            report.put("watch_baseline_matched", true).put("settings_revision_before", original.revision)
            check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { "microphone_permission" }
            // WATCH_RUN normally opens Phone MainActivity before the Watch request. Keep
            // foreground-service admission genuine while the Phone instrument owns its process.
            if (!app.activityVisible) activity = ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java))
            runBlocking { withContext(Dispatchers.Main.immediate) { exercise(app, dir, mode == "on", initialSelection, report, liveStatus) } }
        } catch (error: Throwable) {
            failure = report.optString("failure_code", report.optString("stage", "setup"))
        } finally {
            try {
                activity?.close()
                runBlocking { withContext(Dispatchers.Main.immediate) {
                    app.selectedConversationId = initialSelection
                    report.put("selection_restored", app.selectedConversationId == initialSelection)
                } }
            } catch (_: Exception) { if (failure == null) failure = "activity_cleanup" }
            finally { liveStatus.stop() }
            liveStatus.appendTo(report)
            report.put("failure_code", failure ?: JSONObject.NULL)
            File(dir, "phone-report.json").writeText(report.toString())
            j84Report(report)
        }
        check(failure == null) { "P2W phone failed at $failure" }
    }

    private suspend fun exercise(app: PhoneApp, dir: File, watchLive: Boolean, selection: String?,
                                 report: JSONObject, liveStatus: LabLiveStatusCategories) {
        val live = app.live
        liveStatus.start(live.state)
        val saved = app.settings.watchSettings()
        val headset = app.settings.useHeadset
        val consent = app.laterConsent.enabled
        val window = app.settings.laterReplyWindowMinutes
        val originalTransport = live.transportFactory
        val originalRoute = live.routeFactory
        val originalAdmission = live.admission
        val originalDiagnostic = live.diagnosticObserver
        val probe = LiveLabReport("p2w", IsolatedCase.WAKE_WORK)
        var gate: ResultGate? = null
        var claim: String? = null
        var target: J84LiveE2E.IsolatedTarget? = null
        var ownsCall = false
        var releasedIdentity: com.rumi.hermesvoice.phone.PhoneOutputHandoff.Identity? = null
        var releasedRow: Long? = null
        val cue = J84CueInput(byteArrayOf(), probe::cueEnded)
        fun preflightReason(reason: String): String {
            report.put("preflight_reason", reason)
            return reason
        }
        try {
            report.put("stage", "preflight")
                .put("live_active_at_preflight", live.active)
                .put("follow_armed_at_preflight", live.follow.armed())
                .put("returns_count_at_preflight", runCatching {
                    val raw = app.localStore.getString("live_returns_v1")
                    if (raw.isNullOrEmpty()) 0 else JSONObject(raw).getJSONArray("leases").length()
                }.getOrDefault(-1))
                .put("settings_before_sha256", settingsHash(saved))
                .put("selection_before_sha256", selection?.let(::hash) ?: JSONObject.NULL)
            check(settingsHash(saved) == InstrumentationRegistry.getArguments().getString("p2w_before") &&
                saved.revision == report.getLong("settings_revision_before")) { preflightReason("settings_baseline") }
            check(!live.active) { preflightReason("live_active") }
            check(!live.follow.armed()) { preflightReason("follow_armed") }
            check(!app.manualCapture.busy) { preflightReason("manual_capture_busy") }
            check(app.localStore.getString("live_returns_v1").isNullOrEmpty()) { preflightReason("returns_present") }
            // Reuse the isolated J84 preparation for two lab-only destinations. Keep the
            // existing J84 regression's original title and alias untouched.
            val sessions = app.wiring().core.sessions
            val holding = ResultGate(sessions)
            gate = holding
            // Install BEFORE the new target exists. Even a recovery read triggered by
            // creation must enter through the wrapper, not an already-running old call.
            holding.install()
            val suffix = dir.name.take(10)
            val isolated = checkNotNull(J84LiveE2E().prepareIsolation(app, probe, "J91 P2W Phone $suffix", "p2w-phone-$suffix")) {
                preflightReason("isolation_unavailable:${probe.result.getString("isolation_reason")}")
            }
            target = isolated
            val watchTarget = checkNotNull(J84LiveE2E().prepareIsolation(app, probe, "J91 P2W Watch lab", "j91-p2w-watch")) {
                preflightReason("isolation_unavailable:${probe.result.getString("isolation_reason")}")
            }
            check(isolated.id != watchTarget.id && isolated.currentIn(app) && watchTarget.currentIn(app) &&
                isolated.wiring.core.sessions === sessions) { preflightReason("isolation_identity") }
            val id = isolated.id
            val initial = try {
                withTimeout(15_000) { sessions.history(id, 50) }
            } catch (error: TimeoutCancellationException) {
                preflightReason("history_timeout")
                throw error
            }
            check(initial.messages.none { it.role == "user" || it.role == "assistant" }) { preflightReason("history_not_empty") }
            val baseline = initial.rawIds.maxOrNull() ?: 0L
            holding.select(id, baseline, watchTarget.id)
            report.put("target_sha256", hash(id)).put("watch_target_sha256", hash(watchTarget.id))
            app.settings.useHeadset = false
            check(!app.settings.watchSettings().privateAudio && app.headset.output() == null)
            app.laterConsent.enabled = true
            if (window < 30) app.settings.laterReplyWindowMinutes = 30
            flushPhoneLabSettings(app, "local_setup", report, DeviceLocalFlags.PHONE_PREFERENCES)
            app.laterConsentChanged()
            val setup = saved.copy(phoneLiveEnabled = true, watchLiveEnabled = watchLive,
                wakeLocation = WakeLocation.BOTH, wakePatterns = WakePhrasePatterns.DEFAULT_PATTERNS,
                lateReplyLiveMic = false, liveIdleSeconds = 60,
                phoneBackgroundWakeEnabled = false, watchBackgroundWakeEnabled = false,
                watchAutoNavigateToRouted = false)
            saveAndPublishSettings(app, setup, report, "setup")
            val effective = app.settings.watchSettings()
            check(report.getBoolean("settings_published_setup") && effective.copy(revision = 0) == setup.copy(revision = 0))
            report.put("settings_setup_sha256", settingsHash(effective))
                .put("watch_live_effective", effective.watchLiveEnabled)
                .put("late_reply_live_mic", effective.lateReplyLiveMic)
                .put("later_consent", app.laterConsent.enabled).put("private_audio", effective.privateAudio)
                .put("live_idle_seconds", effective.liveIdleSeconds).put("wake_location", effective.wakeLocation.name)
            live.navigationStarted()
            app.selectedConversationId = id
            live.transportFactory = { wiring -> LabTransport(app, wiring, cue, probe) }
            live.routeFactory = {
                object : LiveRoute {
                    override fun open() = true
                    override fun valid() = true
                    override fun close() = Unit
                }
            }
            live.admission = live::admitted
            live.diagnosticObserver = { line ->
                probe.diagnostic(line, if (line == "stage=DELEGATION_SUBMITTED") live.state.value.boundSessionId == id else null)
            }
            report.put("stage", "phone_acceptance")
            val wake = isolated.wiring.core.wakeAdmission
            val revision = effective.revision
            report.put("phone_wake_coordinator", System.identityHashCode(wake))
            if (wake.required()) {
                val candidate = "p-" + UUID.randomUUID()
                val verdict = wake.claim(WakeClaim(candidate, VoiceOrigin.PHONE, "", revision, 0L, wake.epoch))
                val claimElapsed = SystemClock.elapsedRealtime()
                val claimWall = System.currentTimeMillis()
                report.put("phone_wake_claim_tag", wakeDiagnosticTag(candidate))
                    .put("phone_wake_claim_verdict", verdict.name)
                    .put("phone_wake_claim_elapsed_ms", claimElapsed)
                    .put("phone_wake_claim_wall_ms", claimWall)
                check(verdict == ClaimVerdict.GRANTED)
                claim = candidate
            }
            ownsCall = watchLiveStart(claim, report) {
                live.start(VoiceOrigin.PHONE, null, recognizedText = IsolatedCase.WAKE_WORK.seed,
                    wakeTurn = true, wakeClaimId = claim, wakeSettingsRevision = revision,
                    captureEnded = probe::callEnding)
            }
            val startElapsed = SystemClock.elapsedRealtime()
            val startWall = System.currentTimeMillis()
            report.put("phone_live_start_returned", ownsCall)
                .put("phone_live_start_elapsed_ms", startElapsed)
                .put("phone_live_start_wall_ms", startWall)
            check(ownsCall)
            await(150_000) {
                live.active && live.state.value.boundSessionId == id &&
                    probe.json().optInt("submission_count") == 1 &&
                    probe.acceptanceSpoken() && debt(app, id).works == 1 && debt(app, id).notices == 0
            }
            check(app.outputHandoff.current()?.device == VoiceOrigin.PHONE)
            val beforeResult = probe.json()
            check(!beforeResult.optBoolean("delegation_reply_received") && !beforeResult.optBoolean("delegation_reply_appended"))
            report.put("phone_accepted", true).put("phone_acceptance_spoken", true).put("phone_owner_at_acceptance", "PHONE")
                .put("phone_acceptance_boundary_source", beforeResult.getString("seed_boundary_source"))
                .put("phone_acceptance_seed_wire_sends", beforeResult.getInt("seed_wire_sends"))
                .put("phone_result_before_hangup", false)
            live.end(kind = "hangup")
            await(8_000) { !live.active }
            withTimeoutOrNull(5_000) { while (!live.state.value.finalizationConfirmed) delay(100) }
            report.put("phone_finalization_confirmed", live.state.value.finalizationConfirmed)
            live.transportFactory = originalTransport
            live.routeFactory = originalRoute
            live.admission = originalAdmission
            live.diagnosticObserver = originalDiagnostic
            app.selectedConversationId = selection
            report.put("phone_ended_pending", debt(app, id).works == 1 && debt(app, id).hungUp)
            check(report.getBoolean("phone_ended_pending"))
            report.put("stage", "server_result")
            val completion = withTimeout(120_000) { holding.completion.await() }
            check(completion.status == null || completion.status == "complete")
            check(completion.text.isNotBlank())
            // Read the genuine row directly for LAB evidence only; do not pass it to the controller.
            var canonical: HistoryMessage? = null
            await(25_000) {
                val page = holding.originalApi.getMessages(id, 50)
                canonical = page.messages.singleOrNull { row ->
                    row.rowId > baseline && row.final && row.text == completion.text &&
                        (completion.finalRowId == row.rowId || (completion.messageUid.isNotBlank() && completion.messageUid == row.messageUid))
                }
                canonical != null
            }
            val row = checkNotNull(canonical)
            await(20_000) { holding.historyHolds.get() > 0 }
            val identity = checkNotNull(app.outputHandoff.identity(isolated.scope, id, row.rowId, row.messageUid))
            check(!app.outputHandoff.told(identity) && !holding.release.isCompleted && holding.completeForwards.get() == 0)
            report.put("receipt_absent_before_release", true)
            // Match each exact speakable piece at the real Watch media send, including splits.
            val projection = "Session assistant: ${row.text}"
            check(row.text.toByteArray().size <= 12000)
            val pieces = LiveWire.append("commentary", null, projection, LiveDialect.FRAMELESS).map {
                hash(JSONObject(it).getJSONArray("content").getJSONObject(0).getString("text"))
            }
            report.put("server_result_held", true).put("result_sha256", hash(row.text))
                .put("row_sha256", hash("$id|${row.rowId}")).put("uid_sha256", hash(row.messageUid))
                .put("expected_pieces", JSONArray(pieces)).put("held_ms", SystemClock.elapsedRealtime())
            report.put("stage", "watch_admission")
            // Only content-free arguments leave the Phone process.
            val readyFile = File(dir, "ready.tmp")
            readyFile.writeText(JSONObject().put("watch_target", hash(watchTarget.id))
                .put("settings_before", settingsHash(saved)).put("settings_setup", settingsHash(effective))
                .put("revision", effective.revision).put("pieces", pieces.joinToString(",")).toString())
            check(readyFile.renameTo(File(dir, "ready.json")))
            await(120_000) {
                app.outputHandoff.current()?.device == VoiceOrigin.WATCH &&
                    (!watchLive || (live.active && live.state.value.origin == VoiceOrigin.WATCH &&
                        !live.automaticCall && live.state.value.started &&
                        live.selectionAtStart().let { it.first && it.second == watchTarget.id }))
            }
            report.put("watch_admission_ms", SystemClock.elapsedRealtime()).put("watch_admitted", true)
            check(File(dir, "watch-admitted").createNewFile())
            report.put("stage", "release")
            await(150_000) { File(dir, "release").isFile }
            await(10_000) { !live.active }
            check(app.outputHandoff.current()?.device == VoiceOrigin.WATCH && !live.active && isolated.currentIn(app) &&
                app.settings.watchSettings().watchLiveEnabled == watchLive &&
                debt(app, id).works == 1 && !app.outputHandoff.told(identity) &&
                holding.completeForwards.get() == 0 && !holding.release.isCompleted)
            report.put("release_ms", SystemClock.elapsedRealtime()).put("released_after_admission", true)
            Log.i("HermesVoiceP2W", "phone release nonce=${dir.name}")
            releasedIdentity = identity
            releasedRow = row.rowId
            holding.release.complete(Unit)
            report.put("stage", "delivery")
            var bound = false
            var canonicalAlertObserved = false
            val alertIdentity = ReceivedConversations.identity(isolated.scope, id, row.rowId, row.messageUid)
            fun observeCanonicalAlert() {
                val manager = app.getSystemService(NotificationManager::class.java)
                canonicalAlertObserved = canonicalAlertObserved || manager?.activeNotifications?.any {
                    it.id == ReplyAlertNotifier.NOTIFICATION_ID &&
                        it.notification.extras.getString(ReplyAlertContent.EXTRA_IDENTITY) == alertIdentity
                } == true
            }
            await(210_000) {
                observeCanonicalAlert()
                if (live.active && live.automaticCall && live.state.value.origin == VoiceOrigin.WATCH &&
                    live.state.value.boundSessionId == id && live.state.value.listenOnly) bound = true
                app.outputHandoff.told(identity) && (!watchLive || bound) &&
                    debt(app, id).settled && holding.completeForwards.get() == 1
            }
            report.put("original_session_receipt", true).put("watch_auto_bound_original", bound)
                .put("phone_live_receipt", watchLive && app.outputHandoff.told(identity, app.outputHandoff.outputDevice(VoiceOrigin.PHONE, null)))
                .put("debt_settled", true)
            check(File(dir, "phone-delivered").createNewFile())
            // A Live receipt now requires observed provider output. Independently
            // wait for the real Watch media's complete playout evidence.
            report.put("stage", "watch_playout")
            await(130_000) {
                observeCanonicalAlert()
                File(dir, "finish").isFile
            }
            // The canonical New Replies notification policy is independent of the audible
            // follow-up. Record an observed Phone notification as a separate fact.
            report.put("phone_canonical_notification_observed", canonicalAlertObserved)
            check(app.outputHandoff.current()?.device == VoiceOrigin.WATCH && app.outputHandoff.told(identity) &&
                isolated.currentIn(app))
            report.put("single_submission", holding.submissions.get() == 1)
                .put("completion_forwards", holding.completeForwards.get())
                .put("history_holds", holding.historyHolds.get())
                .put("other_target_submissions", holding.otherTargetSubmissions.get())
                .put("watch_turn_submissions", holding.watchSubmissions.get())
                .put("watch_live_submissions", holding.watchLiveSubmissions.get())
            check(holding.submissions.get() == 1 && holding.otherTargetSubmissions.get() == 0 &&
                holding.completeForwards.get() == 1 && debt(app, id).settled)
            if (live.active) {
                check(live.automaticCall && live.state.value.origin == VoiceOrigin.WATCH && live.state.value.boundSessionId == id)
                live.end(kind = "hangup")
                await(8_000) { !live.active }
                // A direct peer's usage-close receipt may be unavailable after hang-up.
                // The result already had a speech receipt and independently observed playout.
                withTimeoutOrNull(5_000) { while (!live.state.value.finalizationConfirmed) delay(100) }
                report.put("automatic_finalization_confirmed", live.state.value.finalizationConfirmed)
            }
            report.put("stage", "settled")
        } catch (error: Throwable) {
            if (report.optString("stage") == "preflight" && !report.has("preflight_reason")) {
                preflightReason("exception:${error.javaClass.simpleName}")
            }
            throw error
        } finally {
            withContext(NonCancellable) {
                try {
                    gate?.let {
                        it.release.complete(Unit)
                        if (it.completion.isCompleted) withTimeoutOrNull(15_000) { it.forwarded.await() }
                    }
                    // Capture the actual disposition before explicit cleanup revokes the follow.
                    val row = releasedRow
                    val original = target
                    if (row != null && original != null && releasedIdentity != null) {
                        val raw = app.localStore.getString("live_returns_v1").orEmpty()
                        val leases = if (raw.isEmpty()) JSONArray() else JSONObject(raw).getJSONArray("leases")
                        val matching = (0 until leases.length()).map { leases.getJSONObject(it) }
                            .filter { it.optString("session") == original.id }
                        fun containsRow(lease: JSONObject, field: String): Boolean {
                            val rows = lease.optJSONArray(field) ?: return false
                            return (0 until rows.length()).any { rows.optLong(it) == row }
                        }
                        report.put("receipt_before_cleanup", app.outputHandoff.told(releasedIdentity))
                            .put("report_owed_before_cleanup", matching.any {
                                containsRow(it, "owed") || containsRow(it, "updates") ||
                                    (it.optLong("range_low", Long.MAX_VALUE)..it.optLong("range_high")).contains(row)
                            })
                            .put("report_text_fallback", matching.any { containsRow(it, "suppressed_rows") })
                    }
                    // Preflight proved no prior follows. End only this lab's calls/follows;
                    // ordinary accepted server work remains in the lab conversation.
                    if (ownsCall) live.end(kind = "explicit")
                    report.put("follow_cleared", !live.follow.armed() &&
                        app.localStore.getString("live_returns_v1").isNullOrEmpty())
                } finally {
                    try { gate?.restore() } finally {
                        claim?.let { target?.wiring?.core?.wakeAdmission?.release(it, VoiceOrigin.PHONE, "") }
                        cue.stop()
                        live.transportFactory = originalTransport
                        live.routeFactory = originalRoute
                        live.admission = originalAdmission
                        live.diagnosticObserver = originalDiagnostic
                        app.selectedConversationId = selection
                        app.laterConsent.enabled = consent
                        if (app.settings.laterReplyWindowMinutes != window) app.settings.laterReplyWindowMinutes = window
                        app.laterConsentChanged()
                        app.settings.useHeadset = headset
                        try {
                            flushPhoneLabSettings(app, "local_restore", report, DeviceLocalFlags.PHONE_PREFERENCES)
                        } finally {
                            saveAndPublishSettings(app, saved, report, "restore")
                        }
                        val restored = app.settings.watchSettings()
                        report.put("settings_restored", restored.copy(revision = 0) == saved.copy(revision = 0) &&
                            app.settings.useHeadset == headset && app.laterConsent.enabled == consent &&
                            app.settings.laterReplyWindowMinutes == window)
                            .put("settings_after_sha256", settingsHash(restored))
                            .put("selection_restored", app.selectedConversationId == selection)
                    }
                }
            }
        }
        check(report.optBoolean("follow_cleared") && report.optBoolean("settings_restored") &&
            report.optBoolean("settings_published_restore") && report.optBoolean("selection_restored"))
    }

    /** Sample Main independently of its dispatcher, including while it is in a native/monitor wait. */
    private fun watchLiveStart(claim: String?, report: JSONObject, block: () -> Boolean): Boolean {
        val claimTag = wakeDiagnosticTag(claim)
        val finished = CountDownLatch(1)
        var samples = 0
        var firstBlockedFrame: String? = null
        Thread({
            while (!finished.await(2, TimeUnit.SECONDS)) {
                val elapsed = SystemClock.elapsedRealtime()
                val wall = System.currentTimeMillis()
                val frames = Looper.getMainLooper().thread.stackTrace.take(40)
                val sample = synchronized(finished) {
                    if (finished.count == 0L) return@Thread
                    if (firstBlockedFrame == null) firstBlockedFrame = frames.firstOrNull()?.toString()
                    ++samples
                }
                val prefix = "wake timing start watchdog claim_tag=$claimTag sample=$sample elapsed_ms=$elapsed wall_ms=$wall"
                Log.i(PHONE_LIVE_TAG, "$prefix frames=${frames.size}")
                frames.forEachIndexed { index, frame ->
                    Log.i(PHONE_LIVE_TAG, "$prefix frame=$index $frame")
                }
            }
        }, "P2W-LiveStartWatchdog").apply {
            isDaemon = true
            start()
        }
        return try { block() } finally {
            // Keep the lock short: stack collection and logcat writes are on the watchdog thread.
            synchronized(finished) {
                finished.countDown()
                report.put("phone_live_start_watchdog_samples", samples)
                    .put("phone_live_start_first_blocked_frame", firstBlockedFrame ?: JSONObject.NULL)
            }
        }
    }

    private data class Debt(val works: Int, val notices: Int, val rows: Int, val hungUp: Boolean) {
        val settled get() = works == 0 && notices == 0 && rows == 0
    }

    private fun debt(app: PhoneApp, id: String): Debt {
        val raw = app.localStore.getString("live_returns_v1").orEmpty()
        val leases = if (raw.isEmpty()) JSONArray() else JSONObject(raw).getJSONArray("leases")
        val matching = (0 until leases.length()).map { leases.getJSONObject(it) }.filter { it.optString("session") == id }
        fun count(key: String) = matching.sumOf { it.optJSONArray(key)?.length() ?: 0 }
        return Debt(count("works"), count("notices"), count("owed") + count("updates") +
            count("work_rows") + count("routing") + count("turn_uids") +
            matching.count { it.optLong("range_high") > 0 || it.optBoolean("refused") },
            matching.any { it.optBoolean("hung_up") })
    }

    private lateinit var abort: File

    private suspend fun await(timeout: Long, ready: suspend () -> Boolean) {
        withTimeout(timeout) {
            while (!ready()) {
                check(!abort.isFile)
                delay(50)
            }
        }
    }

    private fun settingsHash(settings: WatchSettings) = hash(settings.copy(revision = 0).toJson())
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
