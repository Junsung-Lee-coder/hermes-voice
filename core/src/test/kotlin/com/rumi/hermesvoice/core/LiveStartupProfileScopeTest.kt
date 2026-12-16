package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.live.LiveProfileSelection
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveStartupProfile
import com.rumi.hermesvoice.core.net.HermesDashboardClient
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
    private val requests = mutableListOf<Request>()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401)
            .message("Refused").body("{}".toResponseBody()).build()
    }.build()

    @Test fun unselectedReadUsesOnlyTheCurrentDefaultHttpsLogin() = runBlocking {
        val client = HermesDashboardClient(endpoint, http, tokens, "", liveProfileEnabled = true)
        val disabled = HermesDashboardClient(endpoint, http, tokens, "")
        val namedTokens = InMemoryHermesTokenStore(login.copy(liveProfileLogin = "$endpoint\nother"))
        val named = HermesDashboardClient(endpoint, http, namedTokens, "other", liveProfileEnabled = true)
        assertNull(disabled.liveStartupProfile(defaultOnly = true))
        assertNull(named.liveStartupProfile(defaultOnly = true))
        assertTrue(requests.isEmpty())

        assertNull(client.liveStartupProfile(defaultOnly = true))
        val read = requests.single()
        assertEquals(endpoint.route("api/profiles/active"), read.url)
        assertNull(read.header(LiveStartupProfile.SELECTOR_HEADER))
        assertNull(read.header(LiveStartupProfile.PROFILE_HEADER))
        assertEquals("Bearer test-access", read.header("Authorization"))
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
            client.createLiveSession("v=0", history, profile) { true }
            fail("Expected provider refusal")
        } catch (_: HermesHttpException) {
            val post = requests.single()
            assertEquals(endpoint.route("api/audio/voice-live/session"), post.url)
            assertEquals("POST", post.method)
            assertEquals("Bearer test-access", post.header("Authorization"))
            val body = checkNotNull(post.body)
            assertTrue(body.isOneShot())
            val startup = JSONObject(Buffer().apply { body.writeTo(this) }.readUtf8()).getJSONArray("history")
            assertEquals(2, startup.length())
            val data = JSONObject(LiveStartupBudget.text(startup.getJSONObject(1)))
            assertEquals("Synthetic excerpt", data.getJSONObject("profile_documents").getJSONObject("USER.md").getString("text"))
            assertFalse(data.has("prior_selected_chat"))
        }
    }
}
