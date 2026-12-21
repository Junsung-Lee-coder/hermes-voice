package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.GatewayConversationPort
import com.rumi.hermesvoice.core.net.GatewayEvent
import com.rumi.hermesvoice.core.net.GatewayRpc
import com.rumi.hermesvoice.core.net.GatewaySubscription
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.net.ArchivedFilter
import com.rumi.hermesvoice.core.net.StoredSession
import com.rumi.hermesvoice.core.net.StoredSessionPage
import com.rumi.hermesvoice.core.sessions.*
import kotlinx.coroutines.withTimeout
import com.rumi.hermesvoice.core.voice.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProactiveRoutingAlertsTest {
    private fun user(id: Long, text: String) = HistoryMessage(id, "user", text, 0.0)
    private fun reply(id: Long, text: String, finish: String? = "stop") =
        HistoryMessage(id, "assistant", text, 0.0, finishReason = finish)

    @Test fun ownFramesAndStructuredDecisionsAreNeverActualMessages() {
        val list = DestinationAllowlist.create(emptyList(), null)
        val frames = listOf(
            RoutingContract.buildRoutingPrompt("voice", list),
            RoutingContract.buildTypedRoutingPrompt("ref", "typed", emptyList(), list),
            RoutingContract.buildLiveRoutingPrompt("ref", emptyList(), emptyList(), list, null)
        )
        val rows = frames.flatMapIndexed { i, prompt ->
            listOf(user(i * 2L + 1, prompt), reply(i * 2L + 2, "plain own response"))
        } + listOf(
            user(7, "foreign request"),
            reply(8, """{"destination":"work","request":"work","ack":"OK"}"""),
            reply(9, """{"action":"route","ref":"x","destination":"work","request":"work"}"""),
            reply(10, "```json\n{\"action\":\"create\",\"title\":\"Work\",\"alias\":\"work\",\"description\":\"work\",\"request\":\"work\"}\n```"),
            reply(11, """{"action":"clarify","question":"Which?"}"""),
            reply(12, """{"action":"no_work","ref":"x"}"""),
            reply(13, "Foreign actual message"),
            reply(14, "not yet", null),
            reply(15, "interrupted", "interrupted"),
            reply(16, "failed", "error"),
            reply(17, "   ")
        )
        val evaluated = RoutingAlertCursor(0, false).scan(rows)
        assertEquals(listOf(13L), evaluated.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
        assertEquals(3, evaluated.count { it.kind == RoutingAlertKind.OWN })
        assertEquals(5, evaluated.count { it.kind == RoutingAlertKind.STRUCTURED })
        assertEquals(4, evaluated.count { it.kind == RoutingAlertKind.USER })
    }

    @Test fun baselineAndDurableCursorExcludeOldAndRepeatedRows() {
        val store = InMemoryKeyValueStore()
        val state = RoutingAlertState(store)
        state.accept("scope", 100, 1000)
        assertTrue(state.active("scope", 101))
        assertFalse(state.active("another", 101))
        assertTrue(state.baseline("scope", "router", 10, false))
        val rows = listOf(reply(10, "old"), user(11, "foreign"), reply(12, "alert"))
        val entries = state.cursor("scope", "router")!!.scan(rows)
        assertEquals(listOf(12L), entries.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
        entries.forEach { assertTrue(state.advance("scope", "router", it.cursor)) }
        val restored = RoutingAlertState(store)
        assertTrue(restored.active("scope", 102))
        assertTrue(restored.cursor("scope", "router")!!.scan(rows).none { it.kind == RoutingAlertKind.ACTUAL })
        restored.accept("scope", 200, 1000)
        assertTrue(restored.cursor("scope", "router")!!.scan(rows).none { it.kind == RoutingAlertKind.ACTUAL })
        assertFalse(restored.active("scope", 1200))
        restored.clear()
        assertFalse(RoutingAlertState(store).active("scope", 201))
    }

    @Test fun nonfinalCanBecomeFinalButBaselineCannot() {
        val cursor = RoutingAlertCursor(10, false)
        val first = cursor.scan(listOf(reply(10, "old"), user(11, "foreign"), reply(12, "partial", null), reply(13, "new")))
        val next = first.last().cursor
        val completed = next.scan(listOf(reply(12, "finished"), reply(13, "new")))
        assertEquals(listOf(12L), completed.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
    }

    @Test fun deliveryModeUsesTypedFirstThenDestinationSettings() {
        assertEquals(ProactiveDeliveryMode.SILENT, proactiveDeliveryMode(true, true, true))
        assertEquals(ProactiveDeliveryMode.LIVE, proactiveDeliveryMode(false, true, false))
        assertEquals(ProactiveDeliveryMode.TTS, proactiveDeliveryMode(false, false, true))
        assertEquals(ProactiveDeliveryMode.NOTIFICATION, proactiveDeliveryMode(false, false, false))
    }

    @Test fun legacyStreamingWithoutTerminalIdentityPreservesBaseBehavior() = runBlocking {
        CoreHarness().use { h ->
            val router = h.core.sessions.ensureRoutingSession().storedSessionId
            h.fake.scripts[router] = { listOf(FakeHermesDashboard.complete("""{"ref":"ref","action":"no_work"}""")) }
            h.fake.beforeAdmission = {
                h.fake.injectRow(router, "user", "foreign")
                h.fake.pushLaterTurn(router, FakeHermesDashboard.complete("""{"ref":"ref","action":"clarify","question":"foreign"}"""))
            }
            val result = h.core.routeTyped("ref", "own", emptyList(), {})
            assertEquals(TypedRouteOutcome.Decided(RoutingDecision.Clarify("foreign")), result)
            assertEquals(1, h.fake.prompts.size)
        }
    }

    @Test fun rawRoutingProjectionRetainsTheOwnPromptAndNotificationWireRetainsText() {
        val prompt = RoutingContract.buildRoutingPrompt("own", DestinationAllowlist.create(emptyList(), null))
        val row = JSONObject().put("id", 1).put("role", "user").put("content", prompt).put("display_content", "own")
        val json = JSONObject().put("session_id", "router").put("messages", org.json.JSONArray().put(row))
        val page = com.rumi.hermesvoice.core.net.HistoryPage.parse(json, rawRouting = true)
        assertTrue(RoutingContract.isOwnPrompt(page.messages.single().text))
        assertEquals("own", com.rumi.hermesvoice.core.net.HistoryPage.parse(json).messages.single().text)
        val wire = com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage("alert", "a".repeat(64), "Actual", true)
        assertEquals(wire, com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage.decode(wire.encode()))
    }

    private class RoutingGateway(private val canonical: Boolean) : GatewayRpc {
        val events = Channel<GatewayEvent>(Channel.UNLIMITED)
        override fun subscribe(sessionId: String) = GatewaySubscription(sessionId, events) {}
        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject = when (method) {
            "session.resume" -> JSONObject().put("session_id", "router").apply {
                if (canonical) put("revision", 1).put("execution_generation", 1)
                    .put("last_sequence", 1).put("replay_epoch", "epoch")
            }
            "session.events.since" -> JSONObject().put("latest_seq", 1)
            "prompt.submit" -> {
                events.trySend(GatewayEvent("message.start", "router", JSONObject(), 2, "foreign", "epoch"))
                events.trySend(GatewayEvent("message.complete", "router", JSONObject().put("text", "foreign"), 3, "foreign", "epoch"))
                events.trySend(GatewayEvent("message.start", "router", JSONObject(), 4, "own", "epoch"))
                events.trySend(GatewayEvent("message.complete", "router", JSONObject().put("text", "own").put("persisted_turn", JSONObject().put("final_assistant_row_id", 12)), 5, "own", "epoch"))
                JSONObject().put("status", "queued").apply {
                    if (canonical) put("admission_id", "own").put("ref", JSONObject().put("session_id", "router"))
                }
            }
            else -> error("unexpected RPC")
        }
    }

    @Test fun observerCommitDoesNotDelayCanonicalCollectorAndExactReceiptIsVisibleInMemory() = runBlocking {
        val backing = InMemoryKeyValueStore()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val store = object : KeyValueStore by backing {
            override fun commitString(key: String, value: String): Boolean {
                if (key == "routing_receipts_v1") {
                    entered.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                return backing.commitString(key, value)
            }
        }
        val registry = OwnedSessionRegistry(store)
        registry.put(OwnedSession("router", OwnedRole.ROUTER, "router", "router", "", false, 0))
        val api = object : HermesSessionsApi {
            override suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int, offset: Int, excludeSources: List<String>): StoredSessionPage = error("unused")
            override suspend fun getSession(sessionId: String) = StoredSession(sessionId, AppSources.ROUTER, "router", "", 0.0, 0.0, 0, false, AppSources.ROUTER)
            override suspend fun getMessages(sessionId: String, limit: Int, offset: Int): HistoryPage = error("canonical collector must not read history")
            override suspend fun setArchived(sessionId: String, archived: Boolean) = error("unused")
        }
        val gateway = RoutingGateway(true)
        val repo = AppSessionRepository(api, GatewayConversationPort { gateway }, registry)
        try {
            val turn = withTimeout(2_000) { repo.guardedPort().submit("router", "own prompt") }
            try {
                withTimeout(2_000) {
                    turn.collect(1_000) { event ->
                        if (event is RecipientEvent.Complete) {
                            assertEquals("own", event.text)
                            assertEquals(setOf(12L), repo.ownRoutingRows("router", listOf(reply(12, "own"), reply(13, "own"))))
                            assertTrue(repo.ownRoutingRows("router", listOf(reply(13, "own"))).isEmpty())
                        }
                    }
                }
                assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            } finally { turn.release() }
        } finally { release.countDown() }
        Unit
    }

    @Test fun canonicalRoutingCollectsOnlyOwnAdmissionWhileLegacyQueueRefuses() = runBlocking {
        for (canonical in listOf(true, false)) {
            val gateway = RoutingGateway(canonical)
            val turn = GatewayConversationPort { gateway }.submit("router", "own prompt")
            val replies = mutableListOf<String>()
            try {
                val failure = runCatching { turn.collect(1000) { if (it is RecipientEvent.Complete) replies += it.text } }.exceptionOrNull()
                if (canonical) {
                    assertNull(failure)
                    assertEquals(listOf("own"), replies)
                } else {
                    assertTrue(failure is HermesQueuedAttributionException)
                    assertTrue(replies.isEmpty())
                }
            } finally { turn.release() }
        }
    }
}
