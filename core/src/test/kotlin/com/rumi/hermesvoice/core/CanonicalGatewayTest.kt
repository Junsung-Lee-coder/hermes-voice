package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.ArchivedFilter
import com.rumi.hermesvoice.core.net.GatewayConversationPort
import com.rumi.hermesvoice.core.net.GatewayEvent
import com.rumi.hermesvoice.core.net.GatewayRpc
import com.rumi.hermesvoice.core.net.GatewaySubscription
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.net.StoredSession
import com.rumi.hermesvoice.core.net.StoredSessionPage
import com.rumi.hermesvoice.core.voice.RecipientEvent
import com.rumi.hermesvoice.core.sessions.AppSessionRepository
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.HermesSessionsApi
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.sessions.OwnedSessionRegistry
import com.rumi.hermesvoice.core.sessions.RouterKind
import com.rumi.hermesvoice.core.voice.RoutingContract
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CanonicalGatewayTest {
    private class Gateway : GatewayRpc {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val events = Channel<GatewayEvent>(Channel.UNLIMITED)
        var refuseRename = false
        private var id = "router"
        private fun snapshot() = JSONObject().put("session_id", id).put("stored_session_id", id)
            .put("revision", 12).put("execution_generation", 0).put("last_sequence", 6).put("replay_epoch", "epoch")
            .put("info", JSONObject().put("lazy", true)
                .put("model", "users-model").put("provider", "users-provider").put("reasoning_effort", "high"))

        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            calls += method to params
            return when (method) {
                "session.create" -> {
                    id = if (params.getBoolean("hidden")) "router" else "conversation"
                    snapshot()
                }
                "session.resume" -> snapshot()
                "session.mutate" -> {
                    if (params.getString("operation") == "rename" && refuseRename) throw HermesRpcException(4001, "rename refused")
                    JSONObject().put("revision", 13)
                }
                "prompt.submit" -> {
                    events.trySend(GatewayEvent("message.complete", id, JSONObject().put("text", "other reply"), 7, "other", "epoch"))
                    events.trySend(GatewayEvent("message.start", id, JSONObject(), 8, "accepted", "epoch"))
                    events.trySend(GatewayEvent("message.complete", id, JSONObject().put("text", "own reply"), 9, "accepted", "epoch"))
                    JSONObject().put("status", "queued").put("admission_id", "accepted")
                        .put("ref", JSONObject().put("session_id", id))
                }
                else -> error("unexpected method: $method")
            }
        }

        override fun subscribe(sessionId: String) = GatewaySubscription(sessionId, events) {}
    }

    @Test fun routingFinalityUsesSuccessfulCommittedRowReceiptsAcrossAdmissions() = runBlocking {
        val rpc = object : GatewayRpc {
            override val replayEpoch = "epoch"
            override fun subscribe(sessionId: String): GatewaySubscription = error("no subscription")
            override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
                assertEquals("session.events.since", method)
                assertEquals("router", params.getString("session_id"))
                if (!params.has("replay_epoch")) return JSONObject().put("replay_epoch", "owner-epoch")
                    .put("snapshot_required", true).put("last_sequence", 1024)
                assertEquals("owner-epoch", params.getString("replay_epoch"))
                if (params.getLong("last_sequence") < 768) return JSONObject().put("replay_epoch", "owner-epoch")
                    .put("snapshot_required", true).put("last_sequence", 1024)
                fun event(status: String, row: Long, session: String = "router") = JSONObject()
                    .put("type", "message.complete").put("session_id", session).put("payload", JSONObject()
                        .put("status", status).put("persisted_turn", JSONObject().put("user_row_id", row - 1).put("final_assistant_row_id", row)))
                return JSONObject().put("replay_epoch", "owner-epoch").put("events", org.json.JSONArray()
                    .put(event("complete", 12)).put(event("error", 14)).put(event("complete", 16, "other")))
            }
        }
        assertEquals(mapOf(12L to 11L), GatewayConversationPort(null) { rpc }.routingFinalReceipts("router"))
    }

    @Test fun exactCreateAndRenameParamsWithFreshIdsAndBestEffortTitle() = runBlocking {
        val rpc = Gateway()
        val port = GatewayConversationPort("lab") { rpc }
        val router = port.create(AppSources.ROUTER, "Same title", "old seed", true)
        rpc.refuseRename = true
        val conversation = port.create(AppSources.CONVERSATION, "Same title", "old seed", false)
        assertEquals("router", router.storedSessionId)
        assertEquals("conversation", conversation.storedSessionId)
        val (createRouter, renameRouter, createChat, renameChat) = rpc.calls.map { it.second }
        assertEquals(listOf("session.create", "session.mutate", "session.create", "session.mutate"), rpc.calls.map { it.first })
        assertEquals(setOf("source", "hidden", "request_id", "profile", "toolsets"), createRouter.keySet())
        assertEquals("gui", createRouter.getString("source"))
        assertEquals(0, createRouter.getJSONArray("toolsets").length())
        assertTrue(createRouter.getBoolean("hidden"))
        assertEquals(setOf("source", "hidden", "request_id", "profile"), createChat.keySet())
        assertEquals("gui", createChat.getString("source"))
        assertFalse(createChat.getBoolean("hidden"))
        for ((rename, id) in listOf(renameRouter to "router", renameChat to "conversation")) {
            assertEquals(setOf("session_id", "request_id", "operation", "expected_revision", "payload"), rename.keySet())
            assertEquals(id, rename.getString("session_id"))
            assertEquals("rename", rename.getString("operation"))
            assertEquals(12, rename.getInt("expected_revision"))
            assertEquals("Same title", rename.getJSONObject("payload").getString("title"))
        }
        val ids = rpc.calls.map { it.second.getString("request_id") }
        assertTrue(ids.all { it.matches(Regex("[0-9a-f]{32}")) })
        assertEquals(4, ids.toSet().size)
    }

    @Test fun aCanonicalRouterIsSubmittedToOnTheRuntimeItHas() = runBlocking {
        val rpc = Gateway()
        val port = GatewayConversationPort(null) { rpc }
        val registry = OwnedSessionRegistry(InMemoryKeyValueStore()).apply {
            put(OwnedSession("router", OwnedRole.ROUTER, "Router", "", "", archived = false, createdAtMs = 1,
                contract = RoutingContract.VERSION, locallyCreated = true, routerKind = RouterKind.GUI))
        }
        assertEquals("router", AppSessionRepository(NoSessionsApi, port, registry).ensureRoutingSession().storedSessionId)
        assertTrue("choosing the router asks the gateway nothing: ${rpc.calls}", rpc.calls.isEmpty())
        port.submit("router", "question").release()
        assertEquals(listOf("session.resume", "prompt.submit"), rpc.calls.map { it.first }.filter { it != "session.events.since" })
        assertEquals(emptyList<String>(), rpc.calls.flatMap { it.second.keySet() }.filter { it in RUNTIME_KEYS })
    }

    private object NoSessionsApi : HermesSessionsApi {
        override suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int, offset: Int, excludeSources: List<String>): StoredSessionPage = error("unused")
        override suspend fun getSession(sessionId: String): StoredSession? = error("unused")
        override suspend fun getMessages(sessionId: String, limit: Int, offset: Int): HistoryPage = error("unused")
        override suspend fun setArchived(sessionId: String, archived: Boolean) = error("unused")
    }

    @Test fun canonicalQueuedReceiptBindsTheExactReplyBeforeTheCollectorStarts() = runBlocking {
        val rpc = Gateway()
        val port = GatewayConversationPort(null) { rpc }
        val turn = port.submit("router", "question")
        assertTrue(turn.attributable)
        assertEquals("accepted", turn.acceptance?.admissionId)
        val replies = mutableListOf<String>()
        try {
            turn.collect(1_000) { if (it is RecipientEvent.Complete) replies += it.text }
        } finally {
            turn.release()
        }
        assertEquals(listOf("own reply"), replies)
        assertTrue(rpc.calls.single { it.first == "prompt.submit" }.second.has("submission_id"))
    }

    @Test fun repositoryRequiresCreationCustodyForSharedCanonicalLabels() = runBlocking {
        CoreHarness().use { h ->
            h.fake.canonicalCreatedSources = true
            val repo = h.core.sessions
            val own = repo.createConversation("Mine", "mine", "")
            val router = repo.ensureRoutingSession()
            h.fake.addForeignRow("desktop-chat", "desktop")
            h.fake.addForeignRow("tool-session", "tool")
            h.fake.addForeignRow("legacy-chat", AppSources.CONVERSATION)
            assertEquals(setOf(own.storedSessionId, "legacy-chat"), repo.listConversations(false).map { it.stored.id }.toSet())
            assertEquals("desktop", repo.deliverableConversation(own.storedSessionId).stored.createdSource)
            assertNotNull(repo.routerHistory())
            h.registry.update(router.storedSessionId) { it.copy(locallyCreated = false) }
            assertTrue(runCatching { repo.routerHistory() }.exceptionOrNull() is SessionNotOwnedException)
            h.fake.setCreatedSource(router.storedSessionId, AppSources.ROUTER)
            assertTrue(runCatching { repo.routerHistory() }.exceptionOrNull() is SessionNotOwnedException)
            val continuation = h.fake.compress(own.storedSessionId)
            h.fake.setCreatedSource(continuation, "desktop")
            assertTrue(repo.listConversations(false).any { it.stored.id == continuation })
            assertEquals(continuation, h.registry.find(continuation)?.storedSessionId)
            repo.deliverableConversation(continuation)
            h.registry.update(continuation) { it.copy(locallyCreated = false) }
            assertTrue(runCatching { repo.deliverableConversation(continuation) }.exceptionOrNull() is SessionNotOwnedException)
            assertNull(h.registry.find("desktop-chat"))
            assertNull(h.registry.find("tool-session"))
        }
    }
}
