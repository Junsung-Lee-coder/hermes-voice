package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

/**
 * What identifies a return. Compression: a follow lease moves only along the server's own compression edge, read by the repository, with its account, device and cursor; nothing else is substituted.
 * A rowless final: it is told as its own text and is never tied to an older row that happens to have the same words. Real controller, follow, repository, gateway port and reconciler over a socket to
 * the dashboard double, whose compression edge and row numbering are the double's; server compression timing is not exercised. Simulated: the provider peer, the routing agent and the Data Layer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R22ReturnIdentityRoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun user(text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun told(words: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }.count { it.getString("content").contains(words) }
    }
    private val media = ArrayList<Media>()
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private val decisions = ArrayDeque<(String) -> String>()
    private var controls = 0
    private var uid = 0
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun route(alias: String, request: String): (String) -> String = { r -> JSONObject().put("ref", r).put("action", "route").put("destination", alias).put("request", request).toString() }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        fake.liveRouter = { prompt -> (synchronized(decisions) { decisions.removeFirstOrNull() } ?: error("no scripted decision"))(ref(prompt)) }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
        val messages = mockk<MessageClient>(); every { messages.sendMessage(any(), any(), any()) } returns Tasks.forResult(1)
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() { fake.refuseGatewayUpgrades = false; fake.turnBehavior = { "start_first" }; app.live.end(); settle(); baseTearDown() }
    private fun ready(origin: VoiceOrigin): Media {
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-${++controls}").put("op", "start").put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the call is up", await(12_000) { app.live.state.value.ready })
        return media.last()
    }
    private fun hangUp(origin: VoiceOrigin = app.live.state.value.origin) {
        val call = app.live.callIdentity()
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "end").put("hangup", true).put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the media call ended", await { !app.live.active || app.live.callIdentity() != call })
    }
    /** The turn's complete names its exact final row, as the server does when it can. */
    private fun answeredWithRow(id: String, answer: String) {
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete(answer).let { (kind, payload) -> kind to payload.put("message_uid", "row-${++uid}").put("persisted_turn", JSONObject().put("final_assistant_row_id", fake.rows.getValue(id).messages.size + 1).put("complete", true)) }) }
    }
    /** The turn's complete names no row. */
    private fun answeredRowless(id: String, answer: String) { fake.scripts[id] = { listOf(FakeHermesDashboard.complete(answer)) } }
    private fun delegate(m: Media, notice: String) { synchronized(decisions) { decisions.add(route("alpha", "일을 해 줘 $notice")) }; m.user("alpha 에 부탁해 $notice"); m.delegate(notice) }
    private fun total(words: String) = media.sumOf { it.told(words) }
    private fun recover() { val done = java.util.concurrent.atomic.AtomicBoolean(false); app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }; await(12_000) { done.get() } }
    private fun polled() { await(5_000) { false } }
    private fun listRead() = runBlocking { app.wiring().core.sessions.listConversations(false, adoptMarked = false) }
    /** Work delegated from [origin] and told, the call hung up: this device's return of alpha, with a real cursor. */
    private fun returning(origin: VoiceOrigin): String {
        val alpha = conversation("alpha"); answeredWithRow(alpha, "첫-답")
        val m = ready(origin); delegate(m, "d1")
        assertTrue(await(12_000) { m.told("첫-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        hangUp(origin)
        return alpha
    }

    // R22-04: the return follows only the server's own compression edge.
    @Test fun R2204_aRekeyedReturnStillReopensLiveForTheContinuationsReply() {
        val alpha = returning(phone)
        val tip = fake.compress(alpha)
        listRead(); settle()
        fake.injectFinalRow(tip, "압축-뒤-답", 1_800_000_000.0, "after-compression")
        recover()
        assertTrue("the continuation's reply comes back: ${media.size}, ${app.live.state.value.status}", await(20_000) { media.size == 2 && app.live.state.value.ready })
        assertEquals("on the device that delegated", phone, app.live.state.value.origin)
        assertTrue(await(12_000) { media.last().told("압축-뒤-답") == 1 })
    }
    @Test fun R2204_theCursorSurvivesTheRekeySoOlderRowsAreNotToldAgain() {
        val alpha = returning(phone)
        val tip = fake.compress(alpha) // the double copies the parent's rows onto the continuation under their ids
        listRead(); settle()
        fake.injectFinalRow(tip, "압축-뒤-답", 1_800_000_000.0, "after-compression")
        recover()
        assertTrue(await(20_000) { total("압축-뒤-답") == 1 })
        polled()
        assertEquals("the row before the compression once", 1, total("첫-답"))
        assertEquals("the new row once", 1, total("압축-뒤-답"))
        assertEquals("nothing resent", 1, fake.rawPrompts.size)
    }
    @Test fun R2204_aWatchsReturnStaysTheWatchsAcrossARekey() {
        val alpha = returning(watch)
        val tip = fake.compress(alpha)
        listRead(); settle()
        fake.injectFinalRow(tip, "압축-뒤-답", 1_800_000_000.0, "after-compression")
        recover()
        assertTrue("reopened: ${media.size}", await(20_000) { media.size == 2 && app.live.state.value.ready })
        assertEquals(watch, app.live.state.value.origin); assertFalse("no Phone microphone", app.phoneMic.occupied)
    }
    @Test fun R2204_theSavedReturnNamesTheContinuation() {
        val alpha = returning(phone)
        val tip = fake.compress(alpha)
        listRead(); settle()
        val saved = JSONObject(app.localStore.getString("live_returns_v1")!!).getJSONArray("leases")
        val sessions = (0 until saved.length()).map { saved.getJSONObject(it).getString("session") }
        assertTrue("a new process follows the continuation: $sessions", tip in sessions)
        assertFalse(alpha in sessions)
    }
    @Test fun R2204_twoCompressionsBetweenReadsStillArriveAtTheTip() {
        val alpha = returning(phone)
        val tip = fake.compress(fake.compress(alpha))
        listRead(); settle()
        fake.injectFinalRow(tip, "두-번-압축-뒤-답", 1_800_000_000.0, "after-two")
        recover()
        assertTrue(await(20_000) { total("두-번-압축-뒤-답") == 1 })
    }
    @Test fun R2204_aProcessThatDiedBetweenTheRekeyAndItsSaveStillFollowsTheContinuation() {
        val alpha = returning(phone)
        val saved = app.localStore.getString("live_returns_v1")!!
        val tip = fake.compress(alpha)
        listRead(); settle()
        // The old process goes with a saved return that still names the parent: the repository's durable record of the edge must carry it.
        app.live.end(); settle()
        app.localStore.putString("live_returns_v1", saved)
        val c = com.rumi.hermesvoice.phone.live.PhoneLiveVoiceController(app)
        c.transportFactory = { Media().also { media += it } }
        c.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        c.admission = { c.admitted(it) }
        for (f in PhoneApp::class.java.declaredFields) if (f.name == "liveLazy" || f.name == "live\$delegate") { f.isAccessible = true; f.set(app, lazyOf(c)) }
        fake.injectFinalRow(tip, "복구-뒤-답", 1_800_000_000.0, "after-restart")
        recover()
        assertTrue("the restored return arrives at the continuation: ${media.size}", await(20_000) { total("복구-뒤-답") == 1 })
    }
    @Test fun R2204_aCompressionDuringTheBoundCallKeepsThatCallHearingTheSession() {
        val alpha = conversation("alpha"); answeredWithRow(alpha, "첫-답")
        val m = ready(phone); delegate(m, "d1")
        assertTrue(await(12_000) { m.told("첫-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        val tip = fake.compress(alpha)
        listRead(); settle()
        fake.injectFinalRow(tip, "압축-뒤-답", 1_800_000_000.0, "after-compression")
        assertTrue("told on the call that is up: ${m.told("압축-뒤-답")}, ${app.live.state.value.status}", await(12_000) { m.told("압축-뒤-답") == 1 })
        assertEquals("the same call", 1, media.size); assertEquals(1, m.told("첫-답"))
    }
    /** No translation of row numbers exists: when the continuation's own numbers are all below the saved cursor it cannot say what is new, and the user is told rather than left waiting. */
    @Test fun R2204_aContinuationNumberedBelowTheCursorIsSaidNotSilentlyLost() {
        val alpha = returning(phone)
        val tip = fake.compress(alpha)
        val rows = fake.rows.getValue(tip).messages
        synchronized(rows) { rows.clear(); rows += JSONObject().put("id", 1).put("session_id", tip).put("role", "assistant").put("content", "낮은-번호-답").put("timestamp", 1_800_000_000.0).put("finish_reason", "stop").put("message_uid", "low-row") }
        listRead(); settle()
        recover()
        assertTrue("said: ${app.live.state.value.status}", await(12_000) { app.live.state.value.status.contains("compressed") })
        assertEquals("no reply is invented for it", 0, total("낮은-번호-답"))
    }
    @Test fun G_aBranchIsNotAContinuationAndItsReplyIsNotTold() {
        val alpha = returning(phone)
        fake.branch(alpha, "branch-1"); fake.setCreatedSource("branch-1", fake.rows.getValue(alpha).createdSource)
        listRead(); settle()
        fake.injectFinalRow("branch-1", "가지-답", 1_800_000_000.0, "branch-row")
        recover(); polled()
        assertEquals("no other session is substituted", 1, media.size); assertEquals(0, total("가지-답"))
    }
    @Test fun G_anUnrelatedConversationIsNotSubstituted() {
        returning(phone)
        val beta = conversation("beta")
        listRead(); settle()
        fake.injectFinalRow(beta, "다른-답", 1_800_000_000.0, "other-row")
        recover(); polled()
        assertEquals(1, media.size); assertEquals(0, total("다른-답"))
    }
    @Test fun G_liveOffAfterARekeyReopensNothing() {
        val alpha = returning(phone)
        val tip = fake.compress(alpha)
        listRead(); settle()
        PhoneViewModel(app).updateWatch(app.settings.watchSettings().copy(phoneLiveEnabled = false, watchLiveEnabled = false)); settle()
        fake.injectFinalRow(tip, "꺼진-뒤-답", 1_800_000_000.0, "off-row")
        recover(); polled()
        assertEquals(1, media.size)
    }
    @Test fun G_aCompressionNotYetListedKeepsTheOldId() {
        val alpha = returning(phone)
        fake.compress(alpha)
        val saved = JSONObject(app.localStore.getString("live_returns_v1")!!).getJSONArray("leases")
        assertEquals("nothing moves before the server's own list says so", alpha, saved.getJSONObject(0).getString("session"))
    }

    // R22-07: a rowless final is its own text.
    @Test fun R2207_aRowlessFinalOnTheCallEqualToAnOlderToldRowIsStillTold() {
        val alpha = conversation("alpha"); answeredWithRow(alpha, "같은-답")
        val m = ready(phone); delegate(m, "d1")
        assertTrue(await(12_000) { m.told("같은-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        answeredRowless(alpha, "같은-답")
        delegate(m, "d2")
        assertTrue("the second reply has the same words and is another reply: ${m.told("같은-답")}", await(12_000) { m.told("같은-답") == 2 })
    }
    @Test fun R2207_aRowlessFinalAfterAHangupEqualToAnOlderToldRowIsStillTold() {
        val alpha = conversation("alpha"); answeredWithRow(alpha, "같은-답")
        val m = ready(phone); delegate(m, "d1")
        assertTrue(await(12_000) { m.told("같은-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        answeredRowless(alpha, "같은-답"); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        delegate(m, "d2")
        assertTrue(await(12_000) { m.told("Hermes accepted") >= 1 && fake.heldTurns.containsKey(alpha) })
        hangUp(phone)
        fake.finishHeldTurn(alpha)
        assertTrue("told again on a reopened call: ${total("같은-답")}, ${app.live.state.value.status}", await(20_000) { total("같은-답") == 2 })
        assertEquals(2, fake.rawPrompts.size)
    }
    @Test fun R2207_aRowlessFinalTheReconcilerFindsEqualToAnOlderToldRowIsStillTold() {
        val alpha = conversation("alpha"); answeredWithRow(alpha, "같은-답")
        val m = ready(phone); delegate(m, "d1")
        assertTrue(await(12_000) { m.told("같은-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        answeredRowless(alpha, "같은-답"); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        delegate(m, "d2")
        assertTrue(await(12_000) { m.told("Hermes accepted") >= 1 && fake.heldTurns.containsKey(alpha) })
        hangUp(phone)
        fake.refuseGatewayUpgrades = true; fake.dropGateway()
        assertTrue("the reader gave up and told so", await(20_000) { media.size == 2 && app.live.state.value.ready && media.last().told("sent, but") > 0 })
        fake.finishHeldTurn(alpha)
        fake.refuseGatewayUpgrades = false
        assertTrue("reconciled", await(15_000) { app.onActivityStarted(); com.rumi.hermesvoice.core.net.AcceptedTurnStore(app.localStore).pending().isEmpty() })
        assertTrue("the reconciler's rowless final is told as its own text: ${total("같은-답")}", await(12_000) { total("같은-답") == 2 })
        assertEquals(2, fake.rawPrompts.size)
    }
    @Test fun G_aFinalNamingItsRowIsToldOnceByThatRow() {
        val alpha = conversation("alpha"); answeredWithRow(alpha, "행-있는-답")
        val m = ready(phone); delegate(m, "d1")
        assertTrue(await(12_000) { m.told("행-있는-답") == 1 })
        polled()
        assertEquals("the same row once", 1, total("행-있는-답"))
    }
    @Test fun G_twoRowsWithEqualWordsAreEachTold() {
        val alpha = returning(phone)
        fake.injectFinalRow(alpha, "같은-말", 1_800_000_000.0, "equal-1")
        recover()
        assertTrue(await(20_000) { media.size == 2 && total("같은-말") == 1 })
        fake.injectFinalRow(alpha, "같은-말", 1_800_000_001.0, "equal-2")
        recover()
        assertTrue("each row, whatever its words: ${total("같은-말")}", await(20_000) { total("같은-말") == 2 })
    }
}
