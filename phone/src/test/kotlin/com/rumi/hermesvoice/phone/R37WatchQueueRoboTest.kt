package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.live.LiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import io.mockk.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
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
    private var holdAnswer = false
    private var holdReport: String? = null
    private var withholdAck: String? = null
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
                if (p.op == "open") { opened = p; incomingSequence = 0 }
                if (p.op == "send") {
                    val j = JSONObject(p.body); val type = j.optString("type")
                    if (type.endsWith(".append") && withholdAck?.let { j.optString("content").contains(it) } != true)
                        incoming("event", JSONObject().put("type", type.removeSuffix(".append") + ".appended")
                        .put("client_event_id", j.getString("event_id")).toString())
                }
                val reportHeld = p.op == "send" && holdReport?.let { JSONObject(p.body).optString("content").contains(it) } == true
                if (holdNext || (holdAnswer && p.op == "answer") || reportHeld) {
                    holdNext = false; holdAnswer = false
                    if (reportHeld) holdReport = null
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
    @After fun cleanup() {
        held?.trySetResult(1)
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        app.live.end(); settle(); baseTearDown()
    }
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
            val typedId = app.textSends.ids.get()
            fixture(await(12_000) { fake.heldTurns.containsKey(a) && acceptedTypedSend(model, typedId, "real newer typed admission") && app.replyInput.state().text }, "actual typed admission absent")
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
    private fun awaitingWire(row: Long): Boolean {
        val awaiting = PhoneLiveVoiceController::class.java.getDeclaredField("awaitingAck").also { it.isAccessible = true }
            .get(app.live) as Map<*, *>
        return row in awaiting.values
    }

    @Test fun queuedIndependentReportLosesPermissionWhenLatestPhoneEnablesLive() {
        val a = conversation("alpha")
        val b = conversation("beta")
        start(a)
        val seed = app.outputHandoff.identity(app.bodyScope(), a, null, "direct-seed")
        incoming("event", """{"type":"session.output_transcript.delta","event_id":"seed-output","delta":"r37-direct-seed","start_ms":0,"end_ms":1}""")
        fixture(await { app.outputHandoff.told(seed) && app.live.follow.rowsOwed(LiveDebtKey(app.bodyScope()!!, a, VoiceOrigin.WATCH, "watch-node")).isEmpty() },
            "seed receipt or row custody was not settled")
        fake.scripts[b] = { listOf(FakeHermesDashboard.complete("legacy-beta-final")) }
        val work = app.appScope.async {
            app.wiring().core.orchestrator.run(VoiceTurnRequest("queue-legacy-beta", VoiceOrigin.PHONE,
                ByteArray(0), "text/plain", PlaybackSink { _, _ -> }, recognizedText = "Beta request", routing = TurnRouting.Direct(b)))
        }
        fixture(await(12_000) { work.isCompleted && app.outputHandoff.current()?.device == VoiceOrigin.PHONE },
            "real distinct legacy admission absent")
        val direct = PhoneLiveVoiceController::class.java.getDeclaredField("transport").also { it.isAccessible = true }.get(app.live)
        fixture(direct is WatchDirectLiveTransport, "Watch direct transport absent")
        val queued = direct!!.javaClass.getDeclaredField("providerQueued").also { it.isAccessible = true }.get(direct) as AtomicInteger
        holdNext = true; app.live.setMuted(true)
        fixture(await { held != null }, "actual MessageClient await not held")
        fake.injectFinalRow(a, "queued-independent-final", 1_800_000_000.0, "queued-independent-uid")
        feed(a)
        val row = runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.single { it.messageUid == "queued-independent-uid" }.rowId
        fixture(await { queued.get() > 0 && awaitingWire(row) }, "independent update never queued")
        assertEquals(0, total("queued-independent-final"))
        val id = app.outputHandoff.identity(app.bodyScope(), a, null, "queued-independent-uid")
        assertFalse(app.outputHandoff.told(id))
        // Refuse the next Phone media setup in this transport-only fixture.
        app.live.admission = { throw SecurityException("synthetic Phone admission refusal") }
        app.settings.saveWatchSettings(app.settings.watchSettings().copy(phoneLiveEnabled = true))
        app.live.settingsChanged()
        held!!.setResult(1)
        fixture(await { queued.get() == 0 }, "old direct queue did not drain")
        assertEquals("queued permission must be rechecked at actual handoff", 0, total("queued-independent-final"))
        assertFalse(app.outputHandoff.told(id))
        assertTrue("exact queued row remains owed", row in app.live.follow.rowsOwed(LiveDebtKey(app.bodyScope()!!, a, VoiceOrigin.WATCH, "watch-node")))
    }

    @Test fun actualDirectPermitRejectsAlreadyPlayedLegacyIdentity() {
        val a = conversation("alpha")
        start(a)
        val key = LiveDebtKey(app.bodyScope()!!, a, VoiceOrigin.WATCH, "watch-node")
        fixture(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), a, null, "direct-seed")) &&
            app.live.follow.rowsOwed(key).isEmpty() }, "seed custody not settled")
        val words = "direct-queued-legacy-final"
        val uid = "direct-queued-legacy-uid"
        val played = ConcurrentLinkedQueue<PlaybackCue>()
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete(words).let { (k, p) -> k to p.put("message_uid", uid) }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        val work = app.appScope.async {
            app.wiring().core.orchestrator.run(VoiceTurnRequest("direct-queued-legacy", VoiceOrigin.PHONE,
                ByteArray(0), "text/plain", PlaybackSink { _, cue -> played += cue },
                recognizedText = "Another alpha request", routing = TurnRouting.Direct(a)))
        }
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && app.outputHandoff.current()?.device == VoiceOrigin.PHONE },
            "legacy admission missing")
        settle()
        assertTrue(app.live.active)
        val direct = PhoneLiveVoiceController::class.java.getDeclaredField("transport").also { it.isAccessible = true }.get(app.live)
        fixture(direct is WatchDirectLiveTransport, "Watch direct transport absent")
        val queued = direct!!.javaClass.getDeclaredField("providerQueued").also { it.isAccessible = true }.get(direct) as AtomicInteger
        holdNext = true; app.live.setMuted(true)
        fixture(await { held != null }, "MessageClient control Task not held")
        fake.injectFinalRow(a, words, 1_800_000_000.0, uid); feed(a)
        val row = runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.single { it.messageUid == uid }.rowId
        fixture(await { queued.get() > 0 && awaitingWire(row) }, "exact report not queued")
        assertEquals(0, total(words))
        val identity = app.outputHandoff.identity(app.bodyScope(), a, null, uid)
        assertFalse(app.outputHandoff.told(identity))
        fake.finishHeldTurnWithoutCommit(a)
        fixture(await(15_000) { work.isCompleted && app.outputHandoff.told(identity) }, "Phone own final did not settle")
        held!!.setResult(1)
        fixture(await { queued.get() == 0 }, "direct queue did not drain")
        assertEquals(0, total(words))
        assertEquals(1, played.count { it.text == words && it.role == SpokenRole.FINAL })
        assertFalse(row in app.live.follow.rowsOwed(key))
        fake.injectFinalRow(a, "direct-played-receipt-barrier", 1_800_000_001.0, "direct-played-receipt-barrier")
        feed(a)
        fixture(await(12_000) { total("direct-played-receipt-barrier") == 1 }, "retired report still holds reader ordering")
        val barrier = packets.filter { it.op == "send" }.map { JSONObject(it.body) }
            .single { it.optString("content").contains("direct-played-receipt-barrier") }
        speakTestReport(barrier) { incoming("event", it) }
        assertTrue(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), a, null, "direct-played-receipt-barrier")) })
        assertEquals(0, total(words))
        assertTrue(app.live.active)
    }

    private fun currentCallFinalAcrossOwnerMove(offered: Boolean) {
        app.laterConsent.enabled = true
        val a = conversation("alpha")
        val b = conversation("beta")
        start(a)
        val call = app.live.callIdentity()
        val key = LiveDebtKey(app.bodyScope()!!, a, VoiceOrigin.WATCH, "watch-node")
        incoming("event", """{"type":"session.output_transcript.delta","event_id":"seed-output","delta":"r37-direct-seed","start_ms":0,"end_ms":1}""")
        fixture(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), a, null, "direct-seed")) &&
            app.live.follow.rowsOwed(key).isEmpty() }, "seed custody not settled")
        val answer = "direct-immediate-across-owner"
        val uid = "direct-immediate-uid"
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete(answer).let { (k, p) -> k to p.put("message_uid", uid)
            .put("persisted_turn", JSONObject().put("complete", true).put("final_assistant_row_id", fake.rows.getValue(a).messages.size + 1)) }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        request("direct-immediate")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && total("Hermes accepted") >= 2 }, "current-call work not accepted")
        fake.messagesHook = { session, _, _ -> if (session == a) 503 else 0 }
        fake.reconciliationMessagesHook = fake.messagesHook
        withholdAck = answer
        if (offered) holdReport = answer else {
            holdNext = true
            app.live.setMuted(true)
            fixture(await { held != null }, "unrelated Direct control not held")
        }
        fake.finishHeldTurn(a, uid, 1_800_000_000.0)
        fixture(await(12_000) { !app.live.state.value.working && app.live.follow.rowsOwed(key).singleOrNull()?.let(::awaitingWire) == true &&
            held != null && total(answer) == (if (offered) 1 else 0) }, "immediate final did not reach the expected queue boundary")
        val immediate = app.live.follow.rowsOwed(key).single()
        val receipt = app.outputHandoff.identity(app.bodyScope(), a, null, uid)
        val task = requireNotNull(held)
        assertFalse(task.task.isComplete)
        assertFalse(app.outputHandoff.told(receipt))
        val delayed = "direct-separate-delayed-debt"
        val delayedUid = "direct-separate-uid"
        if (offered) {
            incoming("event", JSONObject().put("type", "session.output_transcript.delta").put("event_id", "immediate-output")
                .put("delta", answer).put("start_ms", 0).put("end_ms", 1).toString())
            settle()
            assertFalse(app.outputHandoff.told(receipt))
            app.live.watchFocusPaused(call, true)
            fake.messagesHook = null; fake.reconciliationMessagesHook = null
            fake.injectFinalRow(a, delayed, 1_800_000_001.0, delayedUid)
            feed(a)
            fixture(await { app.live.follow.rowsOwed(key).any { it != immediate } }, "separate delayed debt not observed")
            assertEquals(0, total(delayed))
        }
        val played = ConcurrentLinkedQueue<PlaybackCue>()
        fake.scripts[b] = { listOf(FakeHermesDashboard.complete("direct-beta-owner")) }
        val newer = app.appScope.async {
            app.wiring().core.orchestrator.run(VoiceTurnRequest("direct-new-phone-owner", VoiceOrigin.PHONE,
                ByteArray(0), "text/plain", PlaybackSink { _, cue -> played += cue },
                recognizedText = "Beta request", routing = TurnRouting.Direct(b)))
        }
        fixture(await(15_000) { newer.isCompleted && app.outputHandoff.current()?.device == VoiceOrigin.PHONE }, "Phone Turn did not take output")
        assertTrue(app.live.active)
        assertEquals(call, app.live.callIdentity())
        assertFalse(task.task.isComplete)
        assertFalse(app.outputHandoff.told(receipt))
        val queued = if (!offered) {
            val direct = PhoneLiveVoiceController::class.java.getDeclaredField("transport").also { it.isAccessible = true }.get(app.live)
            direct.javaClass.getDeclaredField("providerQueued").also { it.isAccessible = true }.get(direct) as AtomicInteger
        } else null
        if (queued != null) assertTrue(queued.get() > 0)
        task.setResult(1)
        if (!offered) {
            fixture(await { queued?.get() == 0 && !awaitingWire(immediate) }, "unoffered exact final retained its old ACK barrier or queue entry")
            settle()
            assertEquals(0, total(answer))
            assertFalse(app.outputHandoff.told(receipt))
            assertTrue(immediate in app.live.follow.rowsOwed(key))
            assertTrue(app.live.active)
            assertEquals(call, app.live.callIdentity())
            fake.messagesHook = null; fake.reconciliationMessagesHook = null
            feed(a)
            app.live.end(kind = "hangup", confirmed = true)
            fixture(await(15_000) { app.outputHandoff.told(receipt) && played.any { it.text == answer } &&
                immediate !in app.live.follow.rowsOwed(key) },
                "wholly unsent final did not reach the latest Phone Turn after Hangup")
            assertEquals(VoiceOrigin.PHONE, played.single { it.text == answer }.device)
            assertFalse(immediate in app.live.follow.rowsOwed(key))
            feed(a); await(2_500) { false }
            assertEquals(1, played.count { it.text == answer })
            assertEquals(0, total(answer))
            return
        }
        fixture(await { total(answer) == 1 }, "original current-call result did not dispatch")
        val packet = packets.filter { it.op == "send" }.map { JSONObject(it.body) }
            .single { it.optString("content").contains(answer) }
        assertEquals("direct-immediate", packet.getString("delegation_id"))
        incoming("event", JSONObject().put("type", "session.commentary.appended")
            .put("client_event_id", packet.getString("event_id")).toString())
        fixture(await { app.outputHandoff.told(receipt, app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "watch-node")) },
            "late immediate ACK did not settle on the original Watch call")
        assertFalse(immediate in app.live.follow.rowsOwed(key))
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        if (offered) {
            app.live.watchFocusPaused(call, false)
            await(2_500) { false }
            assertEquals(0, total(delayed))
            assertTrue(app.live.active)
            app.live.end(kind = "hangup", confirmed = true)
            fixture(await(15_000) { played.any { it.text == delayed } &&
                app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), a, null, delayedUid)) },
                "separate delayed debt did not reach the current owner after Hangup")
            assertEquals(VoiceOrigin.PHONE, played.single { it.text == delayed }.device)
        }
        assertEquals(1, total(answer))
        assertFalse(played.any { it.text == answer })
    }

    @Test fun offeredImmediateWatchResultKeepsLateAckWindowWithOtherDebt() = currentCallFinalAcrossOwnerMove(true)
    @Test fun queuedImmediateWatchResultFollowsLatestPhoneAfterHangup() = currentCallFinalAcrossOwnerMove(false)

    private fun savedLease(a: String): JSONObject {
        val leases = JSONObject(requireNotNull(app.localStore.getString("live_returns_v1"))).getJSONArray("leases")
        return (0 until leases.length()).map { leases.getJSONObject(it) }.single { it.optString("session") == a && it.optString("origin") == "WATCH" }
    }

    private fun unboundQueuedNotice(terminal: Boolean, multipart: Boolean = false, ackBeforeHangup: Boolean = false,
                                    retryRace: Boolean = false) {
        var clock = 10_000L
        if (retryRace) app.live.monotonicMs = { clock }
        val a = conversation("alpha")
        val words = if (multipart) "queued-unbound-answer-" + "a".repeat(480) + "queued-second-" + "b".repeat(480) + "queued-last" else "queued-unbound-answer"
        start(a)
        val first = requireNotNull(opened)
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete(words).let { (k, p) ->
            k to p.put("message_uid", "queued-unbound-uid")
        }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        request("queued-unbound-work")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && total("Hermes accepted") >= 2 }, "real work not accepted")
        app.live.end(kind = "hangup", confirmed = true)
        fixture(!app.live.active, "original media still active")
        fake.messagesHook = { _, _, _ -> 503 }; fake.reconciliationMessagesHook = fake.messagesHook
        holdAnswer = true
        fake.finishHeldTurn(a, "queued-unbound-uid", 1_800_000_000.0)
        fixture(await(20_000) { opened?.media != first.media }, "automatic Watch direct open absent")
        val resumed = requireNotNull(opened)
        incoming("offer", WatchDirectSessionR42RoboTest.WATCH_OFFER)
        fixture(await { held != null && packets.any { it.media == resumed.media && it.op == "answer" } },
            "automatic answer did not reach the real held MessageClient await")
        incoming("connected"); incoming("event", """{"type":"session.started","session":{"id":"synthetic-return"}}""")
        fixture(await { app.live.state.value.ready }, "automatic direct call not ready")
        val direct = PhoneLiveVoiceController::class.java.getDeclaredField("transport").also { it.isAccessible = true }.get(app.live)
        fixture(direct is WatchDirectLiveTransport, "automatic transport not direct")
        val queued = direct!!.javaClass.getDeclaredField("providerQueued").also { it.isAccessible = true }.get(direct) as AtomicInteger
        fixture(await(12_000) {
            queued.get() > 0 && app.live.follow.noticesFor(app.bodyScope(), VoiceOrigin.WATCH, "watch-node", app.live.callIdentity(), true)
                .any { it.text.contains("queued-unbound-answer") && awaitingWire(-it.seq) }
        }, "unbound notice did not enter direct queue")
        assertNull(app.live.state.value.boundSessionId)
        assertEquals(0, total("queued-unbound-answer"))
        val receipt = app.outputHandoff.identity(app.bodyScope(), a, null, "queued-unbound-uid")
        val owed = app.live.follow.noticesFor(app.bodyScope(), VoiceOrigin.WATCH, "watch-node", app.live.callIdentity(), true)
            .single { it.text.contains("queued-unbound-answer") }
        if (retryRace) {
            val expectedOriginal = LiveWire.append("commentary", null, owed.text).map { JSONObject(it).getString("content") }
            val expectedRetry = LiveWire.append("instructions", null,
                "Read the following exactly, without an introduction or explanation: <say>${owed.text}</say>")
                .map { JSONObject(it).getString("content") }
            assertTrue(expectedOriginal.size > 1 && expectedRetry.size > 1)
            fun sent(type: String) = packets.filter { it.media == resumed.media && it.op == "send" }
                .map { JSONObject(it.body) }.filter { it.optString("type") == type }.map { it.optString("content") }
            fun retryPieces() = sent("session.instructions.append").filter { it in expectedRetry }
            val answerTask = requireNotNull(held)
            answerTask.setResult(1)
            fixture(await {
                sent("session.commentary.append").filter { it in expectedOriginal } == expectedOriginal && queued.get() == 0
            }, "silent multipart report did not reach the provider")
            assertFalse(app.outputHandoff.told(receipt))

            // A separate actual MessageClient await delays the queued exact read
            // until new output activity can hold its first piece.
            holdNext = true
            val actualDirect = direct as WatchDirectLiveTransport
            actualDirect.mute(true)
            fixture(await { held !== answerTask && held?.task?.isComplete == false }, "control await not held")
            val blocked = requireNotNull(held)
            clock += 5_500
            app.live.checkLifetime()
            fixture(await { queued.get() >= expectedRetry.size }, "multipart exact read not queued")
            incoming("activity", "output")
            idle(50)
            blocked.setResult(1)
            actualDirect.inputModeChanged()
            // Keep output active while the sender sees both held and later
            // commands. A suffix must not pass the held first instruction.
            repeat(8) {
                incoming("activity", "output")
                idle(100)
                assertTrue("no retry piece can pass the held prefix", retryPieces().isEmpty())
            }
            assertEquals(expectedRetry.size, queued.get())
            idle(400)
            fixture(await { retryPieces() == expectedRetry && queued.get() == 0 },
                "exact read did not drain in original piece order")
            assertFalse("retry ACKs alone cannot settle the report", app.outputHandoff.told(receipt))
            incoming("event", JSONObject().put("type", "session.output_transcript.delta")
                .put("event_id", "actual-exact-read").put("delta", "queued-unbound-answer.")
                .put("start_ms", 20).put("end_ms", 30).toString())
            fixture(await { app.outputHandoff.told(receipt) }, "actual report words did not settle")
            assertEquals(expectedRetry, retryPieces())
            assertSame(resumed, opened)
            return
        }
        if (multipart) {
            val initialTask = requireNotNull(held)
            holdReport = "queued-unbound-answer"
            initialTask.setResult(1)
            fixture(await { held !== initialTask && total("queued-unbound-answer") == 1 }, "first actual report handoff did not block")
            val firstPacket = packets.filter { it.media == resumed.media && it.op == "send" }.map { JSONObject(it.body) }
                .single { it.optString("content").contains("queued-unbound-answer") }
            speakTestReport(firstPacket) { incoming("event", it) }
            settle()
            assertFalse("only the first of multiple pieces reached the Watch", app.outputHandoff.told(receipt))
            assertEquals(0, total("queued-second-"))
            val pending = app.live.javaClass.getDeclaredField("finalAppends").also { it.isAccessible = true }.get(app.live) as Map<*, *>
            fixture(await {
                pending[-owed.seq]?.let { it.javaClass.getDeclaredField("outputWitness").also { field -> field.isAccessible = true }.getBoolean(it) } == true
            }, "the actual first-piece speech was not witnessed")
            val expected = LiveWire.append("commentary", null, owed.text).map { JSONObject(it).getString("content") }
            assertTrue(expected.size >= 3)
            val key = LiveDebtKey(app.bodyScope()!!, a, VoiceOrigin.WATCH, "watch-node")
            val status = "Nothing was submitted. direct-multipart-next"
            assertTrue(app.live.follow.notice(key, "", "earlier-call", status, status))
            assertEquals(0, total("direct-multipart-next"))
            val firstTask = requireNotNull(held)
            holdReport = "queued-last"
            // Exercise actual Task success as the independent dispatch proof.
            withholdAck = "queued-last"
            firstTask.setResult(1)
            fixture(await { held !== firstTask && total("queued-last") == 1 }, "last actual report handoff did not block")
            assertFalse(app.outputHandoff.told(receipt))
            app.live.watchFocusPaused(app.live.callIdentity(), true)
            held!!.setResult(1)
            fixture(await { app.outputHandoff.told(receipt) }, "a later focus pause discarded the earlier witnessed speech")
            assertEquals(0, total("direct-multipart-next"))
            app.live.watchFocusPaused(app.live.callIdentity(), false)
            fixture(await(12_000) { total("direct-multipart-next") == 1 }, "remaining multipart body or next notice stalled")
            val actual = packets.filter { it.media == resumed.media && it.op == "send" }.map { JSONObject(it.body).optString("content") }.filter { it in expected }
            assertEquals(expected, actual)
            val next = packets.filter { it.media == resumed.media && it.op == "send" }.map { JSONObject(it.body) }
                .single { it.optString("content").contains("direct-multipart-next") }
            speakTestReport(next) { incoming("event", it) }
            assertTrue(await { app.live.follow.noticesFor(app.bodyScope(), VoiceOrigin.WATCH, "watch-node", app.live.callIdentity(), true).isEmpty() })
            assertNull(app.live.state.value.boundSessionId)
            assertSame(resumed, opened)
            return
        }
        if (ackBeforeHangup) {
            val answerTask = requireNotNull(held)
            holdReport = "queued-unbound-answer"
            answerTask.setResult(1)
            fixture(await { held !== answerTask && total("queued-unbound-answer") == 1 }, "actual report Task not held")
            val reportTask = requireNotNull(held)
            val report = packets.filter { it.media == resumed.media && it.op == "send" }.map { JSONObject(it.body) }
                .single { it.optString("content").contains("queued-unbound-answer") }
            assertFalse(reportTask.task.isComplete)
            assertFalse("the provider ACK alone cannot settle the result", app.outputHandoff.told(receipt))
            speakTestReport(report) { incoming("event", it) }
            fixture(await { app.outputHandoff.told(receipt, app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "watch-node")) },
                "exact ACK and matching speech must settle while MessageClient awaits")
            assertFalse(reportTask.task.isComplete)
            assertFalse(app.live.follow.noticesFor(app.bodyScope(), VoiceOrigin.WATCH, "watch-node", app.live.callIdentity(), true)
                .any { it.seq == owed.seq })
            app.live.end(kind = "hangup", confirmed = true)
            reportTask.setResult(1)
            fake.messagesHook = null; fake.reconciliationMessagesHook = null
            feed(a); settle()
            assertTrue(app.outputHandoff.told(receipt))
            assertEquals(1, total("queued-unbound-answer"))
            assertFalse("the spoken UID alone must not reopen Watch Live", app.live.active)
            assertSame(resumed, opened)
            fake.injectFinalRow(a, "direct-after-spoken-hangup", 1_800_000_001.0, "direct-after-spoken-uid")
            feed(a)
            fixture(await(20_000) { opened?.media != resumed.media }, "downstream canonical row did not reopen")
            val next = requireNotNull(opened)
            incoming("offer", WatchDirectSessionR42RoboTest.WATCH_OFFER)
            fixture(await { packets.any { it.media == next.media && it.op == "answer" } }, "downstream offer not answered")
            incoming("connected"); incoming("event", """{"type":"session.started","session":{"id":"synthetic-next"}}""")
            fixture(await(12_000) { app.live.state.value.boundSessionId == a && total("direct-after-spoken-hangup") == 1 },
                "downstream row did not reach the original session")
            val nextReport = packets.filter { it.media == next.media && it.op == "send" }.map { JSONObject(it.body) }
                .single { it.optString("content").contains("direct-after-spoken-hangup") }
            speakTestReport(nextReport) { incoming("event", it) }
            assertTrue(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), a, null, "direct-after-spoken-uid")) })
            assertEquals(1, total("queued-unbound-answer"))
            return
        }
        if (terminal) {
            fake.rows.getValue(a).archived = true
            fixture(await(12_000) { app.live.state.value.endReason == "resume_refused" }, "terminal rejection did not revoke unbound call")
        } else app.live.end(kind = "hangup", confirmed = true)
        held!!.trySetResult(1)
        fixture(await { queued.get() == 0 }, "revoked queue failed to drain")
        idle(7_000); settle()
        assertEquals(0, total("queued-unbound-answer"))
        assertFalse(app.outputHandoff.told(receipt))
        val lease = savedLease(a)
        val notices = lease.getJSONArray("notices")
        assertTrue((0 until notices.length()).any { notices.getJSONObject(it).getLong("seq") == owed.seq })
        val completions = lease.getJSONArray("completions")
        assertTrue((0 until completions.length()).any { completions.getJSONObject(it).let { c -> c.optString("uid") == "queued-unbound-uid" && c.optLong("notice") == owed.seq } })
        assertSame("a never-dispatched first offer must not spend a speech retry", resumed, opened)
        assertFalse(app.live.active)
        assertTrue("failed reopen retained the original notice", lease.optBoolean("refused"))
        assertEquals(0, lease.getJSONArray("silent_attempts").length())
        val seqs = packets.filter { it.media == resumed.media }.map { it.seq }
        assertEquals((1L..seqs.size.toLong()).toList(), seqs)
    }

    @Test fun unboundQueuedNoticeCannotDispatchAfterTerminalDestinationRefusal() = unboundQueuedNotice(true)
    @Test fun unboundQueuedNoticeHungUpBeforeDispatchUsesFailedReopenRetention() = unboundQueuedNotice(false)
    @Test fun unboundMultipartNoticeWaitsForActualWatchDispatchBeforeSettlement() = unboundQueuedNotice(false, multipart = true)
    @Test fun multipartExactReadWaitsBehindItsHeldPrefixOnActualWatchSender() =
        unboundQueuedNotice(false, multipart = true, retryRace = true)
    @Test fun exactWatchAckAndSpeechSettleBeforeHeldMessageTaskAndHangup() = unboundQueuedNotice(false, ackBeforeHangup = true)

    @Test fun queue_textAfterEnqueueBlocksActualWatchDispatch() = queuedReply(true)
    @Test fun queue_textThenLaterVoiceDoesNotResurrectOldUnsentReply() = queuedReply(true, true)
    @Test fun control_queuedVoiceReplyAndMuteStillDispatchInOrder() = queuedReply(false)
}
