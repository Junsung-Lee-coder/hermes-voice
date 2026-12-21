package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.FakeHermesDashboard.Row
import com.rumi.hermesvoice.core.FakeHermesDashboard.Titles
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.sessions.*
import com.rumi.hermesvoice.core.voice.RoutingContract
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RouterTitleTest {
    private val base = "Hermes Voice interactive router"
    private val legacy = "Hermes Voice router"

    private class Owner : GatewayRpc, HermesSessionsApi {
        val rows = linkedMapOf<String, Row>()
        val calls = mutableListOf<String>()
        val writes = mutableListOf<Pair<String, String>>()
        val renameIds = mutableSetOf<String>()
        var unsupportedLookup = false
        var refuseGui = false
        var refuseRename = false
        var beforeRename: suspend (String) -> Unit = {}
        var onResume: () -> Unit = {}
        var registry = OwnedSessionRegistry(InMemoryKeyValueStore())
        fun repository() = AppSessionRepository(this, GatewayConversationPort("lab") { this }, registry, routerRuntime = null)
        fun add(title: String, source: String = "gui"): Row {
            val id = java.util.UUID.randomUUID().toString()
            return Row(id, source, title, false, true).also {
                it.createdSource = if (source == "gui") "desktop" else source
                it.startedAt += rows.size
                rows[id] = it
            }
        }

        override fun subscribe(sessionId: String) = GatewaySubscription(sessionId, Channel(Channel.UNLIMITED)) {}
        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            calls += method
            fun snapshot(id: String) = JSONObject().put("stored_session_id", id).put("session_id", "rt-$id")
                .put("revision", 3).put("execution_generation", 1).put("last_sequence", 0).put("replay_epoch", "epoch")
            return when (method) {
                "session.create" -> {
                    assertFalse(params.has("title"))
                    val source = params.getString("source")
                    if (refuseGui && source == "gui") throw HermesRpcException(5001, "refused", "permission_denied")
                    snapshot(add("", source).id)
                }
                "session.list" -> {
                    assertEquals("lab", params.getString("profile"))
                    if (unsupportedLookup) throw HermesRpcException(-32601, "unsupported")
                    Titles.list(rows.values, params) { "rt-$it" }
                }
                "session.mutate" -> {
                    val id = params.getString("session_id").removePrefix("rt-")
                    assertEquals("rt-$id", params.getString("session_id"))
                    assertTrue(renameIds.add(params.getString("request_id")))
                    val payload = params.getJSONObject("payload")
                    assertEquals(setOf("title"), payload.keySet())
                    assertEquals("rename", params.getString("operation"))
                    assertEquals(3, params.getInt("expected_revision"))
                    val title = payload.getString("title")
                    writes += id to title
                    beforeRename(title)
                    if (refuseRename || !Titles.rename(rows.values, rows.getValue(id), title))
                        throw HermesRpcException(-32603, "refused")
                    JSONObject().put("revision", 4)
                }
                "session.resume" -> {
                    onResume()
                    snapshot(params.getString("session_id"))
                }
                "prompt.submit" -> JSONObject().put("status", "started").put("admission_id", "own")
                    .put("ref", JSONObject().put("session_id", params.getString("session_id")))
                else -> error(method)
            }
        }

        override suspend fun getSession(sessionId: String) = rows[sessionId]?.let {
            StoredSession(it.id, it.source, it.title, "", it.startedAt, it.startedAt, it.messages.size, it.archived, it.createdSource)
        }
        override suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int, offset: Int,
                                          excludeSources: List<String>): StoredSessionPage = error("unexpected list")
        override suspend fun getMessages(sessionId: String, limit: Int, offset: Int): HistoryPage = error("unexpected history")
        override suspend fun setArchived(sessionId: String, archived: Boolean) = error("unexpected archive")
    }

    private suspend fun Owner.useRouter() {
        repository().guardedPort().submit(registry.router()!!.storedSessionId, "request").release()
    }

    @Test fun freshAndToolFallbackKeepDistinctTitles() = runBlocking {
        for (fallback in listOf(false, true)) {
            val owner = Owner().apply { refuseGui = fallback }
            val router = owner.repository().ensureRoutingSession()
            assertEquals(legacy, router.title)
            assertEquals(if (fallback) legacy else base, owner.rows.getValue(router.storedSessionId).title)
            val middle = if (fallback) "session.create" else "session.list"
            assertEquals(listOf("session.create", middle, "session.mutate"), owner.calls)
            owner.useRouter()
            assertEquals(1, owner.writes.size)
        }
    }

    @Test fun freedBaseDoesNotHideTheNewRouterBehindRetiredContinuations() = runBlocking {
        val owner = Owner()
        // The original base holder was pruned. Only #2 and the outgoing #3 remain.
        val second = owner.add("$base #2").id
        val third = owner.add("$base #3").id
        val outgoing = OwnedSession(third, OwnedRole.ROUTER, legacy, "", "", false, 3,
            contract = RoutingContract.VERSION - 1, locallyCreated = true, routerKind = RouterKind.GUI)
        owner.registry.put(outgoing.copy(storedSessionId = second, createdAtMs = 2, retired = true))
        owner.registry.put(outgoing)
        val fourth = owner.repository().ensureRoutingSession().storedSessionId
        assertEquals(listOf(fourth to "$base #4"), owner.writes)
        assertEquals("$base #2", owner.rows.getValue(second).title)
        assertEquals("$base #3", owner.rows.getValue(third).title)
        assertTrue(owner.registry.find(second)!!.retired)
        assertTrue(owner.registry.find(third)!!.retired)
        assertEquals(fourth, Titles.list(owner.rows.values, JSONObject().put("title", base))
            .getJSONArray("sessions").getJSONObject(0).getString("session_id"))
    }

    @Test fun invalidHeadOrExhaustedNumberLeavesRouterRegisteredWithoutRename() = runBlocking {
        for (suffix in listOf("other", Long.MAX_VALUE.toString())) {
            val owner = Owner()
            owner.add("$base #$suffix")
            val id = owner.repository().ensureRoutingSession().storedSessionId
            assertEquals(id, owner.registry.router()!!.storedSessionId)
            assertTrue(owner.writes.isEmpty())
        }
    }

    @Test fun currentRuntimeAtHeadAlreadyHasItsTitle() = runBlocking {
        val owner = Owner()
        val id = owner.add("$base #2").id
        val port = GatewayConversationPort("lab") { owner }
        assertTrue(port.nameInteractiveRouter(CreatedSession("rt-$id", id, revision = 3)))
        assertEquals(listOf("session.list"), owner.calls)
    }

    @Test fun unsupportedLookupAllowsOnlyOneBaseAttempt() = runBlocking {
        for (refused in listOf(false, true)) {
            val owner = Owner().apply { unsupportedLookup = true; refuseRename = refused }
            val id = owner.repository().ensureRoutingSession().storedSessionId
            assertEquals(listOf(id to base), owner.writes)
            assertEquals(if (refused) "" else base, owner.rows.getValue(id).title)
            assertEquals(if (refused) 2 else 1, owner.calls.count { it == "session.list" })
        }
    }

    @Test fun migrationPreservesLegacyMetadataAndHistory() = runBlocking {
        val owner = Owner()
        val old = owner.add(legacy, "tool")
        old.messages += JSONObject().put("content", "keep")
        fun snapshot() = listOf(old.title, old.source, old.createdSource, old.hidden, old.archived, old.messages.toString())
        val before = snapshot()
        owner.registry.put(OwnedSession(old.id, OwnedRole.ROUTER, legacy, "", "", false, 1,
            contract = RoutingContract.VERSION, locallyCreated = true))
        val repo = owner.repository()
        val id = repo.ensureRoutingSession().storedSessionId
        assertEquals(base, owner.rows.getValue(id).title)
        assertTrue(owner.registry.find(old.id)!!.retired)
        assertTrue(runCatching { repo.guardedPort().submit(old.id, "no") }.exceptionOrNull() is SessionNotOwnedException)
        assertEquals(listOf(id to base), owner.writes)
        assertEquals(before, snapshot())
    }

    @Test fun contractReplacementAndRegistryLossAdvanceLineage() = runBlocking {
        for (lost in listOf(true, false)) {
            val owner = Owner()
            val old = owner.repository().ensureRoutingSession().storedSessionId
            if (lost) owner.registry = OwnedSessionRegistry(InMemoryKeyValueStore())
            else owner.registry.update(old) { it.copy(contract = RoutingContract.VERSION - 1) }
            val second = owner.repository().ensureRoutingSession().storedSessionId
            assertEquals("$base #2", owner.rows.getValue(second).title)
            assertEquals(base, owner.rows.getValue(old).title)
            if (!lost) assertTrue(owner.registry.find(old)!!.retired)
            owner.registry = OwnedSessionRegistry(InMemoryKeyValueStore())
            val third = owner.repository().ensureRoutingSession().storedSessionId
            assertEquals("$base #3", owner.rows.getValue(third).title)
            assertEquals("$base #2", owner.rows.getValue(second).title)
            assertEquals(third, Titles.list(owner.rows.values, JSONObject().put("title", base))
                .getJSONArray("sessions").getJSONObject(0).getString("session_id"))
            owner.calls.clear()
            owner.useRouter()
            assertEquals(listOf("session.resume", "prompt.submit"), owner.calls)
        }
    }

    @Test fun newestIsNotNecessarilyHighestAndRacingCreateGetsOneMoreRetry() = runBlocking {
        val owner = Owner()
        owner.add(base)
        owner.add("$base #8")
        owner.add("$base #2")
        assertEquals("$base #9", Titles.next(owner.rows.values, base))
        owner.beforeRename = { if (it == "$base #9") owner.add(it) }
        val id = owner.repository().ensureRoutingSession().storedSessionId
        assertEquals(listOf("$base #9", "$base #10"), owner.writes.map { it.second })
        assertEquals("$base #10", owner.rows.getValue(id).title)
    }

    @Test fun refusalStillRegistersAndNextSubmitRepairsOnceAcrossRepositories() = runBlocking {
        val owner = Owner().apply { refuseRename = true }
        val id = owner.repository().ensureRoutingSession().storedSessionId
        assertEquals(id, owner.registry.router()!!.storedSessionId)
        assertEquals("", owner.rows.getValue(id).title)
        owner.refuseRename = false
        owner.useRouter()
        assertEquals(base, owner.rows.getValue(id).title)
        owner.rows.getValue(id).title = "unrelated"
        owner.useRouter()
        assertEquals(List(4) { id to base }, owner.writes)
    }

    @Test fun failedReplacementRenameRepairsUsingTheExistingSubmitResume() = runBlocking {
        val owner = Owner()
        val repo = owner.repository()
        val old = repo.ensureRoutingSession().storedSessionId
        owner.registry.update(old) { it.copy(contract = RoutingContract.VERSION - 1) }
        owner.refuseRename = true
        val id = repo.ensureRoutingSession().storedSessionId
        assertEquals("", owner.rows.getValue(id).title)
        assertEquals(List(3) { id to "$base #2" }, owner.writes.filter { it.first == id })
        owner.refuseRename = false
        repo.guardedPort().submit(id, "request").release()
        assertEquals("$base #2", owner.rows.getValue(id).title)
        assertEquals(1, owner.calls.count { it == "session.resume" })
        assertEquals(base, owner.rows.getValue(old).title)
    }

    @Test fun timeoutAndRetirementDuringResumeCannotWriteAgain() = runBlocking {
        for (retire in listOf(false, true)) {
            val owner = Owner()
            val id = owner.repository().ensureRoutingSession().storedSessionId
            owner.rows.getValue(id).title = "other"
            if (retire) owner.onResume = { owner.registry.update(id) { it.copy(retired = true) } }
            else owner.beforeRename = { delay(10_000) }
            owner.useRouter()
            if (!retire) owner.useRouter()
            assertEquals(if (retire) 1 else 2, owner.writes.size)
            assertEquals("other", owner.rows.getValue(id).title)
        }
    }
}
