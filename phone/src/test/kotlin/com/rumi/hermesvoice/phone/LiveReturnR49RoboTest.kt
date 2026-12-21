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
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import java.util.Collections
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * The orders the first return batch missed: a bound call's second request, navigation, every way a reopen can fail, several calls' debts side by side and a final with no row.
 * Real controller, follow, dialogue, repository, gateway port, recovery and Watch control over a socket to the dashboard double. Simulated: the provider peer, the routing agent, OS admission and the Data Layer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveReturnR49RoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        @Volatile var acks = true
        var silentReport: String? = null
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (acks && type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            if (acks && silentReport?.let { j.optString("content").contains(it) } != true) speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() { closed = true }
        fun user(text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun model(text: String) {
            event?.invoke(JSONObject().put("type", "session.output_transcript.delta").put("event_id", "output-${ids++}")
                .put("delta", text).put("start_ms", 0).put("end_ms", 1).toString())
        }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun comments() = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }
    }
    private val media = ArrayList<Media>()
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private var now = 1000L
    private val decisions = ArrayDeque<(String) -> String>()
    private val routed: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val statuses: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun route(alias: String, request: String): (String) -> String = { r -> JSONObject().put("ref", r).put("action", "route").put("destination", alias).put("request", request).toString() }
    private fun decide(vararg next: (String) -> String) = synchronized(decisions) { decisions.addAll(next) }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
        fake.liveRouter = { prompt ->
            routed += prompt
            (synchronized(decisions) { decisions.removeFirstOrNull() } ?: error("no scripted decision"))(ref(prompt))
        }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers { runCatching { statuses += JSONObject(thirdArg<ByteArray>().toString(Charsets.UTF_8)) }; Tasks.forResult(1) }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() { fake.turnBehavior = { "start_first" }; app.live.end(); settle(); baseTearDown() }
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
    private fun worker(alias: String): String = conversation(alias).also { id -> fake.scripts[id] = { listOf(FakeHermesDashboard.complete("$alias-done")) } }
    private fun holding(alias: String): String { val id = worker(alias); fake.turnBehavior = { if (it == id) "hold" else "start_first" }; return id }
    private fun finish(id: String, uid: String) { assertTrue("the turn is held", await { fake.heldTurns.containsKey(id) }); fake.finishHeldTurn(id, uid, finalTimestamp = 1_800_000_000.0) }
    private fun routerHeld(count: Int = 1) = assertTrue("the routing turn is pending", await { routed.size >= count - 1 && fake.liveRouterPrompts.size == count && fake.heldTurns.containsKey(fake.liveRouterPrompts.toList().last().first) })
    private fun finishRouter() { fake.liveRouterBehavior = "start_first"; fake.finishHeldTurn(fake.liveRouterPrompts.toList().last().first) }
    private fun woken(count: Int = 2) = assertTrue("Live was reopened: ${media.size} connections", await { media.size == count && app.live.state.value.ready })
    private fun request(m: Media, id: String = "d1", words: String = "alpha 에 회의록 요약 부탁해") { m.user(words); m.delegate(id) }
    private fun said(m: Media, words: String) = await { m.comments().any { c -> c.getString("content").contains(words) } }
    private fun recover() { val done = java.util.concurrent.atomic.AtomicBoolean(false); app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }; assertTrue(await { done.get() }) }
    private fun arrival(id: String, uid: String) { fake.injectFinalRow(id, "late-$uid", 1_800_000_100.0, uid); recover() }
    private fun alerts() = shadowOf(app.getSystemService(NotificationManager::class.java)).activeNotifications.filter { it.notification.channelId.isNotEmpty() }.map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
    private fun alerted(words: String) = await { alerts().any { it.contains(words) } }
    /** A reopen Android refuses. A missing microphone permission alone no longer refuses one: the reply plays with no microphone. */
    private fun denyMic() { app.live.admission = { throw SecurityException("synthetic OS refusal") } }
    private fun grantMic() { app.live.admission = { app.live.admitted(it) } }
    /** Accepted and told, or told without acknowledgement, and the call hung up. */
    private fun delegated(origin: VoiceOrigin = phone, acked: Boolean = true): String {
        val alpha = holding("alpha")
        val m = ready(origin); m.acks = acked
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue("the handoff was told", said(m, "accepted"))
        return alpha
    }

    // R4-01: the debt never passes through zero between routing and work.
    private fun secondRequestOfABoundCall(origin: VoiceOrigin) {
        // The first turn ends with its exact row, acknowledged, so the bound debt really owes nothing when the second request begins.
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("first-done").let { (kind, payload) -> kind to payload.put("message_uid", "first").put("persisted_turn", JSONObject().put("final_assistant_row_id", fake.rows.getValue(alpha).messages.size + 1).put("complete", true)) }) }
        val m = ready(origin)
        decide(route("alpha", "첫 요청을 처리해 줘"))
        request(m)
        assertTrue(said(m, "first-done")); assertTrue(await { !app.live.state.value.working })
        settle()
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("alpha-done")) }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.liveRouterBehavior = "hold"
        decide(route("alpha", "두 번째 요청을 처리해 줘"))
        request(m, "d2", "두 번째도 부탁해")
        routerHeld(2)
        hangUp(origin)
        finishRouter()
        assertTrue("the second request is sent once", await { fake.rawPrompts.size == 2 })
        woken()
        val next = media.last()
        assertEquals(origin, app.live.state.value.origin)
        assertTrue("the handoff comes back", said(next, "두 번째 요청을 처리해 줘"))
        finish(alpha, "u2")
        assertTrue("the result comes back", said(next, "alpha-done"))
        settle(); assertEquals(2, fake.rawPrompts.size); assertEquals(2, media.size)
    }
    @Test fun B1_aBoundCallsSecondRequestHungUpDuringRoutingReturnsBothOnPhone() = secondRequestOfABoundCall(phone)
    @Test fun B1_aBoundCallsSecondRequestHungUpDuringRoutingReturnsBothOnWatch() = secondRequestOfABoundCall(watch)
    private fun failedHistoryReadAfterHangup(origin: VoiceOrigin) {
        val alpha = worker("alpha")
        val m = ready(origin); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp(origin)
        val failedReads = java.util.concurrent.atomic.AtomicInteger()
        fake.messagesHook = { _, _, limit -> if (limit == 30) { failedReads.incrementAndGet(); 500 } else 0 }
        val before = ShadowLog.getLogsForTag("HermesVoiceHandoff").size
        try {
            finishRouter()
            woken()
            assertTrue("the failure reaches the new connection", said(media.last(), "could not be established"))
            assertTrue("the saved failure is spoken even before the conversation can bind", await {
                ShadowLog.getLogsForTag("HermesVoiceHandoff").drop(before).any {
                    it.msg == "followup_result device=$origin mode=live played=true reason=spoken"
                } && app.live.follow.noticesFor(app.bodyScope(), origin, "watch-node".takeIf { origin == watch }, app.live.callIdentity(), true)
                    .none { it.text.contains("could not be established") }
            })
            assertTrue("the history fault really occurred", await { failedReads.get() > 0 })
            assertEquals(origin, app.live.state.value.origin)
            assertEquals(null, app.live.state.value.boundSessionId)
            assertEquals(1, media.last().comments().count { it.getString("content").contains("could not be established") })
            assertEquals(0, fake.rawPrompts.size)
        } finally { fake.messagesHook = null }
        val resumed = media.last()
        assertTrue("the same continuation can bind when history recovers", await(12_000) { app.live.state.value.boundSessionId == alpha })
        // A visible nonfinal update exercises the downstream reader without
        // inventing a new accepted request on this listen-only failure return.
        fake.injectFinalRow(alpha, "r49-recovery-barrier", 1_800_000_000.0, "r49-recovery-barrier", reason = "length")
        app.live.onSessionMessages(app.bodyScope()!!, runBlocking { app.wiring().core.sessions.reconciliationHistory(alpha, 30) })
        assertTrue("canonical follow progresses on the recovered connection", await(12_000) {
            synchronized(resumed.sends) { resumed.sends.map { JSONObject(it) }.any {
                it.optString("type") == "session.thinking.append" && it.optString("content").contains("r49-recovery-barrier")
            } }
        })
        assertSame(resumed, media.last())
        assertEquals(0, fake.rawPrompts.size)
        assertEquals(1, media.sumOf { it.comments().count { packet -> packet.optString("content").contains("could not be established") } })
    }

    @Test fun B2_aFailedHistoryReadAfterHangupIsToldAndNothingIsSent() = failedHistoryReadAfterHangup(phone)
    @Test fun B2_aWatchFailedHistoryReadAfterHangupIsToldAndNothingIsSent() = failedHistoryReadAfterHangup(watch)

    // R4-02: ordinary navigation is no revocation.
    private fun navigatedAfterHangup(navigate: (PhoneViewModel) -> Unit) {
        val alpha = delegated(); hangUp()
        navigate(PhoneViewModel(app))
        finish(alpha, "u1")
        woken()
        assertTrue("the result still comes back", said(media.last(), "alpha-done"))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun N1_BackOrSettingsAfterHangupKeepsTheWork() = navigatedAfterHangup { it.onUserNavigated() }
    @Test fun N2_openingAnotherConversationAfterHangupKeepsTheWork() { val beta = worker("beta"); navigatedAfterHangup { model -> model.open(app.wiring().core.sessions.registry.all().single { it.storedSessionId == beta }) } }
    @Test fun N3_aSavedHandoffAndItsAlertSurviveBack() {
        val alpha = delegated(acked = false)
        denyMic(); hangUp()
        assertTrue(alerted("handed to alpha"))
        PhoneViewModel(app).onUserNavigated(); settle()
        assertTrue("the alert stays", alerts().any { it.contains("handed to alpha") })
        grantMic(); finish(alpha, "u1")
        woken()
        assertTrue("the saved handoff is told", said(media.last(), "Hermes accepted"))
    }
    @Test fun N4_aConnectedCallStillHearsTheHandoffAfterNavigatingDuringRouting() {
        val alpha = holding("alpha")
        val m = ready()
        decide(route("alpha", "첫 요청을 처리해 줘"))
        request(m)
        assertTrue(said(m, "accepted")); finish(alpha, "u1"); assertTrue(said(m, "alpha-done")); assertTrue(await { !app.live.state.value.working })
        fake.liveRouterBehavior = "hold"
        decide(route("alpha", "두 번째 요청을 처리해 줘"))
        request(m, "d2", "두 번째도 부탁해")
        routerHeld(2)
        PhoneViewModel(app).onUserNavigated()
        finishRouter()
        assertTrue("the connected call is told", said(m, "두 번째 요청을 처리해 줘"))
        assertTrue(app.live.active)
    }

    // R4-04: every way a reopen fails ends in the same truthful place, and none of them stops later progress.
    private fun failedReopen(fail: () -> Unit) {
        val alpha = delegated(acked = false)
        fail()
        hangUp()
        assertTrue("alerted in plain words: ${alerts()}", alerted("handed to alpha"))
        assertTrue("truthful: ${app.live.state.value.status}", await { app.live.state.value.status.contains("saved") })
        assertFalse(alerts().any { it.contains("Tell the user") })
        assertEquals(1, fake.rawPrompts.size)
        app.live.admission = { app.live.admitted(it) }
        finish(alpha, "u1")
        woken()
        assertTrue("the later final makes progress and the saved handoff goes with it", said(media.last(), "alpha-done"))
        assertTrue(said(media.last(), "Hermes accepted"))
    }
    @Test fun W1_anAsynchronousServiceRefusalIsAlertedAndDoesNotBlockLaterProgress() = failedReopen { app.live.admission = { app.mainScope.launch { app.live.end("Android refused the Live foreground microphone", kind = "failure") } } }
    @Test fun W2_aSynchronousOsRefusalIsAlertedAndDoesNotBlockLaterProgress() = failedReopen { app.live.admission = { throw IllegalStateException("synthetic OS background admission refusal") } }
    @Test fun W3_theSetupDeadlineIsAlerted() {
        delegated(acked = false)
        app.live.admission = { }
        hangUp()
        assertTrue("the reopen is admitted and waits", await { app.live.active })
        idle(29_000)
        assertTrue("still awaiting Android admission", app.live.active)
        idle(1_000)
        assertFalse("the admission bound ends it", app.live.active)
        assertTrue("alerted: ${alerts()}", alerted("handed to alpha"))
    }
    @Test fun W4_aWatchThatLostItsControlTellsThePhoneAndTheFallbackComesAtOnce() {
        val alpha = delegated(watch, acked = false)
        hangUp(watch)
        assertTrue("the reopen starts", await { media.size >= 1 && app.live.active })
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "lost").put("probe", "p").toString().toByteArray())
        assertTrue(await { !app.live.active })
        assertTrue("alerted: ${alerts()}", alerted("handed to alpha"))
        val attempts = media.size
        finish(alpha, "u1"); recover(); settle()
        assertEquals("no futile reopen of a control the Watch no longer has", attempts, media.size)
        assertFalse(app.phoneMic.occupied)
    }
    @Test fun W5_comingToTheForegroundRetriesOncePerDebtWithoutALoop() {
        val alpha = delegated(acked = false)
        var admissions = 0
        app.live.admission = { admissions++; throw IllegalStateException("synthetic OS refusal") }
        hangUp()
        assertTrue(await { admissions == 1 })
        assertTrue(alerted("handed to alpha"))
        app.onActivityStarted(); settle()
        assertEquals("one more attempt for this debt", 2, admissions)
        app.onActivityStarted(); settle()
        assertEquals("and no more", 2, admissions)
        app.live.admission = { app.live.admitted(it) }
        finish(alpha, "u1")
        woken()
        assertTrue("new debt is new progress", said(media.last(), "Hermes accepted")); assertTrue(said(media.last(), "alpha-done"))
    }
    @Test fun W6_theForegroundReopensAfterThePermissionIsGranted() {
        delegated(acked = false)
        denyMic(); hangUp()
        assertTrue(alerted("handed to alpha"))
        grantMic(); app.onActivityStarted()
        woken()
        assertTrue(said(media.last(), "Hermes accepted"))
    }
    @Test fun W7_theUsersTalkHearsWhatARefusedReopenSaved() {
        val alpha = delegated(acked = false)
        denyMic(); hangUp()
        assertTrue(alerted("handed to alpha"))
        finish(alpha, "u1")
        assertTrue(await { app.live.state.value.status.contains("saved") })
        grantMic()
        val talk = ready()
        assertTrue("the saved handoff", said(talk, "Hermes accepted"))
        assertTrue("and the saved result", said(talk, "alpha-done"))
        assertTrue(talk.comments().all { it.isNull("delegation_id") })
        settle(); assertEquals(1, fake.rawPrompts.size)
        assertEquals("a manual call, no other connection", 1, media.count { it === talk })
    }
    @Test fun W8_aHandoffAfterAFailedReopenIsNeverOnlySaved() {
        val alpha = holding("alpha")
        val m = ready(); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        denyMic(); hangUp()
        finishRouter()
        assertTrue("sent once", await { fake.rawPrompts.size == 1 })
        assertTrue("alerted: ${alerts()}", alerted("handed to alpha"))
        assertTrue(fake.heldTurns.containsKey(alpha)); assertEquals(1, media.size)
    }
    @Test fun W9_anUncertainFailureAfterHangupIsToldAndNeverResent() {
        worker("alpha")
        val release = java.util.concurrent.CountDownLatch(1)
        fake.turnBehavior = { "async_hold" }
        fake.submitReplyFault = { frame -> com.rumi.hermesvoice.core.R8WireFaults.mutate(frame, "rpcGeneric"); release.await(15, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            val m = ready()
            decide(route("alpha", "보고서를 써 줘"))
            request(m)
            assertTrue(await { fake.rawPrompts.size == 1 })
            denyMic(); hangUp()
            release.countDown()
            assertTrue("alerted: ${alerts()}", await { alerts().isNotEmpty() })
            assertFalse(alerts().any { it.contains("Hermes accepted") })
            settle(); assertEquals(1, fake.rawPrompts.size)
        } finally { release.countDown(); fake.submitReplyFault = null }
    }

    // R4-07 and R4-08: bounded, never silent.
    @Test fun L1_the33rdNoticeIsCountedAndTold() {
        // Exactly 33 acceptance notices: a completed silent turn owes no result notice.
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("NO_REPLY")) }
        val m = ready(); m.acks = false
        for (i in 1..33) {
            decide(route("alpha", "요청 $i"))
            request(m, "d$i", "요청 $i 부탁해")
            assertTrue("request $i was sent", await { fake.rawPrompts.size == i && !app.live.state.value.working && said(m, "\"요청 $i\"") })
        }
        denyMic(); hangUp()
        assertTrue("counted: ${alerts()}", alerted("not kept"))
        fun contextAcks() = ShadowLog.getLogsForTag("HermesVoiceHandoff").count {
            it.msg == "followup_context device=PHONE mode=live acked=true"
        }
        val before = contextAcks()
        app.live.transportFactory = { Media().also { it.silentReport = "1 earlier Live update"; media += it } }
        grantMic(); app.onActivityStarted()
        woken()
        val next = media.last()
        val reopenedCall = app.live.callIdentity()
        // 32 retained notices each get a 400 ms quiet boundary, independently
        // of the 500 ms lifetime poll. Advance their full delivery budget.
        idle(400L * 33)
        assertTrue("the count is told", next.comments().any { it.optString("content").contains("1 earlier") })
        assertTrue("the newest is told", said(next, "\"요청 33\""))
        assertTrue("every kept one is told", said(next, "\"요청 2\""))
        assertFalse("the dropped one is not claimed", next.comments().any { it.getString("content").contains("\"요청 1\"") })
        assertTrue("all 33 context ACKs arrived", await { contextAcks() == before + 33 })
        val remaining = app.live.follow.noticesFor(app.bodyScope(), phone, null, reopenedCall, true)
        assertTrue("only the silent count remains owed", remaining.size == 1 && remaining.single().aggregate)
        val countPacket = next.comments().single { it.getString("content").startsWith("1 earlier Live update") }
        speakTestReport(countPacket, next.event)
        assertTrue("the aggregate notice settles on its own output", await {
            app.live.follow.noticesFor(app.bodyScope(), phone, null, reopenedCall, true).isEmpty()
        })
        assertEquals("the aggregate is offered once", 1, next.comments().count { it.getString("content").startsWith("1 earlier Live update") })
        for (i in 2..33) assertEquals(1, next.comments().count { it.getString("content").contains("\"요청 $i\"") })
        assertTrue("all retained notices precede the count", next.comments().last().optString("content").startsWith("1 earlier Live update"))
        assertEquals(reopenedCall, app.live.callIdentity())
        assertEquals(2, media.size)
    }

    @Test fun L1_unacknowledgedRowlessResultsAlsoCountAndReturnWithTheirConversation() {
        val alpha = conversation("alpha")
        val m = ready(); m.acks = false
        for (i in 1..17) {
            val result = "rowless-answer-$i-end"
            fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete(result)) }
            decide(route("alpha", "요청 $i"))
            request(m, "d$i", "요청 $i 부탁해")
            assertTrue("the original delegation gets its raw answer", await {
                !app.live.state.value.working && m.comments().any {
                    it.optString("delegation_id") == "d$i" && it.optString("content") == result
                }
            })
        }
        // 17 acceptances and 17 unacknowledged results overflow the same 32-notice bound.
        val firstRetainedResult = app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), false)
            .single { it.report && it.text.contains("rowless-answer-2-end") }
        denyMic(); hangUp()
        assertTrue("both evicted notices are counted", alerted("2 earlier Live updates"))
        fun contextAcks() = ShadowLog.getLogsForTag("HermesVoiceHandoff").count {
            it.msg == "followup_context device=PHONE mode=live acked=true"
        }
        val before = contextAcks()
        app.live.transportFactory = { Media().also { it.silentReport = "rowless-answer-2-end"; media += it } }
        grantMic(); app.onActivityStarted(); woken()
        val next = media.last()
        val reopenedCall = app.live.callIdentity()
        assertTrue(said(next, "rowless-answer-2-end"))
        assertTrue("both the first acceptance and result received their context ACK", await { contextAcks() == before + 2 })
        assertTrue("the acknowledged silent result still owes its original notice", app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), true)
            .any { it.seq == firstRetainedResult.seq })
        assertEquals(alpha, app.live.follow.noticeSession(firstRetainedResult.seq))
        assertFalse("the next acceptance waits for this result's output", next.comments().any { it.optString("content").contains("\"요청 3\"") })
        val resultPacket = next.comments().single { it.optString("content").contains("rowless-answer-2-end") }
        speakTestReport(resultPacket, next.event)
        // The first result's output starts the event-driven quiet drain.
        // At most 32 quiet boundaries remain, below 32 lifetime poll periods.
        idle(400L * 33)
        assertTrue("the overflow count is spoken", next.comments().any { it.optString("content").contains("2 earlier Live updates") })
        assertTrue("all retained notices settle on their own output", await {
            app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), true).isEmpty()
        })
        val comments = next.comments()
        for (i in 2..17) {
            assertEquals(1, comments.count { it.optString("content").contains("\"요청 $i\"") })
            assertEquals(1, comments.count { it.optString("content") == "A reply from conversation \"alpha\": rowless-answer-$i-end" && it.isNull("delegation_id") })
        }
        assertFalse(comments.any { it.optString("content").contains("\"요청 1\"") || it.optString("content").contains("rowless-answer-1-end") })
        assertEquals(1, comments.count { it.optString("content").startsWith("2 earlier Live updates") })
        assertTrue("all retained notices precede the count", comments.last().optString("content").startsWith("2 earlier Live updates"))
        assertEquals(17, fake.rawPrompts.size)
        assertEquals(reopenedCall, app.live.callIdentity())
        assertEquals(2, media.size)
    }

    @Test fun delayedRowlessAnswerRetriesWithItsConversationAndNeedsItsBody() {
        val alpha = conversation("alpha")
        val body = "The build passed every verification step"
        val labelled = "A reply from conversation \"alpha\": $body"
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete(body)) }
        val m = ready(); m.acks = false
        decide(route("alpha", "Verify the build"))
        request(m)
        assertTrue(await {
            !app.live.state.value.working && m.comments().any {
                it.optString("delegation_id") == "d1" && it.optString("content") == body
            }
        })
        val owed = app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), false)
        val seq = owed.single { it.text == labelled }.seq
        assertEquals(2, owed.size)
        denyMic(); hangUp()
        assertTrue(alerted("2 Live updates saved here, not spoken. Latest: A reply from alpha is saved in that conversation"))
        assertEquals(owed.map { it.seq }, app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), false).map { it.seq })
        assertEquals(alpha, app.live.follow.noticeSession(seq))
        fun contextAcks() = ShadowLog.getLogsForTag("HermesVoiceHandoff").count {
            it.msg == "followup_context device=PHONE mode=live acked=true"
        }
        val before = contextAcks()
        app.live.transportFactory = { Media().also { it.silentReport = body; media += it } }
        grantMic(); app.onActivityStarted(); woken()
        val next = media.last()
        assertTrue(await {
            app.live.state.value.boundSessionId == alpha && contextAcks() == before + 2 &&
                next.comments().any { it.optString("content") == labelled && it.isNull("delegation_id") }
        })
        assertEquals(alpha, app.live.follow.noticeSession(seq))
        fun pending() = app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), true).any { it.seq == seq }
        fun stimuli() = next.sends.map { JSONObject(it) }.filter {
            it.optString("type") == "session.instructions.append" && it.optString("content").contains("Read the following exactly")
        }
        assertTrue(pending())
        next.model("A reply from conversation alpha")
        settle()
        assertTrue("the label alone cannot settle the report", pending())
        now += 5_500
        app.live.checkLifetime()
        assertTrue(await { stimuli().size == 1 })
        assertTrue(stimuli().single().getString("content").contains("<say>$labelled</say>"))
        assertTrue(pending())
        next.model(body)
        assertTrue(await { !pending() })
        now += 500
        app.live.checkLifetime(); settle()
        assertEquals(1, stimuli().size)
        assertEquals(1, next.comments().count { it.optString("content") == labelled && it.isNull("delegation_id") })
        assertEquals(1, fake.rawPrompts.size)
        assertEquals(2, media.size)
    }

    @Test fun L2_expiryAlertsEveryOwedNoticeAndNeverReopens() {
        val alpha = holding("alpha")
        val m = ready(); m.acks = false
        decide(route("alpha", "첫 요청"))
        request(m)
        assertTrue(said(m, "accepted")); finish(alpha, "u1"); assertTrue(said(m, "alpha-done")); assertTrue(await { !app.live.state.value.working })
        decide(route("alpha", "둘째 요청"))
        request(m, "d2", "둘째도 부탁해")
        assertTrue(said(m, "\"둘째 요청\""))
        val pending = app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), false)
        assertEquals(2, pending.count { it.text.startsWith("Hermes accepted this request") })
        assertEquals(1, pending.count { it.report && it.text.contains("alpha-done") })
        assertEquals(3, pending.size)
        denyMic(); hangUp()
        assertTrue(alerted("handed to alpha"))
        assertTrue(alerted("3 Live updates"))
        val savedBeforeExpiry = alerts().count { it.contains("3 Live updates") }
        now += app.settings.laterReplyWindowMillis + 1
        grantMic(); app.onActivityStarted(); settle()
        assertEquals("the finite window has ended", 1, media.size)
        assertTrue("all of them are accounted for at expiry: ${alerts()}", await {
            alerts().count { it.contains("3 Live updates") } > savedBeforeExpiry &&
                app.live.follow.noticesFor(app.bodyScope(), phone, null, app.live.callIdentity(), true).isEmpty()
        })
        assertTrue(app.live.state.value.status, app.live.state.value.status.contains("saved"))
    }

    // R4-05: each call's debt is its own.
    @Test fun X1_aNewPhoneCallKeepsWatchWorkAndHearsTheHandoffAfterItEnds() {
        holding("alpha")
        val m = ready(watch); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp(watch)
        val phoneCall = ready(phone)
        finishRouter()
        assertTrue(await { fake.rawPrompts.size == 1 })
        settle()
        assertFalse("nothing crosses into the Phone call", phoneCall.comments().any { it.getString("content").contains("Hermes accepted") })
        hangUp(phone)
        woken(3)
        assertEquals("the last admitted device", phone, app.live.state.value.origin)
        assertFalse("no Phone built-in microphone", app.phoneMic.occupied)
        assertTrue(said(media.last(), "Hermes accepted"))
    }
    @Test fun X2_aWatchsResultAfterAPhoneCallUsesPhoneAndKeepsItsSession() {
        val alpha = delegated(watch); hangUp(watch)
        val beta = worker("beta")
        val phoneCall = ready(phone)
        decide(route("beta", "베타 일을 해 줘"))
        request(phoneCall, "b1", "beta 에 부탁해")
        assertTrue(said(phoneCall, "beta-done")); assertTrue(await { !app.live.state.value.working })
        assertEquals(beta, app.live.state.value.boundSessionId)
        finish(alpha, "u1"); settle()
        assertFalse("not into the Phone call", phoneCall.comments().any { it.getString("content").contains("alpha-done") })
        hangUp(phone)
        woken(3)
        assertEquals(phone, app.live.state.value.origin); assertFalse(app.phoneMic.occupied)
        assertTrue(await { app.live.state.value.boundSessionId == alpha })
        assertTrue(said(media.last(), "alpha-done"))
    }
    @Test fun X3_aResultOfAlphaIsNotLostToANewerBetaCall() {
        val alpha = delegated(); hangUp()
        worker("beta")
        val newer = ready()
        decide(route("beta", "베타 일을 해 줘"))
        request(newer, "b1", "beta 에 부탁해")
        assertTrue(said(newer, "beta-done")); assertTrue(await { !app.live.state.value.working })
        hangUp()
        finish(alpha, "u1")
        woken(3)
        assertTrue(said(media.last(), "alpha-done"))
    }
    @Test fun X4_openWorkOfAlphaDoesNotLeakIntoBetaAndWakeForItsLaterReplies() {
        val alpha = delegated(); hangUp()
        val beta = worker("beta")
        val newer = ready()
        decide(route("beta", "베타 일을 해 줘"))
        request(newer, "b1", "beta 에 부탁해")
        assertTrue(said(newer, "beta-done")); assertTrue(await { !app.live.state.value.working })
        hangUp()
        arrival(beta, "unrelated")
        woken(3); val onBeta = media.last()
        assertTrue("beta's own next reply", said(onBeta, "late-unrelated"))
        hangUp()
        finish(alpha, "u1")
        woken(4)
        assertTrue(said(media.last(), "alpha-done")); assertEquals("alpha's reply did not leak into beta's call", 0, onBeta.comments().count { it.getString("content").contains("alpha-done") })
    }
    @Test fun X5_liveOffOnPhoneDoesNotTakeWatchWorkBack() {
        holding("alpha")
        val m = ready(watch); fake.liveRouterBehavior = "hold"
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        routerHeld()
        hangUp(watch)
        PhoneViewModel(app).setLiveMode(phone, false)
        finishRouter()
        assertTrue("the Watch's request still goes", await { fake.rawPrompts.size == 1 })
        woken()
        assertEquals(watch, app.live.state.value.origin)
    }
    @Test fun X6_aWatchRevocationTakesBackOnlyTheWatchsWork() {
        val alpha = delegated(); hangUp()
        ready(watch)
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "end").put("probe", "p").toString().toByteArray())
        assertTrue(await { !app.live.active })
        finish(alpha, "u1")
        woken(3)
        assertEquals(phone, app.live.state.value.origin)
        assertTrue(said(media.last(), "alpha-done"))
    }

    // R4-09: the turn's own completion needs no invented row.
    @Test fun Y1_aRowlessCompleteFinalReachesLiveAfterHangup() {
        val alpha = delegated(); hangUp()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.finishHeldTurn(alpha)
        woken()
        assertTrue(said(media.last(), "alpha-done"))
        settle(); assertEquals(1, fake.rawPrompts.size); assertEquals(2, media.size)
    }
    @Test fun Y2_aSilentCompleteFinalIsNoPhantomAndTheNextReplyStillComes() {
        val alpha = conversation("alpha"); fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("NO_REPLY")) }; fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted"))
        hangUp()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.finishHeldTurn(alpha); settle(); recover(); settle()
        assertEquals("nothing to tell", 1, media.size)
        arrival(alpha, "unrelated")
        woken(); assertTrue(said(media.last(), "late-unrelated"))
    }
    @Test fun Y3_aLongRowlessFinalPointsAtItsConversation() {
        val alpha = conversation("alpha"); fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("x".repeat(13000))) }; fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready()
        decide(route("alpha", "회의록을 요약해 줘"))
        request(m)
        assertTrue(said(m, "accepted"))
        hangUp()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.finishHeldTurn(alpha)
        woken()
        assertTrue(said(media.last(), "long answer"))
        assertFalse(media.last().comments().any { it.getString("content").contains("xxxx") })
    }

    // R4-06: the Phone tells the Watch whether it still owes this control.
    @Test fun Z1_aFailureEndOfAWatchCallSaysItsKindAndThatWorkIsOwed() {
        delegated(watch)
        app.live.end("Live reported an error; no automatic reconnect", failed = true)
        assertTrue(await { statuses.any { it.optBoolean("owes") && it.optString("end_reason") == "failure" } })
    }
    @Test fun Z2_aFailureEndWithNothingOwedSaysSo() {
        ready(watch)
        app.live.end("Live reported an error; no automatic reconnect", failed = true)
        assertTrue(await { statuses.any { it.optString("end_reason") == "failure" } })
        assertFalse(statuses.any { it.optBoolean("owes") })
    }
}
