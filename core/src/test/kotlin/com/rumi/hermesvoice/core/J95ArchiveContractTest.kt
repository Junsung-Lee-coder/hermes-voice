package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class J95ArchiveContractTest {
    private fun client(server: MockWebServer, profile: String = "fixture-profile") =
        HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/subpath").toString()),
            OkHttpClient(), InMemoryHermesTokenStore(HermesBearerSession("synthetic", "", null, "fixture", "fixture")), profile)

    private fun snapshot(revision: Int) = JSONObject().put("session_id", "fixture-session")
        .put("exists", true).put("runtime_revision", revision).put("runtime_generation", 4)

    private fun receipt(revision: Int, archived: Boolean) = JSONObject().put("ok", true)
        .put("session_id", "fixture-session").put("operation", "sidebar").put("revision", revision)
        .put("execution_generation", 4).put("archived", archived)

    private fun MockWebServer.answer(json: JSONObject, status: Int = 200) =
        enqueue(MockResponse().setResponseCode(status).setBody(json.toString()))

    @Test fun archiveAndRestoreReadFreshSnapshots() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            val ids = mutableSetOf<UUID>()
            for ((revision, archived) in listOf(17 to true, 18 to false)) {
                server.answer(snapshot(revision))
                server.answer(receipt(revision + 1, archived))
                client.setArchived("fixture-session", archived)
                val read = server.takeRequest()
                assertEquals("GET", read.method)
                assertEquals("/subpath/api/sessions/fixture-session/mutation-snapshot?profile=fixture-profile", read.path)
                assertEquals("Bearer synthetic", read.getHeader("Authorization"))
                val patch = server.takeRequest()
                assertEquals("PATCH", patch.method)
                assertEquals("/subpath/api/sessions/fixture-session", patch.path)
                val payload = JSONObject(patch.body.readUtf8())
                assertEquals("fixture-profile", payload.getString("profile"))
                assertEquals(revision, payload.getInt("expected_revision"))
                assertEquals(4, payload.getInt("expected_generation"))
                assertEquals(archived, payload.getBoolean("archived"))
                val id = UUID.fromString(payload.getString("request_id"))
                assertEquals(4, id.version())
                assertTrue(ids.add(id))
            }
        }
    }

    @Test fun invalidSnapshotNeverSendsPatch() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server, "")
            server.answer(snapshot(17).put("exists", false))
            assertTrue(runCatching { client.setArchived("fixture-session", true) }.exceptionOrNull() is HermesProtocolException)
            assertEquals(1, server.requestCount)
            assertEquals("/subpath/api/sessions/fixture-session/mutation-snapshot", server.takeRequest().path)
        }
    }

    @Test fun wrongReceiptAndConflictAreReported() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            server.answer(snapshot(17))
            server.answer(receipt(18, false))
            assertTrue(runCatching { client.setArchived("fixture-session", true) }.exceptionOrNull() is HermesProtocolException)
            server.answer(snapshot(18))
            server.answer(JSONObject().put("detail", "revision_conflict"), 409)
            val error = runCatching { client.setArchived("fixture-session", true) }.exceptionOrNull() as HermesHttpException
            assertEquals(409, error.status)
            assertEquals(4, server.requestCount)
        }
    }
}
