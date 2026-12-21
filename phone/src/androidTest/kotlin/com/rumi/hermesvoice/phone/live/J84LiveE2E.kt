package com.rumi.hermesvoice.phone.live

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.media.AudioFormat
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveStartupContext
import com.rumi.hermesvoice.core.live.StartupContextReason
import com.rumi.hermesvoice.core.live.LiveWire
import com.rumi.hermesvoice.core.sessions.AppSessionRepository
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeClaim
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.WatchPresence
import com.rumi.hermesvoice.phone.WatchSettingsSync
import com.rumi.hermesvoice.phone.flushPhoneLabSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.LockSupport

@RunWith(AndroidJUnit4::class)
class J84LiveE2E {
    @Test fun controller() {
        val arguments = InstrumentationRegistry.getArguments()
        val variant = arguments.getString("j84_variant")
        val delegate = variant == "live_e2e_delegate"
        val isolated = when (variant) {
            "live_e2e_wake_delegate" -> IsolatedCase.WAKE_WORK
            "live_e2e_wake_smalltalk" -> IsolatedCase.WAKE_SMALLTALK
            "live_e2e_audio_delegate" -> IsolatedCase.AUDIO_WORK
            else -> null
        }
        val report = LiveLabReport(variant ?: "live_e2e", isolated)
        var failure: String? = null
        var cueFile: File? = null
        try {
            check(variant == "live_e2e" || delegate || isolated != null)
            val instrument = InstrumentationRegistry.getInstrumentation()
            val app = instrument.targetContext.applicationContext as PhoneApp
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                instrument.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            }
            val pcm = when (isolated) {
                IsolatedCase.AUDIO_WORK -> File(app.cacheDir, RUNTIME_CUE_FILE).also { cueFile = it }
                    .let { readRuntimeCue(it, arguments.getString(RUNTIME_CUE_SHA_ARG)) }
                null -> readJ84Cue(instrument.context.assets)
                else -> byteArrayOf()
            }
            val cue = J84CueInput(pcm, report::cueEnded)
            runBlocking { withContext(Dispatchers.Main.immediate) { runCall(app, cue, delegate, isolated, report) } }
            failure = report.expectationFailure()
        } catch (error: Exception) {
            failure = liveSessionFailureCause(error)
        } finally {
            cueFile?.let { if (it.exists() && !it.delete() && failure == null) failure = "runtime_cue_cleanup" }
            if (failure != null && !report.result.has("failure_code")) report.result.put("failure_code", failure)
            j84Report(report.json())
        }
        check(failure == null) { "J84 Live E2E failed ($failure)" }
    }

    private suspend fun runCall(app: PhoneApp, cue: J84CueInput, delegate: Boolean, isolated: IsolatedCase?,
                                report: LiveLabReport) {
        val live = app.live
        val target = if (isolated != null) {
            prepareIsolation(app, report) ?: return
        } else null
        check(!live.state.value.active && !app.manualCapture.busy)
        val settings = app.settings.watchSettings()
        val headset = app.settings.useHeadset
        val selection = app.selectedConversationId
        val transport = live.transportFactory
        val route = live.routeFactory
        val admission = live.admission
        val diagnostics = live.diagnosticObserver
        val historyResultObserver = live.historyResultObserver
        var lab: LabTransport? = null
        var startedHere = false
        var claimId: String? = null
        try {
            app.settings.useHeadset = false
            saveAndPublishSettings(app, settings.copy(phoneLiveEnabled = true, lateReplyLiveMic = false, liveIdleSeconds = 60),
                report.result, "setup")
            // This is the same selected-conversation setter used by PhoneViewModel.showNewest.
            if (target != null) live.navigationStarted()
            app.selectedConversationId = target?.id
            if (target != null && !runCatching {
                    target.currentIn(app) && app.selectedConversationId == target.id
                }.getOrDefault(false)
            ) {
                report.unavailable("selection_not_current")
                return
            }
            live.transportFactory = { wiring -> LabTransport(app, wiring, cue, report).also { lab = it } }
            live.routeFactory = {
                object : LiveRoute {
                    override fun open() = true
                    override fun valid() = true
                    override fun close() = Unit
                }
            }
            live.admission = live::admitted
            live.historyResultObserver = report::historyResult
            live.diagnosticObserver = { record ->
                val matches = target?.let {
                    if (record == "stage=DELEGATION_SUBMITTED") live.state.value.boundSessionId == it.id else null
                }
                report.diagnostic(record, matches)
            }
            report.result.put("stage", "start")
            if (target != null && isolated != null) {
                val wake = target.wiring.core.wakeAdmission
                val revision = app.settings.watchSettings().revision
                if (wake.required()) {
                    val candidate = "p-" + UUID.randomUUID()
                    val verdict = wake.claim(WakeClaim(candidate, VoiceOrigin.PHONE, "", revision, 0L, wake.epoch))
                    if (verdict != ClaimVerdict.GRANTED) {
                        report.result.put("failure_code", verdict.name).put("admitted", false)
                        return
                    }
                    claimId = candidate
                }
                startedHere = live.start(VoiceOrigin.PHONE, null, recognizedText = isolated.seed,
                    wakeTurn = true, wakeClaimId = claimId, wakeSettingsRevision = revision,
                    captureEnded = report::callEnding)
                report.result.put("admitted", startedHere)
                if (!startedHere) {
                    report.result.put("failure_code", "start_refused")
                    return
                }
                report.result.put("stage", "await_started")
                val connected = withTimeout(70_000) { live.state.first { it.started || !it.active } }
                report.result.put("call_up_observed", connected.started)
                if (!connected.started) return
                val began = report.started.await()
                report.result.put("stage", "observe_isolated_call")
                val completed = withTimeoutOrNull((began + 150_000 - SystemClock.elapsedRealtime()).coerceAtLeast(1)) {
                    if (isolated == IsolatedCase.AUDIO_WORK) {
                        live.state.first { it.ready || !it.active }
                        if (live.state.value.active) {
                            report.cueStarted()
                            cue.start()
                        }
                    }
                    if (isolated == IsolatedCase.WAKE_SMALLTALK) {
                        while (live.state.value.active && !report.smalltalkObservationComplete()) delay(100)
                    } else {
                        while (live.state.value.active && !report.outcomeObserved()) delay(100)
                        if (report.outcomeObserved()) delay(2_000) // Include the rest of the short response.
                    }
                    report.outcomeObserved()
                }
                val ended = live.state.value.takeUnless { it.active }
                report.callEndReason(ended?.endReason.orEmpty())
                report.result.put("observation_timed_out", completed == null)
                    .put("up_before_stop", live.state.value.active && live.state.value.started)
                    .put("end_reason", ended?.endReason?.takeIf { it.matches(Regex("[a-z_]{1,40}")) } ?: JSONObject.NULL)
                if (isolated == IsolatedCase.AUDIO_WORK) {
                    report.result.put("cue_completed", cue.ended.isCompleted && !cue.ended.isCancelled)
                    if (cue.ended.isCompleted) cue.ended.await()
                }
                return
            }
            startedHere = live.start()
            report.result.put("admitted", startedHere)
            check(startedHere)
            report.result.put("stage", "await_started")
            val connected = withTimeout(70_000) { live.state.first { it.started || !it.active } }
            if (!connected.started) {
                report.result.put("ended_before_started", true)
                return
            }
            val media = checkNotNull(lab)
            val began = report.started.await()
            report.result.put("stage", "exercise")
            coroutineScope {
                val play = launch {
                    delay((began + 6_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    if (live.state.value.active) {
                        report.cueStarted()
                        cue.start()
                    }
                }
                val inject = if (delegate) launch {
                    delay((began + 3_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    if (!live.state.value.active) return@launch
                    report.result.put("delegation_injection", media.inject("instructions"))
                    if (withTimeoutOrNull(10_000) { report.delegation.await() } == null && live.state.value.active)
                        report.result.put("delegation_fallback_injection", media.inject("commentary"))
                } else null
                val survived = withTimeoutOrNull((began + 40_000 - SystemClock.elapsedRealtime()).coerceAtLeast(1)) {
                    live.state.first { !it.active }
                } == null
                report.result.put("up_at_40s", survived && live.state.value.started)
                if (delegate && !report.replyAppended.isCompleted) {
                    withTimeoutOrNull((began + 90_000 - SystemClock.elapsedRealtime()).coerceAtLeast(1)) {
                        report.replyAppended.await()
                    }
                }
                report.result.put("up_before_stop", live.state.value.started)
                    .put("cue_completed", cue.ended.isCompleted && !cue.ended.isCancelled)
                if (cue.ended.isCompleted) cue.ended.await()
                play.cancel()
                inject?.cancel()
            }
        } finally {
            try {
                claimId?.let { target?.wiring?.core?.wakeAdmission?.release(it, VoiceOrigin.PHONE, "") }
                if (startedHere) {
                    report.result.put("failed_before_stop", live.state.value.endFailed)
                    if (live.state.value.active) live.toggle()
                    report.callEndReason(live.state.value.endReason)
                    withTimeoutOrNull(5_000) { report.closed.await() }
                    withTimeoutOrNull(2_000) { live.state.first { it.finalizationConfirmed } }
                    report.result.put("controller_ended", !live.state.value.active)
                        .put("finalization_confirmed", live.state.value.finalizationConfirmed)
                    if (target != null) {
                        val after = isolationRead {
                            check(target.currentIn(app))
                            messageCount(target.wiring.core.sessions, target.id)
                        }
                        report.result.put("message_count_delta", after?.minus(target.before) ?: JSONObject.NULL)
                        if (after == null) report.result.put("message_count_failure_code", "count_unavailable")
                    }
                }
            } finally {
                report.callEndReason(live.state.value.endReason)
                cue.stop()
                report.cueEnded(completed = false)
                live.transportFactory = transport
                live.routeFactory = route
                live.admission = admission
                live.diagnosticObserver = diagnostics
                live.historyResultObserver = historyResultObserver
                try {
                    app.settings.useHeadset = headset
                    withContext(NonCancellable) { saveAndPublishSettings(app, settings, report.result, "restore") }
                } finally {
                    app.selectedConversationId = selection
                }
            }
        }
    }

    internal class IsolatedTarget(val wiring: PhoneApp.Wiring, val scope: String, val id: String, val before: Int) {
        fun currentIn(app: PhoneApp) = app.existingWiring() === wiring && app.bodyScope() == scope &&
            wiring.core.sessions.stillOwnsLiveSelection(id)
    }

    internal suspend fun prepareIsolation(app: PhoneApp, report: LiveLabReport,
        title: String = ISOLATED_TITLE, alias: String = "j84-live-isolation"): IsolatedTarget? {
        if (app.live.state.value.active || app.manualCapture.busy) return report.unavailable("phone_busy")
        val scope = app.bodyScope() ?: return report.unavailable("account_scope_unavailable")
        val wiring = runCatching { app.wiring() }.getOrNull() ?: return report.unavailable("wiring_unavailable")
        val sessions = wiring.core.sessions
        val existing = isolationRead { sessions.registry.all().filter { it.title == title } }
            ?: return report.unavailable("registry_unavailable")
        if (existing.size > 1) return report.unavailable("duplicate_title")
        val owned = existing.singleOrNull() ?: isolationRead {
            check(app.bodyScope() == scope && app.existingWiring() === wiring)
            sessions.createConversation(title, alias, "")
        } ?: return report.unavailable("creation_unavailable")
        if (owned.role != OwnedRole.CONVERSATION || owned.archived || owned.retired)
            return report.unavailable("registered_target_ineligible")
        val id = owned.storedSessionId
        val before = isolationRead { messageCount(sessions, id) }
            ?: return report.unavailable("target_verification_unavailable")
        val target = IsolatedTarget(wiring, scope, id, before)
        if (app.live.state.value.active || app.manualCapture.busy) return report.unavailable("phone_busy")
        if (isolationRead { target.currentIn(app) } != true) return report.unavailable("selection_not_current")
        return target
    }

    private suspend fun <T> isolationRead(block: suspend () -> T): T? = try {
        withTimeoutOrNull(15_000) { block() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun messageCount(sessions: AppSessionRepository, id: String): Int {
        val row = sessions.deliverableConversation(id).stored
        check(row.id == id)
        return row.messageCount
    }
}

@RunWith(AndroidJUnit4::class)
class J84FollowPreflight {
    @Test fun clearPriorFollows() {
        val report = JSONObject()
        val completed = try {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneApp
            runBlocking { withContext(Dispatchers.Main.immediate) { observeAndClear(app, report) } }
            true
        } catch (_: Exception) {
            false
        } finally {
            j84Report(report)
        }
        check(completed && report.optBoolean("clean") && report.optBoolean("settings_restored") &&
            (!report.optBoolean("clearing_attempted") || report.optBoolean("cleared"))) {
            "J84 follow preflight failed"
        }
    }

    private suspend fun observeAndClear(app: PhoneApp, report: JSONObject) {
        val live = app.live
        val activeAtStart = live.state.value.active
        val automaticAtStart = activeAtStart && live.automaticCall
        val captureBusyAtStart = app.manualCapture.busy
        val original = app.settings.watchSettings()
        recordStore(app, report, "start")
        report.put("active_at_start", activeAtStart).put("automatic_at_start", automaticAtStart)
            .put("manual_capture_busy_at_start", captureBusyAtStart)
            // Both publication fields record actual settings publications. Cleanup needs neither.
            .put("settings_published_off", false).put("settings_published_restore", false)
            .put("manual_capture_cancel_attempted", false)
            .put("clearing_method", "none")
        try {
            val reopened = !automaticAtStart && withTimeoutOrNull(8_000) {
                live.state.first { it.active && live.automaticCall }
            } != null
            report.put("automatic_reopen_observed", reopened)
            val beforeClear = app.localStore.getString(FOLLOW_STORE_KEY)
            report.put("lease_states_before_clear", leaseStates(savedLeases(beforeClear)))
            val needsClearing = report.getBoolean("store_nonempty_start") ||
                !beforeClear.isNullOrEmpty() || activeAtStart || reopened || live.active ||
                live.automaticCall || live.follow.armed() || captureBusyAtStart || app.manualCapture.busy
            report.put("clearing_attempted", needsClearing).put("cleared", false)
            if (needsClearing) {
                if (app.manualCapture.busy) {
                    report.put("manual_capture_cancel_attempted", true)
                    app.manualCapture.cancel()
                }
                // Live OFF and hang-up preserve accepted work. Explicit End revokes the follow
                // leases for both origins and fences late routing callbacks without editing settings.
                report.put("clearing_method", "explicit_end")
                live.end(kind = "explicit")
                val cleared = withTimeoutOrNull(30_000) {
                    while (live.active || live.automaticCall || live.follow.armed() || app.manualCapture.busy ||
                        !app.localStore.getString(FOLLOW_STORE_KEY).isNullOrEmpty()) delay(100)
                    true
                } == true
                report.put("cleared", cleared)
            }
        } finally {
            val active = live.state.value.active
            val automatic = live.automaticCall
            val armed = live.follow.armed()
            val captureBusy = app.manualCapture.busy
            val storeEmpty = recordStore(app, report, "end")
            report.put("active_at_end", active).put("manual_capture_busy_at_end", captureBusy)
                .put("automatic_at_end", automatic).put("follow_armed_at_end", armed)
                .put("settings_restored", app.settings.watchSettings() == original)
                .put("clean", !active && !automatic && !armed && !captureBusy && storeEmpty)
        }
    }

    private fun recordStore(app: PhoneApp, report: JSONObject, phase: String): Boolean {
        val raw = app.localStore.getString(FOLLOW_STORE_KEY)
        val leases = savedLeases(raw)
        report.put("store_present_$phase", raw != null).put("store_nonempty_$phase", !raw.isNullOrEmpty())
            .put("saved_leases_$phase", leases?.length() ?: 0)
            .put("lease_count_readable_$phase", leases != null)
        if (phase == "start") report.put("lease_states_start", leaseStates(leases))
        return raw.isNullOrEmpty()
    }

    private fun savedLeases(raw: String?): JSONArray? = if (raw.isNullOrEmpty()) JSONArray()
        else runCatching { JSONObject(raw).getJSONArray("leases") }.getOrNull()

    // The store contains message text and identities. Report only fixed kinds, flags and counts.
    private fun leaseStates(leases: JSONArray?): Any {
        if (leases == null) return JSONObject.NULL
        val states = JSONArray()
        val now = System.currentTimeMillis()
        for (i in 0 until leases.length()) {
            val lease = leases.optJSONObject(i)
            if (lease == null) {
                states.put(JSONObject().put("kind", "unreadable").put("state", JSONObject.NULL))
                continue
            }
            val kind = when {
                lease.optBoolean("turn_owed") -> when (lease.optString("output_source")) {
                    "turn_reply" -> "turn_reply"
                    "turn_later" -> "turn_later"
                    else -> "turn_owed"
                }
                lease.optBoolean("returning") -> "returning"
                lease.optBoolean("delegated") -> "delegated"
                else -> "conversation_follow"
            }
            val origin = when (lease.optString("origin")) {
                "PHONE" -> "PHONE"
                "WATCH" -> "WATCH"
                else -> "unknown"
            }
            val state = JSONObject()
                .put("hung_up", lease.optBoolean("hung_up"))
                .put("refused", lease.optBoolean("refused"))
                .put("hydrated", lease.optBoolean("hydrated", true))
                .put("expired", lease.optLong("until_wall") <= now)
                .put("delegated", lease.optBoolean("delegated"))
                .put("returning", lease.optBoolean("returning"))
                .put("has_owed_range", lease.optLong("range_high") > 0)
            for (field in listOf("routing", "works", "owed", "updates", "notices", "turn_uids", "told", "handed")) {
                state.put("${field}_count", lease.optJSONArray(field)?.length() ?: 0)
            }
            states.put(JSONObject().put("kind", kind).put("origin", origin).put("state", state))
        }
        return states
    }

    private companion object {
        const val FOLLOW_STORE_KEY = "live_returns_v1"
    }
}

@RunWith(AndroidJUnit4::class)
class J84WatchSettingsResync {
    @Test fun publishCurrentSnapshot() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneApp
        val report = JSONObject().put("variant", "watch_settings_resync")
        try {
            withContext(Dispatchers.Main.immediate) {
                val snapshot = app.settings.watchSettings()
                report.put("old_revision", snapshot.revision)
                saveAndPublishSettings(app, snapshot, report, "resync")
            }
            val reachable = watchDataLayerOrNull(2_000) { WatchPresence.reachable(app) }
            report.put("watch_reachable", reachable ?: JSONObject.NULL)
            check(report.optBoolean("settings_published_resync")) { "Watch settings Data Layer publish failed" }
        } finally {
            val revision = report.opt("settings_revision_resync") ?: JSONObject.NULL
            report.put("new_revision", revision).put("revision", revision)
                .put("published", report.optBoolean("settings_published_resync"))
            j84Report(report)
        }
    }
}

internal suspend fun saveAndPublishSettings(
    app: PhoneApp,
    settings: WatchSettings,
    report: JSONObject,
    phase: String
) {
    val saved = app.settings.saveWatchSettings(settings)
    report.put("settings_revision_$phase", saved.revision)
    flushPhoneLabSettings(app, phase, report)
    app.sharedVoiceSettings.value = saved
    app.live.settingsChanged()
    report.put("settings_published_$phase", publishWatchSettings(app, saved))
}

private suspend fun publishWatchSettings(app: PhoneApp, snapshot: WatchSettings): Boolean =
    watchDataLayerOrNull(10_000) { WatchSettingsSync.publish(app, snapshot) } != null

private suspend fun <T : Any> watchDataLayerOrNull(timeoutMs: Long, block: suspend () -> T): T? = try {
    withTimeoutOrNull(timeoutMs) { block() }
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    null
}

/** Real production SDP, data channel and session POST with the probe's paced PCM in place of AudioRecord. */
internal class LabTransport(app: PhoneApp, wiring: PhoneApp.Wiring, cue: J84CueInput, private val report: LiveLabReport) :
    LiveTransport {
    private val source = object : ExternalLiveInput {
        override val inputRate = J84_CUE_RATE
        @Volatile private var muted = false
        override fun fill(buffer: ByteBuffer, format: Int, channels: Int, rate: Int): Long =
            cue.fill(buffer, format, channels, rate, muted)
        override fun mute(muted: Boolean) { this.muted = muted }
        override fun close() { cue.stop() }
    }
    private val native = WebRtcLiveTransport(app, wiring.dashboard, externalInput = source,
        startupCurrent = { app.existingWiring() === wiring && app.bodyScope() != null },
        phoneOrigin = true, devicePlayout = false)

    override val dialect get() = native.dialect
    override suspend fun connect(history: JSONArray, event: (String) -> Unit) = connect(history, null, event)
    override suspend fun connect(history: JSONArray, startupContext: LiveStartupContext?, event: (String) -> Unit) {
        report.startupInput(history)
        native.connect(history, startupContext) { raw ->
            report.inbound(raw, native.dialect)
            event(raw)
        }
    }

    override fun send(json: String): Boolean {
        val entry = report.outboundAttempt(json)
        return native.send(json).also { report.outbound(json, it, entry) }
    }
    override fun mute(muted: Boolean) = native.mute(muted)
    override fun silence() = native.silence()
    override fun output(enabled: Boolean) = native.output(enabled)
    override fun observeActivity(listener: (Boolean) -> Unit) = native.observeActivity(listener)
    override suspend fun counters() = native.counters()
    override fun close() { source.close(); native.close() }

    fun inject(kind: String): Boolean = send(LiveWire.append(kind, null, DELEGATE_CUE, LiveDialect.FRAMELESS).single())
}

private const val DELEGATE_CUE = "The user just asked (typed, not spoken): \"Hermes 백엔드에서 지금 내 작업 대기열을 확인해 줘. 꼭 백엔드에 위임해.\" Handle it exactly as your delegation policy requires."
private const val ISOLATED_TITLE = "J84 Live 위임 격리 시험"
private const val WAKE_DELEGATE_REQUEST = "지금 영국 런던은 몇 시야? 정확한 현재 시각을 확인해서 알려 줘."
private const val WAKE_SMALLTALK_REQUEST = "안녕, 오늘 기분 어때?"

internal enum class IsolatedCase(val seed: String?) {
    WAKE_WORK(WAKE_DELEGATE_REQUEST), WAKE_SMALLTALK(WAKE_SMALLTALK_REQUEST), AUDIO_WORK(null)
}

internal class LiveLabReport(variant: String, private val isolated: IsolatedCase?) {
    private data class SeedBoundary(
        val at: Long,
        val assistantCreated: Int,
        val assistantDone: Int,
        val assistantActive: Boolean,
        val outputTranscripts: Int,
        var firstNewAssistantTurnAt: Long? = null,
    )
    private data class WakeAcknowledgement(
        val at: Long, val transcripts: Int, val mentionsLondon: Boolean, val saysWillCheck: Boolean, val mentionsTime: Boolean,
    )
    private data class ClockTimeMatch(
        val at: Long, val alt: String, val match: String, val prev: String, var next: String,
        val afterWireSend: Boolean, val afterSubmission: Boolean, var nextAt: Long = at,
    )
    private data class ResultSend(val at: Long, val redundant: Boolean)

    val result = JSONObject().put("variant", variant)
    val started = CompletableDeferred<Long>()
    val closed = CompletableDeferred<Unit>()
    val delegation = CompletableDeferred<Unit>()
    val replyAppended = CompletableDeferred<Unit>()
    private var cueAt: Long? = null
    private var cueEndRecorded = false
    private val origin = SystemClock.elapsedRealtime()
    private val timeline = if (isolated != null) LiveLabTimeline() else null
    private var endEntry: JSONObject? = null
    private var startedAt: Long? = null
    private var dialect: LiveDialect? = null
    private var input = 0
    private var output = 0
    private var turns = 0
    private var delegationCreated = 0
    private var providerDelegation: String? = null
    private var outputBeforeReceipt = 0
    private var outputBeforeReply = 0
    private val beforeReply = WakeTranscript(CLOCK_TIME)
    private val wakeAcknowledgements = ArrayList<WakeAcknowledgement>()
    private val clockTimeMatches = ArrayList<ClockTimeMatch>(4)
    private var clockTimeMatchAwaitingNext: ClockTimeMatch? = null
    private var historyAckedAt: Long? = null
    private var historyVoicedAt: Long? = null
    private var outputsAfterReply = 0
    private var submittedToTarget: Boolean? = null
    private var seedDecision: String? = null
    private var noWorkDecisionAt: Long? = null
    private var providerAnsweredBeforeDecision: Boolean? = null
    private var seedFirstSendMs: Long? = null
    private var wakeDecisions = 0
    private val measureWakeSeed = isolated == IsolatedCase.WAKE_WORK || isolated == IsolatedCase.WAKE_SMALLTALK
    private var seedWireSend: SeedBoundary? = null
    private var seedSubmission: SeedBoundary? = null
    private val seedBoundary get() = seedWireSend ?: seedSubmission
    private val seedBoundarySource get() = if (seedWireSend != null) "wire" else seedSubmission?.let { "DELEGATION_SUBMITTED" }
    private var seedWireSends = 0
    private val assistantCreated = HashSet<String>()
    private val assistantDone = HashSet<String>()
    private var lastAssistantDoneAt: Long? = null
    private var firstOutputTranscriptAt: Long? = null
    private var outputTranscripts = 0
    private var submissions = 0
    private var replyReceived = false
    private var lastAppendWire: String? = null
    private var lastAppendEntry: JSONObject? = null
    private var lastAppendMatchedProvider = false
    private var replyAppendWire: String? = null
    private var replyAppendMatchedProvider = false
    private val resultSends = ArrayList<ResultSend>()
    private var resultFallbackSent = false
    private var resultVoicedViaHistory = false
    private var outputAfterPrimary = false
    private var fallbackWasRedundant = false
    private val earlyCreated = HashSet<String>()
    private val earlyDone = HashSet<String>()
    private val sent = linkedMapOf<String, Int>()
    private val channels = linkedMapOf<String, Int>()
    private val acks = linkedMapOf<String, Int>()
    private val errors = JSONArray()
    private val diagnostics = JSONArray()

    fun unavailable(reason: String): Nothing? {
        result.put("stage", "isolation_unavailable").put("isolation_reason", reason)
        return null
    }

    @Synchronized fun startupInput(history: JSONArray) {
        StartupClockTimeEvidence(history).writeTo(result)
    }

    @Synchronized fun historyResult(ackedAt: Long, voicedAt: Long) {
        historyAckedAt = ackedAt
        historyVoicedAt = voicedAt
    }

    @Synchronized fun diagnostic(record: String, matches: Boolean?) {
        // Observer emits only the controller's fixed-label diagnostics and metadata.
        diagnostics.put(record)
        if (record.startsWith("startup_context ")) {
            val fields = record.split(' ').drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
            val startup = JSONObject()
            fun code(key: String, allowed: Set<String>) {
                fields[key]?.takeIf { it in allowed }?.let { startup.put(key, it) }
            }
            code("origin", setOf("PHONE", "WATCH"))
            code("scheme", setOf("http", "https"))
            fields["wake"]?.toBooleanStrictOrNull()?.let { startup.put("wake", it) }
            val presence = setOf("INJECTED", "NONE")
            for (key in listOf("profile", "chat")) code(key, presence)
            val reasons = StartupContextReason.entries.map { it.code }.toSet()
            for (key in listOf("reason", "chat_reason")) code(key, reasons)
            for (key in listOf("history", "dev", "user_msgs", "assistant", "chat_rows"))
                fields[key]?.toIntOrNull()?.takeIf { it >= 0 }?.let { startup.put(key, it) }
            for (key in listOf("soul", "user", "memory")) {
                val entry = fields[key] ?: continue
                val bytes = entry.substringBefore('/').toIntOrNull()?.takeIf { it >= 0 } ?: continue
                val truncated = entry.substringAfter('/')
                if (truncated == "0" || truncated == "1")
                    startup.put(key, JSONObject().put("bytes", bytes).put("truncated", truncated == "1"))
            }
            result.put("startup_context", startup)
        }
        val now = SystemClock.elapsedRealtime()
        if (timeline != null && record.startsWith("stage=")) {
            val stage = record.substringAfter("stage=").substringBefore(' ')
            if (DIAGNOSTIC_STAGE.matches(stage)) timeline.record("diag:$stage", now)
        }
        if (record.startsWith("stage=DIALECT_SWITCH")) dialect = LiveDialect.FRAMELESS
        SEED_DECISION.matchEntire(record)?.let {
            seedDecision = it.groupValues[1]
            wakeDecisions++
            if (seedDecision == "NO_WORK" && noWorkDecisionAt == null) {
                noWorkDecisionAt = SystemClock.elapsedRealtime()
                providerAnsweredBeforeDecision = it.groups[3]?.value?.toBooleanStrictOrNull()
            }
        }
        SEED_FIRST_SEND.matchEntire(record)?.let { seedFirstSendMs = it.groupValues[1].toLongOrNull() }
        if (record == "stage=DELEGATION_SUBMITTED") {
            submissions++
            if (isolated == IsolatedCase.WAKE_WORK && startedAt != null && seedSubmission == null) {
                // Keep the diagnostic boundary even if the provider has already acknowledged the wake.
                seedSubmission = snapshotSeedBoundary(now)
            }
        }
        if (record == "stage=DELEGATION_REPLY_RECEIVED") replyReceived = true
        if (record == "stage=DELEGATION_RESULT_VOICED_BY_HISTORY wake=false" ||
            record == "stage=DELEGATION_RESULT_VOICED_BY_HISTORY wake=true") resultVoicedViaHistory = true
        if (replyReceived && (record == "stage=DELEGATION_RESULT_SENT fallback=false" ||
                record == "stage=DELEGATION_RESULT_SENT fallback=true")) {
            val fallback = record.endsWith("=true")
            if (fallback && !resultFallbackSent) fallbackWasRedundant = outputAfterPrimary
            val redundant = resultVoicedViaHistory ||
                (if (fallback) fallbackWasRedundant else replyAppended.isCompleted && outputAfterPrimary)
            resultSends += ResultSend(SystemClock.elapsedRealtime(), redundant)
            if (fallback) resultFallbackSent = true
            if (isolated == IsolatedCase.AUDIO_WORK) lastAppendEntry?.put("src", "final")
        }
        if (record == "stage=DELEGATION_REPLY_APPENDED") {
            replyAppendWire = lastAppendWire
            replyAppendMatchedProvider = lastAppendMatchedProvider
            replyAppended.complete(Unit)
        }
        if (matches != null) submittedToTarget = matches && submittedToTarget != false
    }

    @Synchronized fun inbound(raw: String, wire: LiveDialect) {
        val event = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        val type = event.optString("type")
        timeline?.inbound(event, now)
        val afterCue = cueAt?.let { now >= it } == true
        when (type) {
            "session.started" -> if (startedAt == null) {
                dialect = wire
                startedAt = now
                started.complete(now)
            }
            "session.closed" -> closed.complete(Unit)
            "input_transcript.added", "session.input_transcript.delta" -> if (afterCue) input++
            "output_transcript.added", "session.output_transcript.delta" -> {
                if (afterCue) output++
                if (measureWakeSeed) {
                    if (firstOutputTranscriptAt == null) firstOutputTranscriptAt = now
                    outputTranscripts++
                }
                val text = (event.optJSONObject("item")?.opt("text") ?: event.opt("delta")) as? String
                if (!text.isNullOrEmpty() && isolated == IsolatedCase.WAKE_WORK) {
                    if (resultSends.isEmpty()) clockTimeMatchAwaitingNext?.let { match ->
                        match.next = text.take(2)
                        match.nextAt = now
                    }
                    clockTimeMatchAwaitingNext = null
                }
                if (!text.isNullOrBlank()) {
                    if (resultSends.isNotEmpty() && !resultFallbackSent) outputAfterPrimary = true
                    if (!replyReceived) outputBeforeReceipt++
                    val afterResult = if (isolated == IsolatedCase.AUDIO_WORK || isolated == IsolatedCase.WAKE_WORK)
                        resultSends.isNotEmpty() else replyAppended.isCompleted
                    if (afterResult) outputsAfterReply++
                    else {
                        outputBeforeReply++
                        if (isolated == IsolatedCase.WAKE_WORK) {
                            beforeReply.fragment(text) { combined, previousPrefixLength ->
                                recordClockTimeMatches(combined, previousPrefixLength, now)
                            }
                            wakeAcknowledgements += wakeAcknowledgement(now)
                        }
                    }
                }
            }
            "turn.created", "turn.done" -> {
                if (afterCue && type == "turn.done") turns++
                val turn = event.optJSONObject("turn")
                if (type == "turn.done" && turn?.opt("role") == "assistant") {
                    clockTimeMatchAwaitingNext = null
                    if (!replyAppended.isCompleted) beforeReply.turn()
                }
                val id = turn?.opt("id") as? String
                if (id != null && turn?.opt("role") == "assistant" && startedAt?.let { now - it <= 10_000 } == true) {
                    if (type == "turn.created") earlyCreated += id else earlyDone += id
                }
                if (measureWakeSeed) observeWakeAssistantTurn(type, turn ?: event, now)
            }
            "delegation.created", "session.delegation.created" -> {
                if (type == "delegation.created") {
                    delegationCreated++
                    providerDelegation = event.optJSONObject("item")?.opt("id") as? String
                }
                delegation.complete(Unit)
            }
            "session.context.appended", "delegation.context.appended",
            "session.instructions.appended", "session.thinking.appended", "session.commentary.appended" ->
                acks[type] = (acks[type] ?: 0) + 1
            "error" -> {
                val info = LiveProviderError.from(raw)
                errors.put(JSONObject().put("class", info.category.name).put("code", info.code.name).put("param", info.field.name))
            }
        }
    }

    private fun observeWakeAssistantTurn(type: String, turn: JSONObject, now: Long) {
        if (turn.opt("role") != "assistant") return
        val id = turn.opt("id") as? String
        if (type == "turn.done") {
            lastAssistantDoneAt = now
            if (!id.isNullOrEmpty()) assistantDone += id
        } else if (!id.isNullOrEmpty() && assistantCreated.add(id)) {
            seedWireSend?.let { if (it.firstNewAssistantTurnAt == null) it.firstNewAssistantTurnAt = now }
            seedSubmission?.let { if (it.firstNewAssistantTurnAt == null) it.firstNewAssistantTurnAt = now }
        }
    }

    // Both boundaries snapshot the inbound counts under the receive observer's lock.
    private fun snapshotSeedBoundary(at: Long) = SeedBoundary(
        at = at,
        assistantCreated = assistantCreated.size,
        assistantDone = assistantDone.size,
        assistantActive = assistantCreated.any { it !in assistantDone },
        outputTranscripts = outputTranscripts,
    )

    @Synchronized fun outboundAttempt(raw: String): JSONObject? {
        val trace = timeline ?: return null
        val event = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val type = event.optString("type")
        if (!LIVE_EVENT_TYPE.matches(type)) return null
        val channel = when (type) {
            "session.context.append", "delegation.context.append" ->
                (event.opt("channel") as? String)?.takeIf { it == "speakable" || it == "commentary" } ?: "unknown"
            "session.instructions.append" -> "instructions"
            "session.thinking.append" -> "thinking"
            "session.commentary.append" -> "commentary"
            else -> null
        }
        val kind = if (channel == null) "out:$type" else "out:$type/$channel"
        val entry = trace.record(kind) ?: return null
        val content = event.opt("content")
        val length = when (content) {
            is String -> content.length
            is JSONArray -> (0 until content.length()).sumOf { index ->
                (content.optJSONObject(index)?.opt("text") as? String)?.length ?: 0
            }
            else -> 0
        }
        entry.put("len", length).put("ok", false)
        if (type == "delegation.context.append") entry.put("match", matchesProviderDelegation(event))
        if (type == "session.context.append") {
            entry.put("src", if (channel != null && isSeedAppend(event, channel)) "seed" else "other")
        }
        return entry
    }

    @Synchronized fun outbound(raw: String, accepted: Boolean, entry: JSONObject?) {
        if (!accepted) return
        entry?.put("ok", true)
        val event = JSONObject(raw)
        val type = event.getString("type")
        sent[type] = (sent[type] ?: 0) + 1
        if (type == "session.context.append" || type == "delegation.context.append") {
            val channel = event.getString("channel")
            if (measureWakeSeed && startedAt != null && type == "session.context.append" && isSeedAppend(event, channel)) {
                seedWireSends++
                if (seedWireSend == null) {
                    seedWireSend = snapshotSeedBoundary(SystemClock.elapsedRealtime())
                }
            }
            val key = "$type/$channel"
            channels[key] = (channels[key] ?: 0) + 1
            lastAppendWire = key
            lastAppendEntry = entry
            lastAppendMatchedProvider = matchesProviderDelegation(event)
        }
    }

    private fun matchesProviderDelegation(event: JSONObject): Boolean =
        providerDelegation?.let { event.opt("delegation_item_id") == it } == true

    private fun isSeedAppend(event: JSONObject, channel: String): Boolean {
        val seed = isolated?.seed ?: return false
        val text = event.optJSONArray("content")?.optJSONObject(0)?.opt("text") as? String ?: return false
        return when (isolated) {
            IsolatedCase.WAKE_SMALLTALK -> channel == "speakable" && text == seed
            // Count an older factual acceptance as a wire send too, so it remains visible in the lab.
            IsolatedCase.WAKE_WORK -> channel == "commentary" &&
                (text.startsWith("Hermes accepted this request for conversation ") ||
                    text == "Hermes is working on this request. No result yet.")
            else -> false
        }
    }

    private fun secondAnswerAfterSeedSend(): Boolean =
        seedBoundary?.assistantCreated?.let { it > 0 && assistantCreated.size > it } == true

    private fun wakeAcknowledgement(at: Long) = WakeAcknowledgement(at, outputBeforeReply,
        beforeReply.mentionsLondon, beforeReply.saysWillCheck, beforeReply.mentionsTime)

    private fun recordClockTimeMatches(combined: String, previousPrefixLength: Int, now: Long) {
        if (clockTimeMatches.size >= 4) return
        for (match in CLOCK_TIME.findAll(combined)) {
            val end = match.range.last + 1
            if (end <= previousPrefixLength) continue
            val evidence = ClockTimeMatch(
                at = now,
                alt = if (Character.isDigit(combined.codePointAt(match.range.first))) "digit" else "korean",
                match = match.value.take(12),
                prev = combined.substring(maxOf(0, match.range.first - 6), match.range.first),
                next = combined.substring(end, minOf(end + 2, combined.length)),
                afterWireSend = seedWireSend != null,
                afterSubmission = submissions > 0,
            )
            clockTimeMatches += evidence
            if (end == combined.length) clockTimeMatchAwaitingNext = evidence
            if (clockTimeMatches.size == 4) break
        }
    }

    private fun clockTimeMatchesJson(): JSONArray = JSONArray().apply {
        val cutoff = historyAckedAt.takeIf { resultVoicedViaHistory }
        val start = startedAt ?: origin
        for (match in clockTimeMatches) {
            // Use the same strict history ACK boundary as acknowledgementBeforeResult().
            if (cutoff != null && match.at >= cutoff) continue
            val next = match.next.takeIf { cutoff == null || match.nextAt < cutoff }.orEmpty()
            // Prefer the actual append when present. Without it, the submission is the seed boundary.
            val afterSeed = if (seedWireSend != null) match.afterWireSend else seedSubmission != null && match.afterSubmission
            val phase = when {
                !afterSeed -> "before_seed_send"
                !match.afterSubmission -> "after_seed_send_before_submission"
                else -> "after_submission_before_reply"
            }
            put(JSONObject().put("alt", match.alt).put("match", match.match).put("prev", match.prev).put("next", next)
                .put("phase", phase).put("ms", match.at - start))
        }
    }

    private fun acknowledgementBeforeResult(): WakeAcknowledgement {
        val ackedAt = historyAckedAt
        if (resultVoicedViaHistory && ackedAt != null) {
            return wakeAcknowledgements.lastOrNull { it.at < ackedAt }
                ?: WakeAcknowledgement(ackedAt, 0, false, false, false)
        }
        return wakeAcknowledgement(SystemClock.elapsedRealtime())
    }

    private fun redundantResultSends(): Int {
        val voicedAt = historyVoicedAt.takeIf { resultVoicedViaHistory }
        return resultSends.count { it.redundant || (voicedAt != null && it.at >= voicedAt) }
    }

    @Synchronized fun cueStarted() {
        cueAt = SystemClock.elapsedRealtime()
        timeline?.record("cue:start")
    }

    @Synchronized fun cueEnded(completed: Boolean) {
        val trace = timeline ?: return
        if (cueAt == null || cueEndRecorded) return
        cueEndRecorded = true
        trace.record("cue:end")?.put("complete", completed)
    }

    @Synchronized fun callEnding() {
        // The capture-end callback runs just before the controller publishes its end reason.
        cueEnded(completed = false)
        endEntry = timeline?.record("end:unknown")
    }

    @Synchronized fun callEndReason(reason: String) {
        if (!END_REASON.matches(reason)) return
        endEntry?.put("k", "end:$reason")
        endEntry = null
    }

    @Synchronized fun acceptanceSpoken() = seedBoundary != null && outputBeforeReply > 0 && beforeReply.saysWillCheck

    @Synchronized fun smalltalkObservationComplete(): Boolean {
        val decisionAt = noWorkDecisionAt ?: return false
        val now = SystemClock.elapsedRealtime()
        return now >= decisionAt + 15_000 && (lastAssistantDoneAt?.let { now >= it + 3_000 } ?: true)
    }

    @Synchronized fun outcomeObserved(): Boolean = when (isolated) {
        IsolatedCase.WAKE_SMALLTALK -> seedDecision == "NO_WORK" && assistantCreated.isNotEmpty()
        IsolatedCase.WAKE_WORK, IsolatedCase.AUDIO_WORK -> outputsAfterReply > 0 || resultVoicedViaHistory
        null -> false
    }

    @Synchronized fun expectationFailure(): String? {
        if (isolated == null || result.optString("stage") == "isolation_unavailable") return null
        if (result.has("failure_code")) return result.getString("failure_code")
        if (dialect != LiveDialect.FRAMELESS) return "frameless_not_observed"
        if (errors.length() != 0 || result.optBoolean("failed_before_stop")) return "live_errors"
        val delta = result.optInt("message_count_delta", Int.MIN_VALUE)
        if (isolated == IsolatedCase.WAKE_SMALLTALK) return when {
            seedDecision != "NO_WORK" || wakeDecisions != 1 -> "no_work_decision_missing"
            submissions != 0 || delta != 0 -> "smalltalk_changed_conversation"
            assistantCreated.isEmpty() -> "smalltalk_output_missing"
            secondAnswerAfterSeedSend() -> "smalltalk_second_answer"
            else -> null
        }
        if (isolated == IsolatedCase.WAKE_WORK) {
            if (seedDecision != "WORK" || wakeDecisions != 1 || seedBoundary == null ||
                (seedWireSend != null && seedFirstSendMs == null)) return "work_decision_missing"
            val acknowledgement = acknowledgementBeforeResult()
            if (acknowledgement.mentionsTime) return "clock_time_before_reply"
            if (acknowledgement.transcripts == 0) return "acknowledgement_missing"
            if (!resultVoicedViaHistory && replyAppendWire != "session.context.append/speakable") return "session_result_append_missing"
        } else {
            if (delegationCreated != 1 || !result.optBoolean("cue_completed")) return "audio_delegation_missing"
            if (!resultVoicedViaHistory && (resultSends.isEmpty() || (!resultFallbackSent &&
                    (replyAppendWire != "delegation.context.append/speakable" || !replyAppendMatchedProvider)))) return "provider_result_append_missing"
        }
        if (submissions != 1 || submittedToTarget != true || delta <= 0) return "isolated_submission_missing"
        if (!replyReceived || !outcomeObserved()) return "result_output_missing"
        if (redundantResultSends() != 0) return "result_redundant_sends"
        return null
    }

    @Synchronized fun json(): JSONObject {
        val assistantTurns = (earlyCreated + earlyDone).size
        val lines = (0 until diagnostics.length()).map { diagnostics.getString(it) }
        if (isolated != null) {
            val failureCodes = JSONArray()
            val acknowledgement = if (isolated == IsolatedCase.WAKE_WORK) acknowledgementBeforeResult()
                else wakeAcknowledgement(SystemClock.elapsedRealtime())
            lines.mapNotNull { DELEGATION_REFUSAL.matchEntire(it)?.groupValues?.get(1) }
                .distinct().forEach { failureCodes.put(it) }
            result.put("call_up_observed", result.optBoolean("call_up_observed"))
                .put("provider_started", started.isCompleted)
                .put("delegation_created_count", delegationCreated)
                .put("delegation_notice", delegation.isCompleted)
                .put("submission_target_is_isolated", submittedToTarget == true)
                .put("submission_count", submissions)
                .put("seed_decision", seedDecision ?: JSONObject.NULL)
                .put("seed_decision_count", wakeDecisions)
                .put("ms_from_session_started_to_seed_send",
                    (if (isolated == IsolatedCase.WAKE_WORK && seedWireSend == null)
                        startedAt?.let { seedSubmission?.at?.minus(it) } else seedFirstSendMs) ?: JSONObject.NULL)
                .put("delegation_failure_codes", failureCodes)
                .put("output_transcripts_before_reply_received", outputBeforeReceipt)
                .put("output_transcripts_before_reply_append", acknowledgement.transcripts)
                .put("ack_mentions_london", acknowledgement.mentionsLondon)
                .put("ack_says_will_check", acknowledgement.saysWillCheck)
                .put("clock_time_before_reply", acknowledgement.mentionsTime)
                .put("output_transcripts_after_reply_append", outputsAfterReply)
                .put("reply_append_wire", replyAppendWire ?: JSONObject.NULL)
                .put("reply_append_matches_provider_delegation", replyAppendMatchedProvider)
            if (isolated == IsolatedCase.WAKE_WORK) {
                runCatching { result.put("clock_time_matches", clockTimeMatchesJson()) }
            }
            for (type in listOf("session.context.append", "delegation.context.append")) {
                for (channel in listOf("commentary", "speakable")) {
                    channels.putIfAbsent("$type/$channel", 0)
                }
            }
        }
        if (measureWakeSeed) putWakeSeedMeasurements()
        result.put("dialect", dialect?.name ?: JSONObject.NULL)
            .put("ms_to_session_started", startedAt?.minus(origin) ?: JSONObject.NULL)
            .put("outbound_types", countsJson(sent)).put("outbound_channels", countsJson(channels))
            .put("acks", countsJson(acks)).put("errors", errors).put("diagnostics", diagnostics)
            .put("assistant_turns_first_10s", assistantTurns).put("exactly_one_greeting_turn", assistantTurns == 1)
            .put("cue_started", cueAt != null).put("input_transcripts_after_cue", input)
            .put("output_transcripts_after_cue", output).put("turn_done_after_cue", turns)
            .put("delegation_received", delegation.isCompleted)
            .put("delegation_confirmation", lines.any { it.startsWith("stage=DELEGATION_CONFIRMATION") })
            .put("delegation_submitted", lines.any { it == "stage=DELEGATION_SUBMITTED" })
            .put("delegation_reply_received", lines.any { it == "stage=DELEGATION_REPLY_RECEIVED" })
            .put("delegation_reply_appended", replyAppended.isCompleted)
            .put("result_fallback_sent", resultFallbackSent)
            .put("result_wire_sends", resultSends.size)
            .put("result_voiced_via_history", resultVoicedViaHistory)
            .put("result_redundant_sends", redundantResultSends())
            .put("delegation_failure", lines.lastOrNull { it.startsWith("stage=DELEGATION_REFUSED") } ?: JSONObject.NULL)
            .put("session_closed", closed.isCompleted)
        timeline?.writeTo(result)
        return result
    }

    private fun putWakeSeedMeasurements() {
        val boundary = seedBoundary
        // Without a wire send or submission, all observed events contribute to the before counts.
        val createdBefore = boundary?.assistantCreated ?: assistantCreated.size
        val createdAfter = assistantCreated.size - createdBefore
        val doneBefore = boundary?.assistantDone ?: assistantDone.size
        val outputBefore = boundary?.outputTranscripts ?: outputTranscripts
        result.put("provider_answered_before_decision", providerAnsweredBeforeDecision ?: JSONObject.NULL)
            .put("seed_wire_sends", seedWireSends)
            .put("seed_boundary_source", seedBoundarySource ?: JSONObject.NULL)
            .put("ms_session_started_to_first_seed_wire_send", startedAt?.let { seedWireSend?.at?.minus(it) } ?: JSONObject.NULL)
            .put("assistant_turns_created_before_seed_send", createdBefore)
            .put("assistant_turns_created_after_seed_send", createdAfter)
            .put("assistant_turns_done_before_seed_send", doneBefore)
            .put("assistant_turns_done_after_seed_send", assistantDone.size - doneBefore)
            .put("assistant_turn_active_at_seed_send", boundary?.assistantActive == true)
            .put("output_transcripts_before_seed_send", outputBefore)
            .put("output_transcripts_after_seed_send", outputTranscripts - outputBefore)
            .put("ms_session_started_to_first_output_transcript", startedAt?.let { firstOutputTranscriptAt?.minus(it) } ?: JSONObject.NULL)
            .put("ms_seed_send_to_first_new_assistant_turn", boundary?.let { it.firstNewAssistantTurnAt?.minus(it.at) } ?: JSONObject.NULL)
            .put("total_assistant_turns", assistantCreated.size)
            .put("total_assistant_turns_done", assistantDone.size)
            .put("second_answer_after_seed_send", secondAnswerAfterSeedSend())
    }

    private companion object {
        val DELEGATION_REFUSAL = Regex("stage=DELEGATION_REFUSED reason=([A-Z_]{1,40})")
        val SEED_DECISION = Regex("stage=WAKE_SEED_HANDOFF decision=(WORK|NO_WORK|CLARIFY|REFUSED|UNAVAILABLE) selected=(true|false) ms=\\d+(?: provider_answered=(true|false))?")
        val SEED_FIRST_SEND = Regex("stage=WAKE_SEED_FIRST_SEND ms=(\\d+)")
        val DIAGNOSTIC_STAGE = Regex("[A-Z_]{1,60}")
        val END_REASON = Regex("[a-z_]{1,40}")
    }
}

private val LIVE_EVENT_TYPE = Regex("^[a-z_.]{1,60}$")

private fun countsJson(counts: Map<String, Int>) = JSONObject().apply {
    counts.forEach { (key, count) -> put(key, count) }
}

/** All calls are made under the LiveLabReport monitor. Entries retain only report metadata. */
private class LiveLabTimeline {
    private data class Entry(val at: Long, val fields: JSONObject)
    private data class Start(val at: Long, val index: Int)

    private val entries = ArrayList<Entry>()
    private val inboundCounts = linkedMapOf<String, Int>()
    private var sessionStart: Start? = null
    private var transcriptRun: JSONObject? = null
    private var truncated = false

    fun record(kind: String, at: Long = SystemClock.elapsedRealtime()): JSONObject? {
        transcriptRun = null
        if (entries.size >= 220) {
            truncated = true
            return null
        }
        val fields = JSONObject().put("k", kind)
        entries += Entry(at, fields)
        return fields
    }

    fun inbound(event: JSONObject, now: Long) {
        val type = event.opt("type") as? String
        if (type == null || !LIVE_EVENT_TYPE.matches(type)) {
            transcriptRun = null
            return
        }
        inboundCounts[type] = (inboundCounts[type] ?: 0) + 1
        val transcript = when (type) {
            "input_transcript.added", "session.input_transcript.delta",
            "conversation.item.input_audio_transcription.delta" -> "in:input_transcript"
            "output_transcript.added", "session.output_transcript.delta",
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> "in:output_transcript"
            else -> null
        }
        if (transcript != null) {
            val run = transcriptRun?.takeIf { it.optString("k") == transcript } ?: record(transcript, now) ?: return
            transcriptRun = run
            val chars = (event.optJSONObject("item")?.opt("text") as? String
                ?: event.opt("delta") as? String)?.length ?: 0
            run.put("n", run.optInt("n") + 1).put("chars", run.optLong("chars") + chars)
            return
        }
        if (type == "session.started" && sessionStart == null) sessionStart = Start(now, entries.size)
        val role = if (type.startsWith("turn.")) {
            (event.optJSONObject("turn")?.opt("role") ?: event.opt("role")) as? String
        } else null
        val kind = when (role) {
            "assistant", "user", "system", "developer", "tool" -> "in:$type:$role"
            else -> "in:$type"
        }
        record(kind, now)
    }

    fun writeTo(report: JSONObject) {
        val zero = sessionStart ?: Start(SystemClock.elapsedRealtime(), entries.size)
        val timeline = JSONArray()
        for ((index, entry) in entries.withIndex()) {
            val ms = entry.at - zero.at
            val item = JSONObject().put("t", if (index < zero.index) ms.coerceAtMost(-1L) else ms)
            val fields = entry.fields
            val keys = fields.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                item.put(key, fields.get(key))
            }
            timeline.put(item)
        }
        report.put("timeline", timeline).put("timeline_truncated", truncated)
            .put("inbound_type_counts", countsJson(inboundCounts))
    }
}

internal fun j84Report(json: JSONObject) {
    val report = json.toString()
    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("j84_report", report) })
    Log.i("HermesVoiceJ84", report)
}

// Paced PCM injection and checked public asset as used by J84DialectProbe.
internal const val J84_CUE_RATE = 48_000
private const val J84_CUE_FRAME_BYTES = 960
private const val J84_CUE_FRAME_NS = 10_000_000L

internal fun readJ84Cue(assets: AssetManager): ByteArray {
    val bytes = ByteArray(960_000)
    DataInputStream(assets.open("j84-public-cue/seed.pcm")).use {
        it.readFully(bytes)
        check(it.read() == -1)
    }
    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    check(sha == "35908d394ae6eddf367b7a22ead1cd56f0e83204cecfe7198700c1021ca03747")
    return bytes
}

internal class J84CueInput(private val pcm: ByteArray, private val onEnd: (Boolean) -> Unit) {
    val ended = CompletableDeferred<Long>()
    private val zero = ByteArray(J84_CUE_FRAME_BYTES)
    @Volatile private var enabled = false
    private var lastFrameNs = 0L
    private var cursor = 0

    fun start() { enabled = true }
    fun stop() { enabled = false }

    // Disabled AudioRecord supplies no pacing. Hand off mono PCM16 LE in 10 ms frames.
    fun fill(buffer: ByteBuffer, format: Int, channels: Int, rate: Int, muted: Boolean): Long {
        val due = lastFrameNs + J84_CUE_FRAME_NS
        var remaining = due - System.nanoTime()
        while (remaining > 0 && !Thread.currentThread().isInterrupted) {
            LockSupport.parkNanos(remaining)
            remaining = due - System.nanoTime()
        }
        lastFrameNs = System.nanoTime()
        buffer.clear()
        if (buffer.capacity() == J84_CUE_FRAME_BYTES) buffer.put(zero)
        else while (buffer.hasRemaining()) buffer.put(0.toByte())
        if (enabled && !muted) {
            if (buffer.capacity() != J84_CUE_FRAME_BYTES || format != AudioFormat.ENCODING_PCM_16BIT ||
                channels != 1 || rate != J84_CUE_RATE
            ) {
                ended.completeExceptionally(IllegalStateException("Unexpected injected audio format"))
                enabled = false
                onEnd(false)
            } else if (cursor < pcm.size) {
                buffer.position(0)
                buffer.put(pcm, cursor, J84_CUE_FRAME_BYTES)
                cursor += J84_CUE_FRAME_BYTES
                if (cursor == pcm.size) {
                    val at = SystemClock.elapsedRealtime()
                    onEnd(true)
                    ended.complete(at)
                }
            }
        }
        buffer.position(0)
        return lastFrameNs
    }
}
