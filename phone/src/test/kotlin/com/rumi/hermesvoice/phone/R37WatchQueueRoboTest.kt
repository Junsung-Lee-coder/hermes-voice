package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import io.mockk.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Actual public Watch Start -> normal B transport -> real ordered sender -> MessageClient
 * await. Only Data Layer delivery/Watch provider observations are synthetic. No replacement
 * transport, direct-start shortcut, fabricated policy acceptance, Phone relay or server changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R37WatchQueueRoboTest : PhoneRoboBase() {
    private class Setup(message: String) : RuntimeException(message)
    private fun fixture(ok: Boolean, why: String) { if (!ok) throw Setup(why) }
    private val packets = ConcurrentLinkedQueue<WatchLiveWire.Packet>()
    private var opened: WatchLiveWire.Packet? = null
    private var incomingSequence = 0L
    private var words = 0L
    private var pumps = 0
    private var holdNext = false
    private var held: TaskCompletionSource<Int>? = null
    private lateinit var messages: MessageClient
    private fun incoming(op: String, body: String = "") {
        val p = opened ?: return
        app.liveWatch.receive("watch-node", WatchLiveWire.packet(p.id, p.media, p.epoch, ++incomingSequence, op, body))
    }
    override fun pump() {
        super.pump()
        if (opened != null && app.live.active && ++pumps % 10 == 0) incoming("ping")
    }
    @Before fun setup() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.admission = { app.live.admitted(it) }
        val n = mockk<Node>(); every { n.id } returns "watch-node"
        val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(n)
        val caps = mockk<CapabilityClient>(); every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            val p = WatchLiveWire.parse(thirdArg<ByteArray>())
            if (p != null) {
                packets += p
                if (p.op == "open") opened = p
                if (p.op == "send") {
                    val j = JSONObject(p.body); val type = j.optString("type")
                    if (type.endsWith(".append")) incoming("event", JSONObject().put("type", type.removeSuffix(".append") + ".appended")
                        .put("client_event_id", j.getString("event_id")).toString())
                }
                if (holdNext) {
                    holdNext = false
                    TaskCompletionSource<Int>().also { held = it }.task
                } else Tasks.forResult(1)
            } else Tasks.forResult(1)
        }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        val original = fake.server.dispatcher
        fake.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(r: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (r.path != "/api/audio/voice-live/session") return original.dispatch(r)
                return okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
                    .setBody(JSONObject().put("ok", true).put("session", JSONObject().put("id", "fixture").put("model", "gpt-live"))
                        .put("transport", JSONObject().put("type", "webrtc").put("sdp", WatchDirectSessionR42RoboTest.PROVIDER_ANSWER)).toString())
            }
        }
        fake.liveRouter = { prompt -> JSONObject().put("ref", Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1])
            .put("action", "route").put("destination", "alpha").put("request", "일을 해 줘").toString() }
    }
    @After fun cleanup() { held?.trySetResult(1); app.live.end(); settle(); baseTearDown() }
    private fun total(text: String) = packets.count { it.op == "send" && JSONObject(it.body).let { j -> j.optString("type") == "session.commentary.append" && j.optString("content").contains(text) } }
    private fun request(id: String) {
        val offset = words; words += 200
        incoming("event", JSONObject().put("type", "session.input_transcript.delta").put("event_id", "words-$id").put("delta", "alpha 에 일을 부탁해 $id").put("start_ms", offset).put("end_ms", offset + 100).toString())
        incoming("event", JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", offset + 101)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
    }
    private fun feed(a: String) { app.live.onSessionMessages(app.bodyScope()!!, runBlocking { app.wiring().core.sessions.reconciliationHistory(a, 30) }); settle() }
    private fun start(a: String) {
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "r37-direct-control").put("op", "start").put("direct", true).toString().toByteArray())
        fixture(await { opened != null }, "public B Watch Start did not open transport")
        fixture(JSONObject(opened!!.body).optBoolean("direct"), "not the actual Watch-owned B route")
        incoming("offer", WatchDirectSessionR42RoboTest.WATCH_OFFER)
        fixture(await { packets.any { it.op == "answer" } }, "Watch offer not answered")
        incoming("connected"); incoming("event", "{\"type\":\"session.started\",\"session\":{\"id\":\"synthetic\"}}")
        fixture(await { app.live.state.value.ready }, "actual direct call not ready")
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("r37-direct-seed").let { (k, p) -> k to p.put("message_uid", "direct-seed")
            .put("persisted_turn", JSONObject().put("complete", true).put("final_assistant_row_id", fake.rows.getValue(a).messages.size + 1)) }) }
        request("seed")
        fixture(await(12_000) { total("r37-direct-seed") == 1 && !app.live.state.value.working }, "real direct voice seed not delivered")
    }
    private fun queuedReply(typed: Boolean, laterVoiceBeforeRelease: Boolean = false) {
        val a = conversation("alpha"); val model = open(a); start(a)
        val call = app.live.callIdentity()
        val transport = PhoneLiveVoiceController::class.java.getDeclaredField("transport").also { it.isAccessible = true }.get(app.live)
        fixture(transport is WatchDirectLiveTransport, "actual direct transport replaced")
        // Hold ONE actual MessageClient await. Reply data sits behind it, not at the provider.
        holdNext = true; app.live.setMuted(true)
        fixture(await { held != null }, "real sender did not reach held MessageClient await")
        fake.injectFinalRow(a, "r37-queued-old", 1_800_000_000.0, "queued-old-U"); feed(a)
        val queued = transport!!.javaClass.getDeclaredField("providerQueued").also { it.isAccessible = true }.get(transport) as AtomicInteger
        fixture(await { queued.get() > 0 }, "real session reply not in transport-owned unsent queue")
        fixture(total("r37-queued-old") == 0, "reply already crossed transport before TEXT")
        if (typed) {
            fake.scripts[a] = { listOf(FakeHermesDashboard.complete("typed-fixture-final")) }
            fake.turnBehavior = { if (it == a) "hold" else "start_first" }
            model.setDraft("real newer typed admission"); model.send()
            fixture(await(12_000) { fake.heldTurns.containsKey(a) && model.state.value.pendingSends.any { it.send.text == "real newer typed admission" && it.delivered } && app.replyInput.state().text }, "actual typed admission absent")
            // Positively finish T's real reader before the later-new-voice control. An
            // empty never-completing T makes that control wait on an earlier turn forever.
            fake.finishHeldTurn(a, finalUid = "typed-T-fixture", finalTimestamp = 1_800_000_001.0)
            fixture(await(12_000) { model.state.value.sendsInFlight == 0 }, "typed fixture reader not completed")
            fake.turnBehavior = { "start_first" }
        }
        // Stop/Mute/control must still follow the denied reply without an exact-sequence hole.
        app.live.setMuted(false)
        if (laterVoiceBeforeRelease) {
            fake.scripts[a] = { emptyList() }; request("new-voice-before-drain")
            fixture(await(12_000) { !app.replyInput.state().text && fake.rawPrompts.size >= 3 }, "later positive voice admission absent")
        }
        held!!.setResult(1)
        fixture(await(12_000) { queued.get() == 0 && packets.any { it.op == "mute" && it.body == "false" } }, "actual ordered queue failed to drain/control lost")
        await(2_500) { false }
        assertEquals("unsent automatic session reply must not borrow queue-time permission after TEXT", if (typed) 0 else 1, total("r37-queued-old"))
        assertTrue("independent deliberate Watch call stays alive", app.live.active && app.live.callIdentity() == call)
        assertTrue("paired control and feed remain", app.liveWatch.canReopen("watch-node"))
        assertFalse("no Phone mic or Phone relay fallback", app.phoneMic.occupied)
        val seqs = packets.map { it.seq }
        assertEquals("no dropped-command sequence holes", (1L..seqs.size.toLong()).toList(), seqs)
        assertTrue(runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.any { it.messageUid == "queued-old-U" })
        if (typed && !laterVoiceBeforeRelease) {
            fake.scripts[a] = { listOf(FakeHermesDashboard.complete("r37-new-voice-answer")) }
            request("new-voice-after-drain")
            assertTrue("later actual voice admits NEW returns", await(12_000) { total("r37-new-voice-answer") == 1 })
            assertEquals("old denied queue debt never resurrects", 0, total("r37-queued-old"))
        }
    }
    @Test fun queue_textAfterEnqueueBlocksActualWatchDispatch() = queuedReply(true)
    @Test fun queue_textThenLaterVoiceDoesNotResurrectOldUnsentReply() = queuedReply(true, true)
    @Test fun control_queuedVoiceReplyAndMuteStillDispatchInOrder() = queuedReply(false)
}
