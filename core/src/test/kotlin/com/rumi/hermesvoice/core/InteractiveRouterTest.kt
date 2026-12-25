package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.sessions.*
import com.rumi.hermesvoice.core.voice.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InteractiveRouterTest {
    private fun CoreHarness.legacy(source: String = "tool"): String {
        val id = fake.addStoredSession(source, "original", true) { emptyList() }
        val old = OwnedSession(id, OwnedRole.ROUTER, "original", "", "", false, 1,
            contract = RoutingContract.VERSION, locallyCreated = source == "tool")
        store.commitString(OwnedSessionRegistry.KEY, JSONArray().put(old.toJson().apply { remove("router_kind"); put("model_spec", "gpt-5.6-luna|openai-codex|low") }).toString())
        return id
    }

    private fun CoreHarness.creates() = fake.rpcLog.toList().filter { it.getString("method") == "session.create" }
        .map { it.getJSONObject("params") }

    @Test fun bothOldLabelsMigrateOnceAndAlertBaselineMoves() = runBlocking {
        for (source in listOf("tool", AppSources.ROUTER)) CoreHarness().use { h ->
            h.fake.enforceTitles = true
            val old = h.legacy(source)
            val state = RoutingAlertState(h.store)
            assertTrue(state.accept("scope", 1, 1000))
            assertTrue(state.baseline("scope", old, 100, false))
            val repo = h.core.sessions
            val id = repo.ensureRoutingSession().storedSessionId
            assertNotEquals(old, id)
            assertEquals(1L, h.registry.writes)
            assertTrue(h.registry.find(old)!!.retired)
            assertEquals("original", h.fake.rows.getValue(old).title)
            assertEquals("Hermes Voice interactive router", h.fake.rows.getValue(id).title)
            assertEquals(id, repo.ensureRoutingSession().storedSessionId)
            val request = h.creates().single()
            assertEquals("gui", request.getString("source"))
            assertTrue(request.getBoolean("hidden"))
            assertEquals(0, request.getJSONArray("toolsets").length())
            assertTrue("the replacement gets Hermes's defaults: $request", request.keySet().none { it in RUNTIME_KEYS })
            assertEquals("desktop", h.fake.rows.getValue(id).createdSource)
            assertEquals(id, repo.activeRoutingSessionId())
            assertNull(state.cursor("scope", id))
            assertTrue(state.baseline("scope", id, 2, false))
            assertEquals(2L, state.cursor("scope", id)!!.through)
            assertTrue(runCatching { repo.routingAlertHistory(old, 10, 0) }.exceptionOrNull() is SessionNotOwnedException)
            repo.routingAlertHistory(id, 10, 0)
            h.fake.setCreatedSource(id, "tool")
            assertTrue(runCatching { repo.routingAlertHistory(id, 10, 0) }.exceptionOrNull() is SessionNotOwnedException)
            assertTrue(runCatching { repo.routerHistory() }.exceptionOrNull() is SessionNotOwnedException)
        }
    }

    @Test fun lostAckRetriesOnlyOnNextRequestAcrossRestart() = runBlocking {
        CoreHarness().use { h ->
            val old = h.legacy()
            h.fake.createBehavior = { "drop_after_create" }
            assertEquals(old, h.core.sessions.ensureRoutingSession().storedSessionId)
            val request = h.creates().single().getString("request_id")
            val committed = h.fake.rows.keys.single { it != old }
            h.stop()
            h.fake.createBehavior = { "ok" }
            val next = CoreHarness(h.fake, h.store)
            try {
                assertEquals(committed, next.core.sessions.ensureRoutingSession().storedSessionId)
                assertEquals(listOf(request, request), next.creates().map { it.getString("request_id") })
                assertEquals(2, h.fake.rows.size)
            } finally { next.stop() }
        }
    }

    @Test fun firstLostAckIsUnknownAndReusesItsReceipt() = runBlocking {
        CoreHarness().use { h ->
            h.fake.createBehavior = { "drop_after_create" }
            val error = runCatching { h.core.sessions.ensureRoutingSession() }.exceptionOrNull()
            assertEquals("router_create_unknown", (error as RouterCreateException).reason)
            assertNull(h.registry.router())
            val id = h.fake.rows.keys.single()
            h.fake.createBehavior = { "ok" }
            assertEquals(id, h.core.sessions.ensureRoutingSession().storedSessionId)
            assertEquals(2, h.creates().size)
            assertEquals(1, h.creates().map { it.getString("request_id") }.distinct().size)
        }
    }

    @Test fun failedOptionalCommitsLeaveOldRegistrationUsable() = runBlocking {
        val backing = InMemoryKeyValueStore()
        var failMarker = true
        var failRegistry = true
        val store = object : KeyValueStore by backing {
            override fun commitString(key: String, value: String): Boolean {
                backing.commitString(key, value) // cache can change even when persistence failed
                return when {
                    key.startsWith("router_gui_v1_") -> !failMarker
                    key == OwnedSessionRegistry.KEY && value.contains("\"retired\":true") -> !failRegistry
                    else -> true
                }
            }
        }
        CoreHarness(store = store).use { h ->
            val old = h.legacy()
            repeat(2) { assertEquals(old, h.core.sessions.ensureRoutingSession().storedSessionId) }
            assertTrue(h.creates().isEmpty())
            failMarker = false
            assertEquals(old, h.core.sessions.ensureRoutingSession().storedSessionId)
            assertEquals(old, h.core.sessions.activeRoutingSessionId())
            assertNotNull(h.core.sessions.routerHistory())
            failRegistry = false
            assertNotEquals(old, h.core.sessions.ensureRoutingSession().storedSessionId)
            assertEquals(1, h.creates().map { it.getString("request_id") }.distinct().size)
        }
    }

    @Test fun refusalStopsMigrationAndFirstUseFallsBackOnce() = runBlocking {
        for (existing in listOf(true, false)) CoreHarness().use { h ->
            h.fake.canonicalCreatedSources = true
            val old = if (existing) h.legacy() else null
            h.fake.createBehavior = { if (it.getString("source") == "gui") "permission_denied" else "ok" }
            val id = h.core.sessions.ensureRoutingSession().storedSessionId
            if (existing) assertEquals(old, id)
            repeat(2) { assertEquals(id, h.core.sessions.ensureRoutingSession().storedSessionId) }
            assertEquals(if (existing) listOf("gui") else listOf("gui", "tool"), h.creates().map { it.getString("source") })
            assertEquals("tool", h.fake.rows.getValue(id).createdSource)
            assertNotNull(h.core.sessions.routerHistory())
        }
    }

    @Test fun unknownCreateErrorsKeepTheGuiReceiptOnBothPaths() = runBlocking {
        for (behavior in listOf("runtime_draining", "rpc_error")) {
            for (existing in listOf(true, false)) CoreHarness().use { h ->
                val old = if (existing) h.legacy() else null
                h.fake.createBehavior = { behavior }
                val repo = h.core.sessions
                if (existing) assertEquals(old, repo.ensureRoutingSession().storedSessionId)
                else {
                    val error = runCatching { repo.ensureRoutingSession() }.exceptionOrNull()
                    assertEquals("router_create_refused", (error as RouterCreateException).reason)
                }
                assertEquals(old, h.registry.router()?.storedSessionId)
                val receipt = h.creates().single().getString("request_id")
                val committed = h.fake.rows.keys.singleOrNull { it != old }
                if (behavior == "runtime_draining") assertNotNull(committed)
                h.fake.createBehavior = { "ok" }
                val id = repo.ensureRoutingSession().storedSessionId
                if (committed != null) assertEquals(committed, id)
                assertNotEquals(old, id)
                assertEquals(listOf("gui", "gui"), h.creates().map { it.getString("source") })
                assertEquals(listOf(receipt, receipt), h.creates().map { it.getString("request_id") })
            }
        }
    }

    @Test fun unknownRouterKindFailsClosedWithoutReplacingTheRegistry() {
        val store = InMemoryKeyValueStore()
        val row = OwnedSession("r", OwnedRole.ROUTER, "", "", "", false, 1).toJson()
        for (kind in listOf("FUTURE", JSONObject.NULL)) {
            val raw = JSONArray().put(row.put("router_kind", kind)).toString()
            store.commitString(OwnedSessionRegistry.KEY, raw)
            val error = runCatching { OwnedSessionRegistry(store).all() }.exceptionOrNull()
            assertEquals("store_corrupt", (error as LocalStoreException).reason)
            assertEquals(raw, store.getString(OwnedSessionRegistry.KEY))
        }
    }

    @Test fun visibleRetiredDesktopRouterIsNeverAConversation() = runBlocking {
        CoreHarness().use { h ->
            val repo = h.core.sessions
            val id = repo.ensureRoutingSession().storedSessionId
            assertEquals("desktop", h.fake.rows.getValue(id).createdSource)
            h.registry.update(id) { it.copy(retired = true) }
            h.fake.addForeignRow(id, "desktop")
            assertTrue(repo.listConversations(false).isEmpty())
            assertNull(repo.activeConversation(id))
            assertTrue(runCatching { repo.deliverableConversation(id) }.exceptionOrNull() is SessionNotOwnedException)
            assertTrue(runCatching { repo.updateDestination(id, "alias", "") }.isFailure)
            assertTrue(runCatching { repo.guardedPort().submit(id, "send") }.isFailure)
            assertTrue(h.fake.prompts.isEmpty())
        }
    }

    private class BusyGateway(val outcome: String?, val status: String? = null) : GatewayRpc {
        val events = Channel<GatewayEvent>(Channel.UNLIMITED)
        val history = mutableListOf<HistoryMessage>()
        override fun subscribe(sessionId: String) = GatewaySubscription(sessionId, events) {}
        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            if (method == "session.resume") return JSONObject().put("session_id", "r").put("stored_session_id", "r")
                .put("revision", 1).put("execution_generation", 1).put("running", true)
                .put("last_sequence", 0).put("replay_epoch", "epoch")
            check(method == "prompt.submit")
            fun finish(seq: Long, admission: String, text: String, terminal: String? = null) {
                val payload = JSONObject().put("text", text).put("content", text).put("outcome", terminal)
                    .put("admission_id", admission)
                if (terminal != null) payload.put("status", status)
                events.trySend(GatewayEvent("message.complete", "r", payload, seq, admission, "epoch"))
                if (terminal == null) history += HistoryMessage(seq, "assistant", text, 1.0, finishReason = "stop")
            }
            finish(1, "running", """{"destination":"work","ack":"Sending","request":"foreign"}""")
            finish(2, "mine", if (outcome == null) "decision" else if (status != null) "partial" else "", outcome)
            history += HistoryMessage(3, "user", "foreign", 2.0)
            finish(4, "later", "progress report")
            return JSONObject().put("status", if (status == null) "queued" else "started").put("admission_id", "mine")
                .put("ref", JSONObject().put("session_id", "r"))
        }
    }

    private object SessionApi : HermesSessionsApi {
        override suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int, offset: Int, excludeSources: List<String>): StoredSessionPage = error("unused")
        override suspend fun getSession(sessionId: String) = StoredSession(sessionId, "gui", "", "", 1.0, 1.0, 0, false, "desktop")
        override suspend fun getMessages(sessionId: String, limit: Int, offset: Int): HistoryPage = error("unused")
        override suspend fun setArchived(sessionId: String, archived: Boolean) = error("unused")
    }

    private suspend fun BusyGateway.collectAs(role: OwnedRole): RecipientEvent.Complete {
        val registry = OwnedSessionRegistry(InMemoryKeyValueStore())
        registry.put(OwnedSession("r", role, "test", "test", "", false, 1,
            locallyCreated = true, routerKind = RouterKind.GUI))
        val repo = AppSessionRepository(SessionApi, GatewayConversationPort(null) { this }, registry)
        val turn = repo.guardedPort().submit("r", "request")
        val replies = mutableListOf<RecipientEvent.Complete>()
        try {
            turn.collect(1000) { if (it is RecipientEvent.Complete) replies += it }
        } finally { turn.release() }
        return replies.single()
    }

    private val destinations = DestinationAllowlist.create(listOf(DestinationEntry("work", "w")), "r")

    @Test fun interruptedRunningTurnsPreserveTheirCompletionForBothRoles() = runBlocking {
        for (role in listOf(OwnedRole.CONVERSATION, OwnedRole.ROUTER)) {
            val reply = BusyGateway("cancelled", "interrupted").collectAs(role)
            assertEquals(RecipientEvent.Complete("partial", "interrupted"), reply)
            if (role == OwnedRole.ROUTER)
                assertEquals(RoutingParseResult.Rejected("routing_turn_interrupted"),
                    RoutingContract.parse(reply.text, reply.status, destinations))
        }
    }

    @Test fun cancelledQueuedConversationKeepsItsEmptyCompletion() = runBlocking {
        assertEquals(RecipientEvent.Complete("", null), BusyGateway("cancelled").collectAs(OwnedRole.CONVERSATION))
    }

    @Test fun queuedBehindForeignTurnOnlyOwnDecisionAndLaterActualAlert() = runBlocking {
        for (outcome in listOf(null, "steered", "cancelled", "replaced")) {
            val rpc = BusyGateway(outcome)
            val reply = rpc.collectAs(OwnedRole.ROUTER)
            if (outcome == null) assertEquals(RecipientEvent.Complete("decision", null), reply)
            else {
                assertEquals(RecipientEvent.Complete("", null), reply)
                assertEquals(RoutingParseResult.Rejected("routing_reply_not_json"),
                    RoutingContract.parse(reply.text, reply.status, destinations))
            }
            assertEquals(listOf("progress report"), RoutingAlertCursor(2, true).scan(rpc.history)
                .filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.text })
        }
    }
}
