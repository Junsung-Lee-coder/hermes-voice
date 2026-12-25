package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.mockk.every
import io.mockk.mockk
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.R8WireFaults
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import java.util.Collections
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The media call ends; the delegated work and what is owed about it do not. Real controller, follow lease, dialogue, repository, gateway port and canonical recovery over a socket to the dashboard double.
 * Simulated: the provider peer, the routing agent's decisions, the OS admission and the Data Layer. So this shows the app's lifetime and delivery logic, never provider cognition, background OS admission or audibility.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveReturnR48RoboTest : PhoneRoboBase() {
    private class Media(private val speakReports: Boolean) : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        @Volatile var history: JSONArray = JSONArray()
        @Volatile var acks = true
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.history = history; this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (acks && type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            if (acks && speakReports) speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() { closed = true }
        fun at(input: Boolean, text: String, start: Long, end: Long) = event?.invoke(JSONObject().put("type", if (input) "session.input_transcript.delta" else "session.output_transcript.delta")
            .put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", end).toString())
        private fun next(input: Boolean, text: String) { val start = clock; clock += 100; at(input, text, start, start + 100) }
        fun user(text: String) = next(true, text)
        fun assistant(text: String) = next(false, text)
        fun delegateAt(id: String, offset: Long) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", offset)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun delegate(id: String) = delegateAt(id, clock + 1)
        fun instructions(id: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.instructions.append" && it.optString("delegation_id") == id }
        fun comments() = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }
        fun commentary(id: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" && it.optString("delegation_id") == id }
    }
    private var speakReports = true
    private val media = ArrayList<Media>()
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private var now = 1000L
    private val decisions = ArrayDeque<(String) -> String>()
    private val routed: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun route(alias: String, request: String): (String) -> String = { r -> JSONObject().put("ref", r).put("action", "route").put("destination", alias).put("request", request).toString() }
    private fun ask(question: String): (String) -> String = { r -> JSONObject().put("ref", r).put("action", "clarify").put("question", question).toString() }
    private val noWork: (String) -> String = { r -> JSONObject().put("ref", r).put("action", "no_work").toString() }
    private fun decide(vararg next: (String) -> String) = synchronized(decisions) { decisions.addAll(next) }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media(speakReports).also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media(speakReports).also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
        fake.liveRouter = { prompt ->
            routed += prompt
            (synchronized(decisions) { decisions.removeFirstOrNull() } ?: ask("어느 대화로 보낼까요?"))(ref(prompt))
        }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
    }
    @After fun tearDown() { fake.turnBehavior = { "start_first" }; app.live.end(); settle(); baseTearDown() }
    private var controls = 0
    private fun ready(origin: VoiceOrigin = phone): Media {
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-${++controls}").put("op", "start").put("probe", "p").toString().toByteArray())
        else assertTrue(app.live.toggle().let { app.live.active })
        assertTrue(await { app.live.state.value.ready })
        return media.last()
    }
    /** The user's own hang-up through the real control of that origin. */
    private fun hangUp(origin: VoiceOrigin = phone) {
        val call = app.live.callIdentity()
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "end").put("hangup", true).put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the media call ended", await { !app.live.active || app.live.callIdentity() != call }) // something still owed may reopen at once, on a new call
    }
    private fun worker(alias: String): String = conversation(alias).also { id -> fake.scripts[id] = { listOf(FakeHermesDashboard.complete("$alias-done")) } }
    private fun holding(alias: String): String { val id = worker(alias); fake.turnBehavior = { if (it == id) "hold" else "start_first" }; return id }
    private fun finish(id: String, uid: String) { assertTrue(await { fake.heldTurns.containsKey(id) }); fake.finishHeldTurn(id, uid, finalTimestamp = 1_800_000_000.0) }
    private fun raw(index: Int = 0) = fake.rawPrompts.toList()[index].second
    private fun routerHeld() = assertTrue("the routing turn is pending", await { routed.isNotEmpty() && fake.liveRouterPrompts.toList().lastOrNull()?.first?.let { fake.heldTurns.containsKey(it) } == true })
    private fun finishRouter() = fake.finishHeldTurn(fake.liveRouterPrompts.toList().last().first)
    private fun woken(count: Int = 2) = assertTrue("Live was reopened: ${media.size} connections", await { media.size == count && app.live.state.value.ready })
    private fun request(m: Media, id: String = "d1", words: String = "alpha 에 회의록 요약 부탁해") { m.user(words); m.delegate(id) }
    private fun said(m: Media, words: String, id: String? = null) = await { m.comments().any { c -> c.getString("content").contains(words) && (id == null || c.optString("delegation_id") == id) } }
    private fun recover() { val done = java.util.concurrent.atomic.AtomicBoolean(false); app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }; assertTrue(await { done.get() }) }
    private fun arrival(id: String, uid: String) { fake.injectFinalRow(id, "late-$uid", 1_800_000_100.0, uid); recover() }

    // Both events while connected, each its own and neither the other.
    private fun bothWhileConnected(origin: VoiceOrigin) {
        val alpha = holding("alpha")
        val m = ready(origin)
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue("the worker has it", await { fake.rawPrompts.size == 1 })
        assertTrue("the handoff is told on its delegation", said(m, "accepted", "d1"))
        val handoff = m.commentary("d1").single { it.getString("content").contains("accepted") }.getString("content")
        assertTrue(handoff, handoff.contains("alpha") && handoff.contains("회의록을 요약해 줘"))
        assertFalse("no routing JSON", handoff.contains("\"action\"") || handoff.contains("\"destination\""))
        assertFalse("acceptance is not the result", m.comments().any { it.getString("content").contains("alpha-done") })
        finish(alpha, "u1")
        assertTrue("the worker's own result follows separately", said(m, "alpha-done", "d1"))
        assertEquals(1, media.size); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun C1_handoffAndResultBothReachTheCallOnPhone() = bothWhileConnected(phone)
    @Test fun C1_handoffAndResultBothReachTheCallOnWatch() = bothWhileConnected(watch)
    @Test fun C2_aRefusedSubmitIsNotReportedAsAHandoff() {
        worker("alpha"); fake.turnBehavior = { "session_limit" }
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue("the truth reaches Live", await { m.commentary("d1").isNotEmpty() })
        settle()
        assertFalse("a routing proposal is not acceptance", m.commentary("d1").any { it.getString("content").contains("accepted") })
    }
    @Test fun C3_anUncertainSubmitIsNotReportedAsAcceptedAndIsNeverResent() {
        worker("alpha")
        val release = java.util.concurrent.CountDownLatch(1)
        fake.turnBehavior = { "async_hold" }
        fake.submitReplyFault = { frame -> com.rumi.hermesvoice.core.R8WireFaults.mutate(frame, "rpcGeneric"); release.await(15, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            val m = ready()
            decide(route("alpha", "보고서를 써 줘"))
            request(m)
            assertTrue(await { fake.rawPrompts.size == 1 })
            release.countDown()
            assertTrue(await { !app.live.state.value.working && m.commentary("d1").isNotEmpty() })
            assertFalse(m.commentary("d1").any { it.getString("content").contains("Hermes accepted this request") })
            settle(); assertEquals(1, fake.rawPrompts.size)
        } finally { release.countDown(); fake.submitReplyFault = null }
    }

    // Manual hang-up during the routing pass: authorised work goes on, and both events come back through a new connection.
    private fun routerAfterHangup(origin: VoiceOrigin) {
        val alpha = holding("alpha")
        val m = ready(origin); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp(origin)
        assertTrue("media released", await { m.closed })
        assertEquals("nothing was sent yet", 0, fake.rawPrompts.size)
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        assertTrue("the authorised request continues", await { fake.rawPrompts.size == 1 })
        assertEquals(alpha, fake.rawPrompts.single().first); assertEquals("🎙 회의록을 요약해 줘", raw())
        woken()
        val next = media.last()
        assertEquals("the same origin", origin, app.live.state.value.origin)
        assertTrue("the handoff reaches the new connection", said(next, "accepted"))
        assertTrue("an old provider delegation id is not valid there", next.comments().all { it.isNull("delegation_id") })
        finish(alpha, "u1")
        assertTrue("the result follows", said(next, "alpha-done"))
        settle(); assertEquals("never resent", 1, fake.rawPrompts.size); assertEquals(2, media.size)
    }
    @Test fun H1_aRouterResponseAfterHangupContinuesAndWakesLiveOnPhone() = routerAfterHangup(phone)
    @Test fun H1_aRouterResponseAfterHangupContinuesAndWakesLiveOnWatch() = routerAfterHangup(watch)
    private fun finalAfterHangup(origin: VoiceOrigin) {
        val alpha = holding("alpha")
        val m = ready(origin)
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        hangUp(origin)
        assertTrue(await { m.closed }); assertEquals(1, media.size)
        finish(alpha, "u1")
        woken()
        val next = media.last()
        assertTrue("the result reaches the new connection", said(next, "alpha-done"))
        assertTrue(next.comments().all { it.isNull("delegation_id") })
        assertFalse("the handoff the old call acknowledged is not repeated", next.comments().any { it.getString("content").contains("Hermes accepted") })
        recover(); settle()
        assertEquals("one wake for one result", 2, media.size); assertEquals("never resent", 1, fake.rawPrompts.size)
        assertEquals("no separate speech", 0, fake.speakRequests.get())
    }
    @Test fun H2_aFinalAfterHangupWakesLiveOnPhone() = finalAfterHangup(phone)
    @Test fun H2_aFinalAfterHangupWakesLiveOnWatch() = finalAfterHangup(watch)
    @Test fun H3_theNotificationStopIsAHangupToo() {
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        val stop = android.content.Intent(app, com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService::class.java).setAction("end").putExtra("generation", -1L)
        org.robolectric.Robolectric.buildService(com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService::class.java, stop).create().also { service ->
            val token = app.live.javaClass.getDeclaredField("epoch").apply { isAccessible = true }.getLong(app.live)
            service.get().onStartCommand(stop.putExtra("generation", token), 0, 1)
        }
        assertTrue(await { !app.live.active })
        finish(alpha, "u1")
        woken()
    }

    // Automatic ends.
    @Test fun I1_aRouterResponseAfterIdleContinuesAndWakesLive() {
        val alpha = holding("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        now += 10_000; app.live.checkLifetime()
        assertFalse(app.live.active); assertEquals("idle", app.live.state.value.endReason)
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        assertTrue(await { fake.rawPrompts.size == 1 })
        woken()
        assertTrue(said(media.last(), "accepted"))
        finish(alpha, "u1")
        assertTrue(said(media.last(), "alpha-done"))
    }
    @Test fun I2_aFinalAfterTheProvidersOwnCloseWakesLive() {
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        m.event?.invoke("{\"type\":\"session.closed\"}")
        assertTrue(await { !app.live.active })
        finish(alpha, "u1")
        woken()
        assertTrue(said(media.last(), "alpha-done"))
    }

    // Other router outcomes after the call ended.
    @Test fun Q1_aRoutersQuestionAfterHangupWakesLiveToAskIt() {
        worker("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(ask("어느 파일을 말씀하시나요?"))
        request(m)
        routerHeld()
        hangUp()
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        woken()
        assertTrue("through the supported commentary", said(media.last(), "어느 파일을 말씀하시나요?"))
        settle(); assertEquals(0, fake.rawPrompts.size)
    }
    @Test fun Q2_noWorkAfterHangupDoesNotReopenLive() {
        worker("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(noWork)
        request(m)
        routerHeld()
        hangUp()
        finishRouter()
        settle(); assertEquals(1, media.size); assertEquals(0, fake.rawPrompts.size); assertFalse(app.live.active)
    }
    @Test fun Q3_aFailedRoutingAfterHangupWakesLiveToSayNothingWasSent() {
        worker("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        fake.liveRouter = { prompt -> routed += prompt; "not a decision" }
        request(m)
        routerHeld()
        hangUp()
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        woken()
        assertTrue(said(media.last(), "Nothing was submitted"))
        assertEquals(0, fake.rawPrompts.size)
    }

    @Test fun refusedReopenAfterFailedRoutingPostsOnlyAGenericRequestNotice() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        worker("alpha")
        val m = ready(watch)
        fake.liveRouterBehavior = "hold"
        fake.liveRouter = { prompt -> routed += prompt; "not a decision" }
        request(m)
        routerHeld()
        hangUp(watch)
        app.live.admission = { throw IllegalStateException("synthetic OS refusal") }
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        assertTrue(await { manager.activeNotifications.any { it.id == ReplyAlertNotifier.LIVE_NOTICE_ID } })
        app.live.onForeground(); settle()
        val notice = manager.activeNotifications.single { it.id == ReplyAlertNotifier.LIVE_NOTICE_ID }
        assertTrue(notice.tag?.startsWith("request-") == true)
        assertEquals(ReplyAlertNotifier.NOT_SUBMITTED,
            notice.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        assertEquals(0, fake.rawPrompts.size)
        assertEquals(1, media.size)
    }

    @Test fun refusedClarificationDoesNotReportSubmissionFailure() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        worker("alpha")
        val m = ready()
        fake.liveRouterBehavior = "hold"
        decide(ask("Which conversation?"))
        request(m)
        routerHeld()
        hangUp()
        var attempts = 0
        app.live.admission = { attempts++; throw IllegalStateException("synthetic OS refusal") }
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        assertTrue(await { attempts == 1 && !app.live.active })
        settle()
        assertTrue(app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.none {
            it.id == ReplyAlertNotifier.LIVE_NOTICE_ID
        })
        assertEquals(0, fake.rawPrompts.size)
    }

    // Nothing owed: nothing wakes.
    @Test fun N1_finishedWorkThenHangupHearsTheSessionsNextReply() {
        val alpha = worker("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "alpha-done", "d1"))
        assertTrue(await { !app.live.state.value.working })
        hangUp()
        arrival(alpha, "unrelated")
        woken(); assertTrue(said(media.last(), "late-unrelated"))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun N2_aContextOnlyBindingThenHangupDoesNotWake() {
        val alpha = worker("alpha")
        ready()
        app.live.bindSession(alpha)
        assertTrue(await { app.live.state.value.boundSessionId == alpha })
        hangUp()
        arrival(alpha, "unrelated"); settle()
        assertEquals(1, media.size); assertFalse(app.live.active)
    }
    @Test fun N3_aPlainHangupDoesNotWake() {
        val alpha = worker("alpha")
        ready(); hangUp()
        arrival(alpha, "unrelated"); settle()
        assertEquals(1, media.size)
    }
    @Test fun N4_anUnrelatedConversationsMessageDoesNotWake() {
        val alpha = holding("alpha"); val beta = worker("beta")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        hangUp()
        arrival(beta, "unrelated"); settle()
        assertEquals(1, media.size)
        finish(alpha, "u1")
        woken()
    }

    @Test fun anImmediateCanonicalFinalWithALostReceiptReturnsOnceOnANewCall() = immediateFinal(ack = false)
    @Test fun anAcknowledgedImmediateCanonicalFinalDoesNotReopenLive() = immediateFinal(ack = true)
    @Test fun anImmediateCanonicalFinalHeardWithoutItsReceiptDoesNotReopenLive() = immediateFinal(ack = false, heard = true)

    private fun immediateFinal(ack: Boolean, heard: Boolean = false) {
        val settled = ack || heard
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        assertTrue(await { fake.heldTurns.containsKey(alpha) &&
            app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), false).isEmpty() })
        m.acks = ack
        val payload = fake.heldTurns.getValue(alpha).events.single { it.first == "message.complete" }.second!!
        val row = fake.rows.getValue(alpha).messages.size + 1L
        payload.put("message_uid", "delivered").put("persisted_turn", JSONObject()
            .put("final_assistant_row_id", row).put("complete", true))
        // Let the completion name the row before polling can project it as history.
        fake.finishHeldTurnWithoutCommit(alpha)
        assertTrue(said(m, "alpha-done", "d1"))
        if (heard) m.assistant("alpha-done. ")
        fake.injectFinalRow(alpha, "alpha-done", 1_800_000_000.0, "delivered")
        assertEquals(row, fake.rows.getValue(alpha).messages.last().getLong("id"))
        val identity = requireNotNull(app.outputHandoff.identity(app.bodyScope(), alpha, row, "delivered"))
        recover(); app.live.checkLifetime(); settle()
        fun recorded(field: String): Boolean {
            val leases = JSONObject(requireNotNull(app.localStore.getString("live_returns_v1"))).getJSONArray("leases")
            return (0 until leases.length()).any { index ->
                val lease = leases.getJSONObject(index)
                val ids = lease.getJSONArray(field)
                lease.optString("session") == alpha && (0 until ids.length()).any { ids.getLong(it) == row }
            }
        }
        assertEquals(!settled, recorded("owed"))
        assertFalse(recorded("suppressed_rows"))
        assertFalse(recorded("in_flight"))
        assertEquals("the output record waits for the receipt while the call can still get it", ack, app.outputHandoff.told(identity))
        val first = m.comments().single { it.getString("content").contains("alpha-done") }
        hangUp()
        if (settled) assertTrue("heard and never confirmed: recorded when the call ended", app.outputHandoff.told(identity))
        if (!settled) {
            woken()
            val next = media.last()
            assertTrue(said(next, "alpha-done"))
            assertTrue("the resumed report needs its own output", await { app.outputHandoff.told(identity) })
            val second = next.comments().single { it.getString("content").contains("alpha-done") }
            assertTrue(second.isNull("delegation_id"))
            assertNotEquals(first.getString("event_id"), second.getString("event_id"))
            hangUp()
        }
        recover(); app.live.onForeground(); settle()
        assertEquals(if (settled) 1 else 2, media.size)
        assertEquals(media.size, media.sumOf { call -> call.comments().count { it.getString("content").contains("alpha-done") } })
        assertEquals(1, fake.rawPrompts.size)
    }

    // Duplicates, order, independent obligations.
    @Test fun D1_handoffAndFinalArrivingTogetherAfterHangupComeInThatOrderOnce() {
        val alpha = holding("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp()
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        finish(alpha, "u1")
        woken()
        val next = media.last()
        assertTrue(said(next, "alpha-done"))
        val texts = next.comments().map { it.getString("content") }
        assertTrue("$texts", texts.indexOfFirst { it.contains("accepted") } in 0 until texts.indexOfFirst { it.contains("alpha-done") })
        assertEquals(1, texts.count { it.contains("accepted") }); assertEquals(1, texts.count { it.contains("alpha-done") })
        recover(); settle()
        assertEquals(2, media.size); assertEquals(1, fake.rawPrompts.count { it.first == alpha })
    }
    @Test fun D2_anUnacknowledgedHandoffIsOwedAgainAndAFinalsAcknowledgementDoesNotConsumeIt() {
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        m.acks = false
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        val first = m.comments().single { it.getString("content").contains("accepted") }.getString("event_id")
        hangUp()
        finish(alpha, "u1")
        woken()
        val next = media.last()
        assertTrue("still owed, so said again", said(next, "accepted"))
        assertTrue(said(next, "alpha-done"))
        assertNotEquals("a fresh event identity on the new connection", first, next.comments().first { it.getString("content").contains("accepted") }.getString("event_id"))
    }
    @Test fun D3_aLaterReplyIsToldOnAConnectionReopenedForWork() {
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        hangUp()
        finish(alpha, "u1")
        woken()
        val next = media.last()
        assertTrue(said(next, "alpha-done"))
        arrival(alpha, "two")
        assertTrue("the session's reply, on the call that is up", said(next, "late-two")); assertEquals(2, media.size)
    }
    @Test fun F1_aWokenConnectionHasNoFakeUserTurnNoGreetingAndNoRecordedCommentary() {
        speakReports = false
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        hangUp()
        finish(alpha, "u1")
        woken()
        val next = media.last()
        assertTrue(said(next, "alpha-done"))
        val history = next.history
        val roles = (0 until history.length()).map { history.getJSONObject(it) }
        assertFalse("no greeting", com.rumi.hermesvoice.phone.live.LiveStartupInput.greets(history))
        assertFalse("the result is no user turn", roles.any { it.getString("role") == "user" && it.toString().contains("alpha-done") })
        assertEquals("", app.live.state.value.input)
        settle(); assertFalse("commentary is no provider transcript", runCatching { java.io.File(app.noBackupFilesDir, "live_transcripts_v1").walkTopDown().filter { it.isFile }.any { it.readText().contains("alpha-done") } }.getOrDefault(false))
    }

    // Hard holds.
    private fun held(): String {
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        hangUp()
        return alpha
    }
    private fun noWake(alpha: String) { finish(alpha, "u1"); recover(); settle(); assertEquals(1, media.size); assertFalse(app.live.active); assertEquals(1, fake.rawPrompts.size) }
    @Test fun R8_aRefusedReopenHasNoWarningOrFailureAlert() {
        holding("alpha")
        val m = ready(); m.acks = false
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var attempts = 0
        app.live.admission = { attempts++; throw SecurityException("synthetic OS refusal") }
        hangUp()
        assertTrue(await { attempts == 1 && !app.live.active })
        assertTrue(app.live.state.value.status.isBlank()); assertFalse(app.live.state.value.endFailed)
        assertEquals(1, media.size)
        val posted = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.map { it.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString() }
        assertFalse(posted.any { it.contains("handed to alpha") })
        assertFalse(posted.toString(), posted.any { it.contains("Tell the user") })
    }
    @Test fun W1_workCancelledAfterHangupWakesNothingAndLeavesNothingBehind() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("stopped", status = "cancelled")) }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted", "d1"))
        hangUp()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.finishHeldTurn(alpha)
        settle(); recover(); settle()
        assertEquals("a cancelled turn is no result to report", 1, media.size); assertFalse(app.live.active)
        fake.injectFinalRow(alpha, "not-ours-any-more", 1_800_000_100.0, "u9")
        recover(); settle()
        assertEquals("nothing is left to reopen Live for", 1, media.size); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun H4_aNewConversationDecidedAfterHangupIsMadeOnceAndWakesLive() {
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide({ r -> JSONObject().put("ref", r).put("action", "create").put("title", "Garden plans").put("alias", "garden").put("description", "d").put("request", "토마토 심을 계획을 정리해 줘").toString() })
        request(m)
        routerHeld()
        hangUp()
        fake.liveRouterBehavior = "start_first"
        finishRouter()
        assertTrue("the authorised request continues", await { fake.rawPrompts.size == 1 })
        woken()
        assertTrue(said(media.last(), "accepted")); assertTrue(media.last().comments().all { it.isNull("delegation_id") })
        settle(); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun R9_liveOffAndOnAgainDuringThePassStillSubmitsNothing() {
        worker("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp()
        PhoneViewModel(app).setLiveMode(phone, false)
        PhoneViewModel(app).setLiveMode(phone, true)
        finishRouter(); settle()
        assertEquals("the authority does not come back with the switch", 0, fake.rawPrompts.size); assertEquals(1, media.size)
        assertTrue("truthful: ${app.live.state.value.status}", await { app.live.state.value.status.contains("not submitted") })
    }
    @Test fun O4_aRefusedNewerWakeStartDoesNotTakeBackOlderWork() {
        val alpha = held()
        app.live.admission = { token -> shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO); app.live.admitted(token) }
        assertFalse("the newer start is refused", app.live.start(phone, null, "베타에 물어봐", wakeTurn = true, wakeSettingsRevision = app.settings.watchSettings().revision))
        assertTrue(await { !app.live.active }); assertEquals(1, media.size)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO); app.live.admission = { app.live.admitted(it) }
        finish(alpha, "u1")
        woken()
        assertTrue(said(media.last(), "alpha-done"))
    }
    @Test fun R1_liveOffAfterHangupForbidsTheWake() {
        val alpha = held()
        PhoneViewModel(app).setLiveMode(phone, false)
        noWake(alpha)
    }
    @Test fun R2_aPrivacyChangeAfterHangupForbidsTheWake() {
        val alpha = held()
        app.live.headsetPolicyChanging()
        noWake(alpha)
    }
    @Test fun R3_stoppingFollowingAfterHangupLeavesDelegatedWork() {
        val alpha = held()
        app.stopLaterReplies()
        finish(alpha, "u1")
        woken()
        assertTrue(said(media.last(), "alpha-done"))
    }
    @Test fun R4_aMissingMicrophonePermissionStillPlaysTheReplyWithNoMicrophone() {
        val alpha = held()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        finish(alpha, "u1")
        woken(); assertTrue(said(media.last(), "alpha-done"))
        assertFalse(app.phoneMic.occupied); assertEquals(0, fake.speakRequests.get())
    }
    @Test fun R5_anOsRefusalKeepsTextWithNoRetryLoop() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alpha = held()
        var attempts = 0
        app.live.admission = { attempts++; throw IllegalStateException("synthetic OS background admission refusal") }
        // finishHeldTurn stamps only the history row. This is one identifiable reply,
        // unlike R54's independent ID-less completion and equal-text history row.
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.heldTurns.getValue(alpha).events.single { it.first == "message.complete" }.second!!.put("message_uid", "u1")
        finish(alpha, "u1")
        assertTrue(await { attempts == 1 && !app.live.active })
        assertTrue(app.live.state.value.status.isBlank())
        settle(); recover(); settle()
        val history = kotlinx.coroutines.runBlocking { app.wiring().core.sessions.history(alpha, 30) }
        assertEquals("alpha-done", history.messages.single { it.final && it.messageUid == "u1" }.text)
        assertTrue(app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.none {
            it.id == ReplyAlertNotifier.LIVE_NOTICE_ID
        })
        assertEquals(1, attempts)
        assertEquals(1, media.size); assertFalse(app.phoneMic.occupied); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun R6_aDeclinedHoldDuringThePassStillSubmitsNothing() {
        worker("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp()
        PhoneViewModel(app).setLiveMode(phone, false)
        finishRouter(); settle()
        assertEquals("Live off before the decision: nothing starts", 0, fake.rawPrompts.size); assertEquals(1, media.size)
        assertTrue("truthful: ${app.live.state.value.status}", await { app.live.state.value.status.contains("not submitted") })
    }
    @Test fun R7_aSignOutAfterHangupForbidsTheWake() {
        val alpha = held()
        val before = app.bodyScope()
        app.tokens.clear(); app.invalidateSessionTitles(); settle()
        assertTrue(before != app.bodyScope())
        fake.heldTurns[alpha]?.let { fake.finishHeldTurn(alpha, "u1", finalTimestamp = 1_800_000_000.0) }; settle()
        assertEquals(1, media.size); assertFalse(app.live.active)
    }

    // An older call never reaches into a newer one.
    @Test fun O1_aResultOfAnOlderCallWaitsOutANewerManualCall() {
        val alpha = held()
        val newer = ready()
        assertEquals(2, media.size)
        finish(alpha, "u1"); recover(); settle()
        assertFalse("nothing is injected into the newer call", newer.comments().any { it.getString("content").contains("alpha-done") })
        assertTrue(app.live.active && !newer.closed)
        hangUp()
        woken(3)
        assertTrue(said(media.last(), "alpha-done"))
    }
    @Test fun O2_anOlderRoutingFinishingDuringANewerCallStillSubmitsOnceWithoutTouchingIt() {
        worker("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp()
        fake.liveRouterBehavior = "start_first"
        val newer = ready()
        finishRouter()
        assertTrue(await { fake.rawPrompts.size == 1 })
        settle()
        assertTrue(app.live.active && !newer.closed); assertEquals(2, media.size)
        assertEquals(null, app.live.state.value.boundSessionId)
        assertTrue(newer.comments().none { it.getString("content").contains("회의록을 요약해 줘") })
    }
    @Test fun O3_aLateAcknowledgementFromTheOldConnectionSettlesNothingInTheNewOne() {
        val alpha = held()
        finish(alpha, "u1")
        woken()
        val next = media.last()
        assertTrue(said(next, "alpha-done"))
        media.first().event?.invoke(JSONObject().put("type", "session.commentary.appended").put("client_event_id", next.comments().first().getString("event_id")).toString())
        settle()
        assertTrue(app.live.active); assertEquals(2, media.size)
    }
}
