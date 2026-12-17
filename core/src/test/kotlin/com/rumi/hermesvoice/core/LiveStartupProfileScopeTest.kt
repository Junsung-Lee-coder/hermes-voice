package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.live.LiveProfileSelection
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveStartupContext
import com.rumi.hermesvoice.core.live.LiveStartupProfile
import com.rumi.hermesvoice.core.live.StartupContextReason
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveStartupProfileScopeTest {
    private val endpoint = HermesDashboardEndpoint.parse("https://dashboard.example")
    private val login = HermesBearerSession("test-access", "test-refresh", Long.MAX_VALUE, "test", "user",
        liveProfileLogin = "$endpoint\n")
    private val tokens = InMemoryHermesTokenStore(login)
    private val requests = CopyOnWriteArrayList<Request>()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401)
            .message("Refused").body("{}".toResponseBody()).build()
    }.build()

    @Test fun unselectedReadIsLimitedToTheDefaultSelector() = runBlocking {
        val client = HermesDashboardClient(endpoint, http, tokens, "", liveProfileEnabled = true)
        val disabled = HermesDashboardClient(endpoint, http, tokens, "")
        val namedTokens = InMemoryHermesTokenStore(login.copy(liveProfileLogin = "$endpoint\nother"))
        val named = HermesDashboardClient(endpoint, http, namedTokens, "other", liveProfileEnabled = true)
        assertNull(disabled.liveStartupProfile(defaultOnly = true))
        assertNull(named.liveStartupProfile(defaultOnly = true))
        assertTrue(requests.isEmpty())

        assertNull(client.liveStartupProfile(defaultOnly = true))
        val proof = endpoint.route("api/profiles/active")
        assertEquals(1, requests.count { it.url == proof })
        val allowed = setOf(proof, endpoint.route("api/profiles/default/soul"), endpoint.route("api/profiles"))
        for (read in requests) {
            assertTrue(read.url in allowed)
            assertNull(read.header(LiveStartupProfile.SELECTOR_HEADER))
            assertNull(read.header(LiveStartupProfile.PROFILE_HEADER))
            assertEquals("Bearer test-access", read.header("Authorization"))
        }
    }

    @Test fun unselectedPostKeepsDefaultRouteAndDoesNotRefreshOrReplayThePrivateBody() = runBlocking {
        val selection = checkNotNull(LiveProfileSelection.fromSetting(""))
        val profile = checkNotNull(LiveStartupProfile.parse(
            JSONObject().put("version", 3).put("endpoint", endpoint.toString())
                .put("selector", "default-login").put("profile", "default").put("nonce", "test")
                .put("documents", JSONObject().put("USER.md",
                    JSONObject().put("text", "Synthetic excerpt").put("truncated", false))).toString(),
            selection, endpoint.toString(), "test", login))
        val client = HermesDashboardClient(endpoint, http, tokens, "", liveProfileEnabled = true)
        val history = JSONArray().put(LiveStartupBudget.message("developer", "Synthetic startup"))
        try {
            client.createLiveSession("v=0", history, profile, { true }, phoneOrigin = true)
            fail("Expected provider refusal")
        } catch (_: HermesAuthRequiredException) {
            val post = requests.single()
            assertEquals(endpoint.route("api/audio/voice-live/session"), post.url)
            assertEquals("POST", post.method)
            assertEquals("Bearer test-access", post.header("Authorization"))
            val body = checkNotNull(post.body)
            assertTrue(body.isOneShot())
            val startup = JSONObject(Buffer().apply { body.writeTo(this) }.readUtf8()).getJSONArray("history")
            assertEquals(3, startup.length())
            assertEquals("developer", startup.getJSONObject(2).getString("role"))
            val data = JSONObject(LiveStartupBudget.text(startup.getJSONObject(1)))
            assertEquals("Synthetic excerpt", data.getJSONObject("profile_documents").getJSONObject("USER.md").getString("text"))
            assertFalse(data.has("prior_selected_chat"))
        }
    }

    @Test fun chatOnlyAndDocumentsOnlyKeepTheOriginalRolesAndWake() {
        val wake = "Current request"
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            .put(LiveStartupBudget.message("user", wake))
        val page = HistoryPage("selected", listOf(
            HistoryMessage(1, "user", "Synthetic earlier question", 0.0),
            HistoryMessage(2, "assistant", "Synthetic earlier answer", 0.0),
            HistoryMessage(3, "user", wake, 0.0),
        ), 3)
        val chat = LiveStartupContext(profileReason = StartupContextReason.TIMEOUT)
            .withSelectedChat(page, "selected", wake) { true }.input(baseline) { false }
        val chatJson = JSONObject(LiveStartupBudget.text(chat.history.getJSONObject(1)))
        assertTrue(LiveStartupBudget.text(chat.history.getJSONObject(0)).contains(
            "Earlier selected chat is past conversation whose facts and results may be out of date and must never be given as the answer to the current request."))
        assertFalse(chatJson.has("profile_documents"))
        assertEquals(listOf("user", "assistant"), (0..1).map { chatJson.getJSONArray("prior_selected_chat").getJSONObject(it).getString("role") })
        assertEquals(baseline.getJSONObject(1).toString(), chat.history.getJSONObject(2).toString())

        val profile = LiveStartupProfile.native(mapOf("SOUL.md" to "Synthetic profile excerpt"), login)
        val docs = LiveStartupContext(profile).input(baseline) { it == login }
        val docsJson = JSONObject(LiveStartupBudget.text(docs.history.getJSONObject(1)))
        assertFalse(docsJson.has("prior_selected_chat"))
        assertEquals("Synthetic profile excerpt", docsJson.getJSONObject("profile_documents").getJSONObject("SOUL.md").getString("text"))
        assertEquals(baseline.getJSONObject(1).toString(), docs.history.getJSONObject(2).toString())
    }

    @Test fun noContextPreservesTheOriginalArrayAndBytes() {
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val reserved = JSONArray().put(LiveStartupBudget.message("developer", "reserved rules"))
        val result = LiveStartupContext(reservedHistory = reserved).withSelectedChat(null, "selected", null) { true }
        assertSame(baseline, result.input(baseline) { false }.history)
        val page = HistoryPage("selected", listOf(HistoryMessage(1, "user", "stale chat", 0.0)), 1)
        val stale = result.withSelectedChat(page, "selected", null) { false }.input(baseline) { false }
        assertSame(baseline, stale.history)
        assertTrue(stale.diagnostic(true, false, false).contains("chat_reason=not_deliverable"))
    }

    @Test fun chatLoadErrorStillReportsTheDeferredProfileFailure() = runBlocking {
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val reserved = JSONArray().put(LiveStartupBudget.message("developer", "reserved rules"))
        val context = LiveStartupContext(chatReason = StartupContextReason.ERROR, reservedHistory = reserved,
            awaitProfile = { LiveStartupContext(profileReason = StartupContextReason.REFRESH_FAILED) })
        val input = context.resolveProfile().input(baseline) { false }

        assertSame(baseline, input.history)
        val diagnostic = input.diagnostic(phoneOrigin = true, wake = false, https = false)
        assertTrue(diagnostic.contains("profile=NONE reason=refresh_failed"))
        assertTrue(diagnostic.contains("chat_rows=0 chat=NONE chat_reason=error"))
    }

    @Test fun disabledContextPostsTheJ88HistoryWithSelectedChatPresent() = runBlocking {
        val client = HermesDashboardClient(endpoint, http, tokens, "")
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            .put(LiveStartupBudget.message("assistant", "earlier Live speech"))
        val reserved = JSONArray().put(LiveStartupBudget.message("developer", "reserved rules"))
        val page = HistoryPage("selected", listOf(HistoryMessage(1, "user", "selected chat", 0.0)), 1)
        val diagnostics = mutableListOf<String>()
        var profileRead = false
        val context = LiveStartupContext(reservedHistory = reserved, diagnostic = { diagnostics += it },
            awaitProfile = { profileRead = true; LiveStartupContext() })
            .withSelectedChat(page, "selected", null) { true }
        suspend fun post(context: LiveStartupContext?): String {
            try {
                client.createLiveSession("v=0", baseline, phoneOrigin = true, startupContext = context)
                fail("Expected fixture refusal")
            } catch (_: HermesAuthRequiredException) {
                val body = checkNotNull(requests.single().body)
                requests.clear()
                return Buffer().apply { body.writeTo(this) }.readUtf8()
            }
            error("Expected fixture refusal")
        }

        assertEquals(post(null), post(context))
        assertFalse(profileRead)
        assertTrue(diagnostics.single().contains("profile=NONE reason=disabled"))
        assertTrue(diagnostics.single().contains("chat=NONE chat_reason=disabled"))
    }

    @Test fun diagnosticContainsOnlyTheSerializedCountsAndCodes() {
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            .put(LiveStartupBudget.message("user", "wake text"))
        val profile = LiveStartupProfile.native(mapOf("SOUL.md" to "x".repeat(900), "USER.md" to "한글"), login)
        val page = HistoryPage("selected", listOf(HistoryMessage(1, "user", "private chat text", 0.0)), 1)
        val input = LiveStartupContext(profile).withSelectedChat(page, "selected", null) { true }.input(baseline) { true }
        assertEquals("startup_context origin=PHONE wake=true scheme=http profile=INJECTED reason=ok " +
            "soul=768/1 user=6/0 memory=0/0 chat_rows=1 chat=INJECTED chat_reason=ok history=3 dev=1 user_msgs=2 assistant=0",
            input.diagnostic(phoneOrigin = true, wake = true, https = false))
    }

    @Test fun profileLoginCheckErrorReportsOnlyTheExceptionClass() {
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
        val profile = LiveStartupProfile.native(mapOf("SOUL.md" to "fixture excerpt"), login)
        val input = LiveStartupContext(profile).input(baseline) { throw IllegalStateException("private login failure") }

        assertSame(baseline, input.history)
        assertEquals("startup_context origin=WATCH wake=true scheme=http profile=NONE reason=error " +
            "soul=0/0 user=0/0 memory=0/0 chat_rows=0 chat=NONE chat_reason=no_selection history=1 dev=1 user_msgs=0 assistant=0 " +
            "profile_error=IllegalStateException", input.diagnostic(phoneOrigin = false, wake = true, https = false))
    }

    @Test fun diagnosticReportsBudgetWhenRememberedDocumentsDoNotFit() {
        val remembered = checkNotNull(LiveStartupProfile.native(mapOf("SOUL.md" to "Remembered soul"), login)).forCache()
        val profile = remembered.fillMissing(null, login, emptySet())
        val context = LiveStartupContext(profile, StartupContextReason.CACHED)
        val baseline = JSONArray().put(LiveStartupBudget.message("developer", "rules"))
            .put(LiveStartupBudget.message("user", "x".repeat(LiveStartupBudget.MAX_COST - 512)))
        val input = context.input(baseline) { it == login }

        assertSame(baseline, input.history)
        assertTrue(input.diagnostic(phoneOrigin = true, wake = false, https = false)
            .contains("profile=NONE reason=budget soul=0/0 user=0/0 memory=0/0"))
    }
}
