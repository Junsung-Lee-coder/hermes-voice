package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.RoutingScenario.Companion.CREATE
import com.rumi.hermesvoice.core.RoutingScenario.Companion.ROUTE
import com.rumi.hermesvoice.core.RoutingScenario.Companion.WORDS
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.sessions.*
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.core.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class RoutingGatewayProgressTest {
    private class Rpc(val canonical: Boolean) : GatewayRpc {
        val channels = mutableListOf<Channel<GatewayEvent>>()
        override val replayEpoch = "epoch"
        var sent = 0
        override fun subscribe(sessionId: String) =
            GatewaySubscription(sessionId, Channel<GatewayEvent>(Channel.UNLIMITED).also { channels += it }) {}
        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long) = when (method) {
            "session.resume" -> JSONObject().put("session_id", "r").put("stored_session_id", "r").apply {
                if (canonical) put("revision", 1).put("execution_generation", 0).put("replay_epoch", replayEpoch).put("last_sequence", 0)
            }
            "session.events.since" -> JSONObject().put("latest_seq", 0).put("events", JSONArray()).put("epoch", replayEpoch)
            "prompt.submit" -> JSONObject().put("user_row_id", 41).apply {
                sent++
                if (canonical) put("status", "started").put("admission_id", "own").put("ref", JSONObject().put("session_id", "r"))
                else put("status", "streaming")
            }
            else -> error(method)
        }
    }

    @Test fun onlyOwnStartAndDeltasCountAcrossReplayedAndOverlappingUtf16Offsets() = runBlocking {
        for (canonical in listOf(true, false)) {
            val rpc = Rpc(canonical)
            val port = GatewayConversationPort(null) { rpc }
            val previous = if (!canonical) port.submit("r", "first") else null
            val turn = port.submit("r", "request")
            val progress = checkNotNull(turn.watchProgress())
            assertEquals(41L, progress.value.userRowId)
            val collection = async(start = CoroutineStart.UNDISPATCHED) { turn.collect(2_000) {} }
            var seq = 0L
            fun emit(type: String, payload: JSONObject = JSONObject(), admission: String = "own") {
                rpc.channels.last().trySend(GatewayEvent("message.$type", "r", payload, ++seq, if (canonical) admission else null, "epoch"))
            }
            fun chunk(text: String, offset: Int, segment: Int = 0) = JSONObject().put("text", text).put("segment", segment).put("offset", offset)
            emit("start", admission = "foreign")
            emit("delta", chunk("not mine", 0), "foreign")
            emit("complete", admission = "foreign")
            emit("delta", chunk("before own start", 0))
            yield()
            assertFalse(progress.value.started)
            assertEquals("", progress.value.text)
            emit("start")
            yield()
            assertTrue(progress.value.started)
            assertNull(progress.value.lastDeltaMs)
            if (canonical) emit("delta", chunk("other", 0), "foreign")
            emit("delta", chunk("A🎙", 0))
            emit("delta", chunk("A🎙", 0))
            emit("delta", chunk("🎙B", 1))
            emit("delta", chunk("C", 4))
            emit("delta", chunk("D", 0, 1))
            emit("delta", chunk("A🎙B", 0))
            emit("delta", JSONObject().put("text", "!"))
            emit("complete")
            collection.await()
            assertEquals("A🎙BCD!", progress.value.text)
            assertNotNull(progress.value.lastDeltaMs)
            turn.release()
            previous?.release()
        }
    }

    @Test fun failedConnectionWarmupDoesNotSubmitAndRealSubmitReconnects() = runBlocking {
        val rpc = Rpc(true)
        var calls = 0
        val port = GatewayConversationPort(null) { if (++calls == 1) throw IOException() else rpc }
        port.prepareConnection()
        assertEquals(0, rpc.sent)
        port.submit("r", "words").release()
        assertEquals(2, calls)
        assertEquals(1, rpc.sent)
    }

    /** Real composition and guarded reads, with no sockets. */
    private class CoreFixture(val f: RoutingScenario) : HermesSessionsApi {
        val store = InMemoryKeyValueStore()
        val router = RoutingScenario.ROUTER
        val dest = RoutingScenario.DEST
        var revoked = false
        var revokeDestination = false
        var listing: suspend () -> Unit = {}
        val registry = OwnedSessionRegistry(store).apply {
            put(OwnedSession(router, OwnedRole.ROUTER, "Router", "", "", false, 1, contract = RoutingContract.VERSION,
                locallyCreated = true, routerKind = RouterKind.GUI))
            put(OwnedSession(dest, OwnedRole.CONVERSATION, "Work", "work", "", false, 1, locallyCreated = true))
        }
        private val port = object : HermesConversationPort by f {
            override suspend fun create(source: String, title: String, seedInstruction: String, hidden: Boolean): CreatedSession {
                f.events += "session.create"
                return CreatedSession("runtime", RoutingScenario.CREATED)
            }
        }
        fun open() =
            HermesVoiceCore(f, this, port, OwnedSessionRegistry(store), AppSettings(store), f,
                onConversationCreated = { f.events += "announced" })
        val core = open()
        override suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int, offset: Int, excludeSources: List<String>): StoredSessionPage {
            listing()
            return StoredSessionPage(listOf(getSession(dest)), 1)
        }
        override suspend fun getSession(sessionId: String) = StoredSession(sessionId, "gui", "Work", "", 1.0, 1.0, 0, false,
            if ((revoked && sessionId == router) || (revokeDestination && sessionId == dest)) "foreign" else "desktop")
        override suspend fun getMessages(sessionId: String, limit: Int, offset: Int): HistoryPage = error("must use raw routing history")
        override suspend fun getRoutingMessages(sessionId: String, limit: Int, offset: Int, beforeCursor: String?): HistoryPage {
            check(limit <= 20 && offset == 0 && beforeCursor == null)
            return f.page(sessionId)
        }
        override suspend fun setArchived(sessionId: String, archived: Boolean) = error("unused")
    }

    @Test fun repeatedPromptWithoutReceiptCannotUseThePreviousAssistantRow() = runBlocking {
        val f = RoutingScenario().apply {
            submitReceipt = false
            postMs = 0
            delta = null
            // Complete before the first probe, without a final row id. The cold page ends at 10.
            initialRows = listOf(HistoryMessage(10, "assistant", "older", 0.0))
            sttMs = 150
            completion = RecipientEvent.Complete(ROUTE, "complete")
        }
        val fixture = CoreFixture(f)
        fixture.registry.put(OwnedSession("other_session", OwnedRole.CONVERSATION, "Other", "other", "", false, 2, locallyCreated = true))
        val engine = fixture.core.orchestrator
        val first = VoiceTurnRequest("first", VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav", f.request().sink)
        assertTrue(engine.run(first) is VoiceTurnOutcome.Completed)
        f.postMs = 200
        f.delta = ROUTE
        f.rows = { (u, a) -> listOf(u.copy(rowId = 11), a.copy(rowId = 12)) }
        f.completion = RecipientEvent.Complete(ROUTE.replace("work", "other"), "complete", 14, "new")
        assertTrue(engine.run(f.request("second")) is VoiceTurnOutcome.Completed)
        assertEquals(f.prompts.first(), f.prompts.last())
        assertEquals(f.events.toString(), listOf(fixture.dest, "other_session"), f.destinations.map { it.first })
        assertTrue(f.events.indexOf("real1") in 0 until f.events.lastIndexOf("ack"))
    }

    @Test fun ownedRouterErrorEndsRoutingAndReleasesTheLockImmediately() = runBlocking {
        val f = RoutingScenario().apply {
            collectError = HermesTurnFailedException("router failed")
            ack = { awaitEvent("real0") }
        }
        val result = withTimeout(2_000) { f.engine().run(f.request()) }
        assertEquals("events=${f.events} locked=${f.lock.isLocked}",
            VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, "router failed"), result)
        assertFalse(f.lock.isLocked)
        assertEquals(1, f.releases.get())
        assertTrue(f.destinations.isEmpty() && "ack" !in f.events)
    }

    @Test fun rejectedCreateCannotBeRecoveredAsAnAuthorizedCreationAfterRestart() = runBlocking {
        val f = RoutingScenario(CREATE).apply {
            completion = RecipientEvent.Complete(CREATE, "error")
            postMs = 300
            ack = { awaitEvent("release0") }
        }
        val fixture = CoreFixture(f)
        val rejected = VoiceTurnOutcome.RoutingRejected(WORDS, "routing_turn_error")
        assertEquals(rejected, fixture.core.orchestrator.run(f.request()))
        val record = TurnCreateJournal(fixture.store).find("voice")
        val replay = fixture.open().orchestrator.run(f.request())
        assertNull("replay=$replay events=${f.events} destinations=${f.destinations}", record)
        assertNull(fixture.registry.find(RoutingScenario.CREATED))
        assertEquals(rejected, replay)
        assertTrue(f.events.none { it in listOf("session.create", "announced", "routed", "ack", "destination") })
        assertFalse(VoiceTurnStage.CREATING in f.stages)
        assertEquals(2, f.prompts.size)
    }

    private suspend fun checkCompletion(text: String, status: String?) {
        val f = RoutingScenario().apply {
            completion = RecipientEvent.Complete(text, status, 12, "reply")
            ack = { awaitEvent("release0") }
        }
        val result = CoreFixture(f).core.orchestrator.run(f.request())
        assertTrue("$result ${f.events}", result is VoiceTurnOutcome.Completed)
        assertEquals(1, f.destinations.size)
        assertTrue(f.events.indexOf("real0") in 0 until f.events.indexOf("ack"))
    }

    @Test fun streamWhitespaceDoesNotVetoAnAcceptedRoute() = runBlocking { checkCompletion("  $ROUTE\n", "complete") }
    @Test fun omittedStreamStatusDoesNotVetoAnAcceptedRoute() = runBlocking { checkCompletion(ROUTE, null) }

    @Test fun watchRecordingStaysLocalWhenListingRevokesTheSelectedDestination() = runBlocking {
        val f = RoutingScenario()
        val fixture = CoreFixture(f).apply {
            listing = { delay(50); revokeDestination = true }
        }
        val request = VoiceTurnRequest("direct", VoiceOrigin.WATCH, TestAudio.speechWav(), "audio/wav",
            f.request().sink, routing = TurnRouting.Direct(fixture.dest))
        assertEquals(VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, TurnRouting.TARGET_UNAVAILABLE),
            fixture.core.orchestrator.run(request))
        assertEquals(f.events.toString(), 0, f.attempts.get())
        assertTrue(f.recovery.isEmpty() && f.prompts.isEmpty() && f.destinations.isEmpty())
    }

    @Test fun liveAndTypedShareTheLockUntilVoiceCollectionFinishes() = runBlocking {
        for (live in listOf(true, false)) {
            val gate = CompletableDeferred<Unit>()
            val f = RoutingScenario().apply { completionGate = gate; postMs = 40 }
            val core = CoreFixture(f).core
            val first = async { core.orchestrator.run(f.request()) }
            f.awaitEvent("collect0")
            val nextGate = CompletableDeferred<Unit>()
            f.completionGate = nextGate
            val other = async {
                if (live) core.routeLive("ref", emptyList(), emptyList(), null, 2_000)
                else core.routeTyped("ref", "typed", emptyList(), {}, 2_000)
            }
            delay(50)
            assertEquals(1, f.prompts.size)
            assertFalse(first.isCompleted)
            assertFalse("ack" in f.events)
            gate.complete(Unit)
            assertTrue(first.await() is VoiceTurnOutcome.Completed)
            f.awaitEvent("collect1")
            delay(75)
            assertFalse(other.isCompleted)
            assertEquals(0, f.probes.get())
            nextGate.complete(Unit)
            other.await()
            assertTrue(f.events.indexOf("release0") < f.events.indexOf("router1"))
            f.submitReceipt = false
            f.completionGate = null
            assertTrue(core.orchestrator.run(f.request("again")) is VoiceTurnOutcome.Completed)
            assertTrue(f.events.indexOf("real2") in 0 until f.events.lastIndexOf("ack"))
            assertEquals(0, f.probes.get())
            assertEquals(2, f.destinations.size)
            assertEquals(2, f.warmed.get())
        }
    }

    @Test fun sourceChangeDuringRawReadStillRejectsRoutingHistory() = runBlocking {
        val f = RoutingScenario()
        val fixture = CoreFixture(f)
        f.probe = { fixture.revoked = true }
        f.prompts += "prior"
        val result = runCatching { fixture.core.sessions.routingAlertHistory(fixture.router, 16, 0) }
        assertTrue(result.exceptionOrNull() is SessionNotOwnedException)
        assertEquals(1, f.probes.get())
    }
}
