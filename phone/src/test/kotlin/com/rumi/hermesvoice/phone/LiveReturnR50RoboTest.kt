package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.mockk.every
import io.mockk.mockk
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveDebtKey
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import java.util.Collections
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Each result belongs to the exact work that was submitted, and to the device that delegated it. Real controller, follow, repository, gateway reader, accepted-turn reconciler, recovery and Watch control over a socket
 * to the dashboard double. Simulated: the provider peer, the routing agent, OS admission and the Data Layer. So this shows attribution and delivery logic, never provider cognition, OS background life or audibility.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveReturnR50RoboTest : PhoneRoboBase() {
    private class Media(private val silentReportWords: String?) : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            if (silentReportWords == null || !j.optString("content").contains(silentReportWords)) speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() { closed = true }
        fun user(text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun comments() = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }
        fun told(words: String) = comments().count { it.getString("content").contains(words) }
    }
    private val media = ArrayList<Media>()
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private val decisions = ArrayDeque<(String) -> String>()
    private val statuses: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
    private var now = 1000L
    private var silentReportWords: String? = null
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun route(alias: String, request: String): (String) -> String = { r -> JSONObject().put("ref", r).put("action", "route").put("destination", alias).put("request", request).toString() }
    private fun decide(vararg next: (String) -> String) = synchronized(decisions) { decisions.addAll(next) }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media(silentReportWords).also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media(silentReportWords).also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
        fake.liveRouter = { prompt -> (synchronized(decisions) { decisions.removeFirstOrNull() } ?: error("no scripted decision"))(ref(prompt)) }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers { runCatching { statuses += JSONObject(thirdArg<ByteArray>().toString(Charsets.UTF_8)) }; Tasks.forResult(1) }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() { fake.refuseGatewayUpgrades = false; fake.turnBehavior = { "start_first" }; fake.submitStatus = { "streaming" }; app.live.end(); settle(); baseTearDown() }
    private var controls = 0
    private fun ready(origin: VoiceOrigin = phone): Media {
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-${++controls}").put("op", "start").put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the call is up", await { app.live.state.value.ready })
        return media.last()
    }
    private fun hangUp(origin: VoiceOrigin = phone) {
        val call = app.live.callIdentity()
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "end").put("hangup", true).put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the media call ended", await { !app.live.active || app.live.callIdentity() != call }) // something still owed may reopen at once, on a new call
    }
    /** A conversation whose turns are held, ending as [text] by the turn's own completion. [row]: that completion names its exact final row. */
    private fun held(alias: String, text: String, status: String = "complete", row: Boolean = false, foreignFirst: Int = 0): String {
        val id = conversation(alias)
        script(id, text, status, row, foreignFirst)
        fake.turnBehavior = { if (it == id) "hold" else "start_first" }
        return id
    }
    private fun script(id: String, text: String, status: String = "complete", row: Boolean = false, foreignFirst: Int = 0) {
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete(text, status).let { (kind, payload) -> kind to (if (row) payload.put("message_uid", "own-$text").put("persisted_turn", JSONObject().put("final_assistant_row_id", fake.rows.getValue(id).messages.size + 1 + foreignFirst).put("complete", true)) else payload) }) }
    }
    private fun finish(id: String) { assertTrue("the turn is held", await { fake.heldTurns.containsKey(id) }); fake.finishHeldTurn(id) }
    /** The turn ends with a real stop-final row in history, as well as its own completion. */
    private fun finishFinal(id: String, uid: String) { assertTrue("the turn is held", await { fake.heldTurns.containsKey(id) }); fake.finishHeldTurn(id, uid, finalTimestamp = 1_800_000_000.0) }
    private fun routerHeld() = assertTrue("the routing turn is pending", await { fake.liveRouterPrompts.isNotEmpty() && fake.heldTurns.containsKey(fake.liveRouterPrompts.toList().last().first) })
    private fun finishRouter() { fake.liveRouterBehavior = "start_first"; fake.finishHeldTurn(fake.liveRouterPrompts.toList().last().first) }
    private fun woken(count: Int = 2) = assertTrue("Live was reopened: ${media.size} connections", await { media.size == count && app.live.state.value.ready })
    private fun request(m: Media, id: String = "d1", words: String = "alpha 에 회의록 요약 부탁해") { m.user(words); m.delegate(id) }
    private fun said(m: Media, words: String) = await { m.told(words) > 0 }
    private fun recover() { val done = java.util.concurrent.atomic.AtomicBoolean(false); app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }; assertTrue(await { done.get() }) }
    /** A real final row nobody here submitted: another client's reply in that conversation. */
    private fun foreign(id: String, text: String) { fake.injectFinalRow(id, text, 1_800_000_100.0, "foreign-$text"); recover() }
    /** Long enough for a connected call's history poll to have looked twice. */
    private fun polled() { await(7_000) { false } }
    private fun alerts() = shadowOf(app.getSystemService(NotificationManager::class.java)).activeNotifications.map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
    private fun delegated(alias: String, origin: VoiceOrigin = phone): Media {
        val m = ready(origin)
        decide(route(alias, "회의록을 요약해 줘"))
        request(m)
        assertTrue("the handoff was told", said(m, "Hermes accepted"))
        return m
    }

    // R5-01, migrated by the owner's session-level contract: any reply in the session is told as that session's, by its row. It still does not settle the work.
    private fun unrelatedFinal(origin: VoiceOrigin) {
        val alpha = held("alpha", "real-answer")
        delegated("alpha", origin); hangUp(origin)
        foreign(alpha, "someone-elses-reply")
        woken(); assertTrue("told as the session's reply", said(media.last(), "someone-elses-reply"))
        hangUp(origin)
        finish(alpha)
        woken(3)
        assertTrue("the work's own answer is still owed", said(media.last(), "real-answer"))
        polled()
        assertEquals("the older reply is not told again", 0, media.last().told("someone-elses-reply"))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun A1_anotherReplyInTheSessionIsToldAndSettlesNothingOnPhone() = unrelatedFinal(phone)
    @Test fun A1_anotherReplyInTheSessionIsToldAndSettlesNothingOnWatch() = unrelatedFinal(watch)
    @Test fun A2_aSteeredSubmitIsToldAsNotAttributableAndTheNextReplyIsToldAsTheSessions() {
        val alpha = conversation("alpha"); fake.submitStatus = { if (it == alpha) "steered" else "streaming" }
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue("truthful", said(m, "not yet attributable"))
        assertTrue(await { !app.live.state.value.working })
        hangUp()
        foreign(alpha, "the-next-final")
        woken(); assertTrue(said(media.last(), "the-next-final"))
        assertEquals("never resent", 1, fake.rawPrompts.size)
    }

    // R5-02: two devices, one conversation.
    @Test fun B1_watchWorkInTheSameConversationWaitsForTheManualPhoneCallToEnd() {
        val alpha = held("alpha", "watch-answer", row = true)
        delegated("alpha", watch); hangUp(watch)
        val phoneCall = ready(phone)
        app.live.bindSession(alpha)
        assertTrue(await { app.live.state.value.boundSessionId == alpha })
        finishFinal(alpha, "watch-final"); polled()
        assertEquals("not on the Phone connection: ${phoneCall.comments()}", 0, phoneCall.told("watch-answer"))
        hangUp(phone)
        woken(3)
        assertEquals(phone, app.live.state.value.origin); assertFalse(app.phoneMic.occupied)
        assertTrue(said(media.last(), "watch-answer"))
    }
    private fun twoDevices(first: VoiceOrigin, second: VoiceOrigin) {
        val alpha = held("alpha", "first-answer", row = true, foreignFirst = 1)
        val a = delegated("alpha", first); assertTrue(a.told("Hermes accepted") > 0); hangUp(first)
        script(alpha, "second-answer", row = true)
        val b = ready(second)
        decide(route("alpha", "둘째 일도 해 줘"))
        request(b, "d2", "둘째도 부탁해")
        assertTrue("the second is sent", await { fake.rawPrompts.size == 2 })
        assertTrue(said(b, "Hermes accepted")); hangUp(second)
        // Migrated by the owner's session-level contract: whichever of the send's own completion and the session's feed has a row first says where it goes, and no row waits for the other.
        finishFinal(alpha, "first-final")
        woken(3)
        assertTrue(said(media.last(), "first-answer")); assertEquals(0, media.last().told("second-answer"))
        hangUp(app.live.state.value.origin)
        finishFinal(alpha, "second-final")
        woken(4)
        assertTrue(said(media.last(), "second-answer")); assertEquals(0, media.last().told("first-answer"))
        polled()
        assertEquals("each row once, across both devices", 1, media.sumOf { it.told("first-answer") }); assertEquals(1, media.sumOf { it.told("second-answer") })
        assertEquals("never resent", 2, fake.rawPrompts.size)
    }
    @Test fun B2_twoDevicesOneConversationPhoneThenWatch() = twoDevices(phone, watch)
    @Test fun B2_twoDevicesOneConversationWatchThenPhone() = twoDevices(watch, phone)

    // R5-03: the reconciler's own findings, after the reader really dropped.
    private fun droppedReader(alias: String, text: String, status: String = "complete", row: Boolean = false, origin: VoiceOrigin = phone): String {
        val id = held(alias, text, status, row)
        delegated(alias, origin); hangUp(origin)
        assertTrue(await { fake.heldTurns.containsKey(id) })
        fake.refuseGatewayUpgrades = true
        fake.dropGateway()
        assertTrue("the reader gave up and told so", await(20_000) { media.size == 2 && app.live.state.value.ready && media.last().told("sent, but") > 0 })
        return id
    }
    /** Coming back to the foreground is what runs the reconciler; one attempt may still be failing against the refused gateway, and the next visit is the real path. */
    private fun reconcileAfter(id: String, gone: Boolean = false) {
        fake.finishHeldTurn(id)
        if (gone) fake.replayEpoch = "e2"
        fake.refuseGatewayUpgrades = false
        assertTrue("the reconciler settled the record", await(15_000) { app.onActivityStarted(); com.rumi.hermesvoice.core.net.AcceptedTurnStore(app.localStore).pending().isEmpty() })
    }
    private fun droppedRowless(origin: VoiceOrigin) {
        val id = droppedReader("alpha", "recovered-answer", origin = origin)
        reconcileAfter(id)
        assertTrue("the turn's own text reaches Live", said(media.last(), "recovered-answer"))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun C1_aRowlessFinalRecoveredByTheReconcilerReachesLiveOnPhone() = droppedRowless(phone)
    @Test fun C1_aRowlessFinalRecoveredByTheReconcilerReachesLiveOnWatch() = droppedRowless(watch)
    @Test fun C2_aRowFinalRecoveredByTheReconcilerIsToldOnce() {
        val id = droppedReader("alpha", "recovered-row-answer", row = true)
        reconcileAfter(id)
        assertTrue(said(media.last(), "recovered-row-answer"))
        polled(); assertEquals(1, media.last().told("recovered-row-answer"))
    }
    @Test fun C3_aSilentCompletionFoundByTheReconcilerSettlesWithNoPhantom() {
        val id = droppedReader("alpha", "NO_REPLY")
        reconcileAfter(id); settle()
        hangUp()
        foreign(id, "next-after-silence")
        woken(3); assertTrue(said(media.last(), "next-after-silence"))
    }
    @Test fun C4_aFailedTurnFoundByTheReconcilerIsTold() {
        val id = droppedReader("alpha", "partial", status = "error")
        reconcileAfter(id)
        assertTrue(said(media.last(), "without a complete answer"))
        settle() // Process the fake's report output before ending this call.
        hangUp()
        foreign(id, "next-after-failure")
        woken(3); assertTrue(said(media.last(), "next-after-failure")); assertEquals(1, fake.rawPrompts.size)
        assertEquals(id, app.live.state.value.boundSessionId)
        assertEquals("the failure notice is told only once", 1, media.sumOf { it.told("without a complete answer") })
    }
    @Test fun C5_aTurnTheReconcilerCannotFindIsTold() {
        val id = droppedReader("alpha", "lost")
        reconcileAfter(id, gone = true)
        assertTrue(said(media.last(), "could not be found"))
        settle()
        hangUp()
        foreign(id, "next-after-loss")
        woken(3); assertTrue(said(media.last(), "next-after-loss")); assertEquals(1, fake.rawPrompts.size)
        assertEquals(id, app.live.state.value.boundSessionId)
        assertEquals("the loss notice is told only once", 1, media.sumOf { it.told("could not be found") })
    }
    @Test fun C6_aSilentReconcilerNoticeFallsBackAndReleasesTheNextReply() {
        val readerStatus = "sent, but"
        val notice = "without a complete answer"
        val next = "next-after-silent-failure"
        fun logCount(message: String) = ShadowLog.getLogsForTag("HermesVoiceHandoff").count { it.msg == message }
        val spoken = "followup_result device=PHONE mode=live played=true reason=spoken"
        val silent = "followup_result device=PHONE mode=live played=false reason=no_output"
        val fallback = "followup_result device=PHONE mode=text played=false reason=no_output"
        silentReportWords = notice
        val id = droppedReader("alpha", "partial", status = "error")
        val scope = requireNotNull(app.bodyScope())
        val key = LiveDebtKey(scope, id, phone, null)
        fun pendingNotices() = app.live.follow.noticesFor(scope, phone, null, app.live.callIdentity(), true)

        // The reader-drop status is a distinct owed notice, spoken on call 2.
        // The original acceptance was already acknowledged on call 1.
        assertTrue("the reader-drop status settles on output", await {
            logCount(spoken) == 1 && pendingNotices().none { it.text.contains(readerStatus) }
        })
        assertEquals(1, logCount("followup_notice device=PHONE kind=status delayed=true"))
        assertEquals(1, logCount("followup_notice device=PHONE kind=acceptance delayed=false"))
        assertEquals(1, logCount("followup_result device=PHONE mode=live played=true reason=acknowledged"))
        val statusSettlements = logCount(spoken)

        reconcileAfter(id)
        assertTrue(said(media.last(), notice))
        val failureNotice = pendingNotices().single { it.text.contains(notice) }
        assertTrue(failureNotice.report)
        assertEquals(id, app.live.follow.noticeSession(failureNotice.seq))
        assertEquals("the reconciler's failure notice is silent", statusSettlements, logCount(spoken))
        foreign(id, next)
        assertTrue("the newer row is owed before the retry is admitted", await { app.live.follow.rowsOwed(key).isNotEmpty() })
        val identity = requireNotNull(app.outputHandoff.identity(scope, id, app.live.follow.rowsOwed(key).single(), "foreign-$next"))
        assertEquals(0, media.last().told(next))
        assertFalse(app.outputHandoff.told(identity))
        hangUp()
        woken(3)
        assertTrue(said(media.last(), notice))
        // The saved notice can be offered after catalogue verification and before history binds.
        val retry = media.last()
        assertTrue("the retry binds the original conversation", await {
            media.size == 3 && media.last() === retry && app.live.state.value.boundSessionId == id
        })
        settle()
        assertEquals("the same silent notice remains owed on the retry", failureNotice.seq,
            pendingNotices().single { it.text.contains(notice) }.seq)
        assertEquals(statusSettlements, logCount(spoken))
        assertEquals(1, logCount(silent))
        assertEquals(0, media.last().told(next))
        now += 5_500
        app.live.checkLifetime(); settle()
        assertEquals("the silent retry gets one speech stimulus", 1, media.last().sends.count {
            val packet = JSONObject(it)
            packet.optString("type") == "session.instructions.append" && packet.optString("content").contains(notice)
        })
        assertFalse(app.outputHandoff.told(identity))
        assertEquals("the stimulus receipt does not settle the notice", statusSettlements, logCount(spoken))
        assertEquals(failureNotice.seq, pendingNotices().single { it.text.contains(notice) }.seq)
        now += 5_000
        app.live.checkLifetime()

        // The exhausted notice's fallback must release the retry watermark
        // for the distinct row, which was never actually offered to media.
        woken(4)
        assertTrue(said(media.last(), next))
        assertEquals(id, app.live.state.value.boundSessionId)
        assertTrue(await { app.outputHandoff.told(identity) && app.live.follow.rowsOwed(key).isEmpty() })
        recover(); settle()
        assertEquals("the reader-drop status is told once", 1, media.sumOf { it.told(readerStatus) })
        assertEquals("the acknowledged acceptance is not repeated", 1, media.sumOf { it.told("Hermes accepted") })
        assertEquals("two silent append attempts, then no more", 2, media.sumOf { it.told(notice) })
        assertEquals("the next reply is told once", 1, media.sumOf { it.told(next) })
        assertEquals(2, logCount("followup_notice device=PHONE kind=result delayed=true"))
        assertEquals(2, logCount(silent))
        assertEquals(1, logCount(fallback))
        assertFalse(pendingNotices().any { it.seq == failureNotice.seq })
        assertEquals("one additional spoken settlement, for the next row", 1, logCount(spoken) - statusSettlements)
        val posted = shadowOf(app.getSystemService(NotificationManager::class.java)).activeNotifications
        assertTrue("the unspoken failure still has its own saved alert", posted.any {
            it.tag?.contains("-unplayed-") == true && it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains(notice)
        })
        assertEquals(1, fake.rawPrompts.size)
    }

    // R5-04: an unfinished turn is a fact Live is owed too.
    private fun endedUnfinished(status: String, origin: VoiceOrigin, connected: Boolean) {
        val alpha = held("alpha", "half-done", status = status)
        val m = delegated("alpha", origin)
        if (!connected) hangUp(origin)
        finish(alpha)
        if (!connected) woken()
        val hearing = if (connected) m else media.last()
        assertTrue("told as unfinished", said(hearing, "without a complete answer"))
        assertFalse("no claim of success", hearing.comments().any { it.getString("content").contains("half-done") })
        settle(); assertEquals("never resent", 1, fake.rawPrompts.size)
    }
    @Test fun D1_anErrorOnAConnectedPhoneCall() = endedUnfinished("error", phone, true)
    @Test fun D1_anErrorOnAConnectedWatchCall() = endedUnfinished("error", watch, true)
    @Test fun D2_anInterruptedTurnOnAConnectedCall() = endedUnfinished("interrupted", phone, true)
    @Test fun D3_anErrorAfterHangupOnPhone() = endedUnfinished("error", phone, false)
    @Test fun D3_anErrorAfterHangupOnWatch() = endedUnfinished("error", watch, false)
    @Test fun D4_anInterruptedTurnAfterHangup() = endedUnfinished("interrupted", phone, false)
    @Test fun D5_aCancelledTurnStaysSilentOnAConnectedCall() {
        val alpha = held("alpha", "half-done", status = "cancelled")
        val m = delegated("alpha")
        finish(alpha); polled()
        assertEquals(0, m.told("without a complete answer")); assertEquals(0, m.told("half-done"))
    }

    // R5-05: a service Stop is no task cancellation; a real revocation says so.
    private fun stopDuringRouting(stop: (PhoneViewModel) -> Unit) {
        val alpha = held("alpha", "still-done")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp()
        stop(PhoneViewModel(app))
        finishRouter()
        assertTrue("authorised work goes on", await { fake.rawPrompts.size == 1 })
        woken()
        finish(alpha)
        assertTrue(said(media.last(), "still-done"))
    }
    @Test fun E1_stoppingFollowingLaterRepliesLeavesDelegatedWork() = stopDuringRouting { app.stopLaterReplies() }
    @Test fun E2_theSpeakLaterToggleLeavesDelegatedWork() = stopDuringRouting { it.setSpeakLaterReplies(false) }
    @Test fun E3_theRelayStopLeavesDelegatedWork() = stopDuringRouting { app.stopRelay() }
    private fun revokedDuringRouting(revoke: (PhoneViewModel) -> Unit) {
        held("alpha", "never")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp()
        revoke(PhoneViewModel(app))
        assertTrue("truthful: ${app.live.state.value.status}", await { app.live.state.value.status.contains("not submitted") })
        assertTrue("alerted: ${alerts()}", await { alerts().any { it.contains("not submitted") } })
        assertFalse("no words of the request", alerts().any { it.contains("회의록") })
        finishRouter(); settle()
        assertEquals(0, fake.rawPrompts.size); assertEquals(1, media.size)
    }
    @Test fun E4_liveOffAfterHangupSaysItWasNotSubmitted() = revokedDuringRouting { it.setLiveMode(phone, false) }
    @Test fun E5_aPrivacyChangeAfterHangupSaysItWasNotSubmitted() = revokedDuringRouting { it.setUseHeadset(!app.settings.useHeadset) }

    @Test fun E6_aSignOutAfterHangupSaysSoWithoutTheAccountsWords() = revokedDuringRouting { it.signOut() }
    @Test fun E7_aWatchRevocationAfterHangupSaysItWasNotSubmitted() {
        held("alpha", "never")
        val m = ready(watch); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp(watch)
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "end").put("probe", "p").toString().toByteArray())
        assertTrue("truthful: ${app.live.state.value.status}", await { app.live.state.value.status.contains("not submitted") })
        finishRouter(); settle()
        assertEquals(0, fake.rawPrompts.size); assertEquals(1, media.size)
    }

    // R5-06: a Watch status probe after a Phone call.
    @Test fun F1_aWatchStatusAfterAPhoneCallStillSaysWorkIsOwedAndKeepsTheControl() {
        val alpha = held("alpha", "watch-answer")
        delegated("alpha", watch); hangUp(watch)
        ready(phone); hangUp(phone)
        statuses.clear()
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "status").put("probe", "resume").toString().toByteArray())
        assertTrue("the probe is answered", await { statuses.any { it.optString("probe") == "resume" } })
        assertEquals("work is owed to this control", true, statuses.last { it.optString("probe") == "resume" }.opt("owes"))
        finish(alpha)
        woken(3)
        assertEquals(phone, app.live.state.value.origin)
        assertTrue(said(media.last(), "watch-answer"))
    }

    // R5-07: equal words are not the same work.
    @Test fun G1_anOlderEqualRowDoesNotStandInForTheAnswer() {
        val alpha = conversation("alpha")
        fake.injectFinalRow(alpha, "완료했습니다.", 1_700_000_000.0, "old-equal")
        // This positive knows its own real UID; history finalUid alone is not wire identity.
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("완료했습니다.").let { (kind, payload) -> kind to payload.put("message_uid", "own-equal") }) }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        delegated("alpha"); hangUp()
        recover(); settle()
        assertEquals("the older row wakes nothing", 1, media.size)
        assertTrue(await { fake.heldTurns.containsKey(alpha) }); fake.finishHeldTurn(alpha, "own-equal", finalTimestamp = 1_800_000_000.0)
        woken()
        assertTrue(said(media.last(), "완료했습니다."))
        recover(); polled()
        assertEquals("told once", 1, media.last().told("완료했습니다."))
    }
    @Test fun G2_twoRequestsWithEqualAnswersAreEachTold() {
        val alpha = held("alpha", "완료했습니다.")
        delegated("alpha"); hangUp()
        val second = ready()
        decide(route("alpha", "둘째 일도 해 줘"))
        request(second, "d2", "둘째도 부탁해")
        assertTrue(await { fake.rawPrompts.size == 2 }); assertTrue(said(second, "Hermes accepted")); hangUp()
        finish(alpha)
        woken(3)
        assertTrue(said(media.last(), "완료했습니다."))
        finish(alpha)
        assertTrue("the second equal answer is not suppressed", await { media.sumOf { it.told("완료했습니다.") } == 2 })
    }
    @Test fun G3_aReplyWithEqualWordsConsumesNoOtherWork() {
        val alpha = held("alpha", "완료했습니다.")
        delegated("alpha"); hangUp()
        foreign(alpha, "완료했습니다.")
        woken(); assertTrue(said(media.last(), "완료했습니다."))
        hangUp()
        finish(alpha)
        woken(3)
        assertTrue("the work's own answer, another row, is told too", said(media.last(), "완료했습니다."))
    }
}
