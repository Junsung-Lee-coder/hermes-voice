package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.*
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.settings.WatchSettings
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Test
import org.junit.Assert.*

class LiveContractTest {
    private val offer = "v=0\r\no=stock-offer\r\n"
    private val answer = "v=0\r\na=stock-answer\r\n"
    private fun session() = JSONObject().put("ok", true).put("engine", "gpt-live").put("greeting", "")
        .put("session", JSONObject().put("id", "rtc_123"))
        .put("transport", JSONObject().put("type", "webrtc").put("sdp", answer))

    private suspend fun exchange(phoneOrigin: Boolean, body: JSONObject, code: Int = 200): Result<LiveSessionAnswer> {
        val server = MockWebServer()
        server.start()
        try {
            val login = HermesBearerSession("synthetic-at", "synthetic-rt", null, "basic", "test")
            val tokens = InMemoryHermesTokenStore(login)
            val client = HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/").toString()), OkHttpClient(), tokens)
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString()))
            val history = JSONArray().put(LiveStartupBudget.message("user", "Check the time"))
            val result = runCatching { client.createLiveSession(offer, history, phoneOrigin = phoneOrigin) }
            assertEquals("phoneOrigin=$phoneOrigin", 1, server.requestCount)
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/audio/voice-live/session", request.path)
            assertEquals("Bearer synthetic-at", request.getHeader("Authorization"))
            val sent = JSONObject(request.body.readUtf8())
            assertEquals(setOf("sdp", "history"), sent.keySet())
            assertEquals(offer, sent.getString("sdp"))
            assertEquals(history.toString(), sent.getJSONArray("history").toString())
            assertEquals(login, tokens.load())
            return result
        } finally { server.shutdown() }
    }

    @Test fun stockSubscriptionAnswerOnBothCreationPaths() = runBlocking {
        for (phone in listOf(true, false)) {
            val created = exchange(phone, session().put("protocol", "frameless_bidi")).getOrThrow()
            assertEquals("rtc_123", created.id)
            assertEquals(answer, created.sdp)
            assertEquals(LiveDialect.FRAMELESS, created.dialect)
            assertNull(created.authFallback)
        }
    }

    @Test fun paidFallbackRetainsOnlyTheNoticeFactsAndDoesNotOverrideProtocol() = runBlocking {
        for (phone in listOf(true, false)) {
            val fallback = JSONObject().put("reason", "quota").put("status", 429).put("detail", "private vendor text")
                .put("from", "subscription").put("to", "api_key")
            val api = exchange(phone, session().put("auth_fallback", fallback)).getOrThrow()
            assertEquals(LiveDialect.PUBLIC, api.dialect)
            assertEquals(LiveAuthFallback(LiveAuthFallback.Destination.API_KEY, quota = true), api.authFallback)
            assertFalse(api.toString().contains("private vendor text"))

            fallback.put("reason", "refused").put("status", 403).put("to", "nous")
            val nous = exchange(phone, session().put("release_id", "rtc_123").put("auth_fallback", fallback)).getOrThrow()
            assertEquals(LiveDialect.PUBLIC, nous.dialect)
            assertEquals(LiveAuthFallback(LiveAuthFallback.Destination.NOUS, quota = false), nous.authFallback)
            val explicit = exchange(phone, session().put("protocol", "frameless_bidi")
                .put("auth_fallback", fallback.put("from", "api_key"))).getOrThrow()
            assertEquals(LiveDialect.FRAMELESS, explicit.dialect)
            assertEquals(LiveAuthFallback(LiveAuthFallback.Destination.NOUS, quota = false, fromApiKey = true), explicit.authFallback)
        }
    }

    @Test fun olderAndUnknownFallbacksDoNotInventABillingNotice() = runBlocking {
        for (value in listOf("subscription", true, JSONObject.NULL, JSONObject().put("to", "other"))) {
            val created = exchange(false, session().put("auth_fallback", value)).getOrThrow()
            assertEquals(LiveDialect.PUBLIC, created.dialect)
            assertNull(created.authFallback)
        }
    }

    @Test fun refusedSubscriptionFailsOnceWithoutRetryOrSignOut() = runBlocking {
        for (phone in listOf(true, false)) {
            val error = exchange(phone, JSONObject().put("detail", "private vendor refusal"), 502).exceptionOrNull()
            assertTrue(error is HermesHttpException)
            assertEquals(502, (error as HermesHttpException).status)
            assertFalse(error.message.orEmpty().contains("private vendor refusal"))
        }
    }

    @Test fun independentOriginMatrixRoundTripsAndStrictlyRejectsWrongTypes() {
        for (phone in listOf(false,true)) for (watch in listOf(false,true)) {
            val s = WatchSettings(phoneLiveEnabled=phone, watchLiveEnabled=watch)
            val restored = WatchSettings.fromJson(s.toJson())
            assertEquals(phone, restored.liveEnabled(VoiceOrigin.PHONE)); assertEquals(watch, restored.liveEnabled(VoiceOrigin.WATCH))
        }
        assertNull(WatchSettings.parse("{\"phone_live_enabled\":\"true\"}"))
        assertNull(WatchSettings.parse("{\"watch_live_enabled\":1}"))
        assertFalse(WatchSettings.fromJson("{}").phoneLiveEnabled); assertFalse(WatchSettings.fromJson("{}").watchLiveEnabled)
    }
    @Test fun liveSdpUsesExistingAuthenticatedHostBoundaryAndPreservesCrlf() = runBlocking {
        val server=MockWebServer(); server.start()
        try {
            val tokens=InMemoryHermesTokenStore(); tokens.save(HermesBearerSession("synthetic-at","synthetic-rt",null,"basic","test"))
            val counts = mutableListOf<LivePostHistoryCounts>()
            val client = HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/").toString()),
                OkHttpClient(), tokens, livePostHistoryCounts = { counts.add(it) })
            val history = JSONArray()
                .put(LiveStartupBudget.message("developer", "Synthetic prompt"))
                .put(LiveStartupBudget.message("user", "파란 사과"))
                .put(LiveStartupBudget.message("assistant", "황금 열쇠"))
                .put(LiveStartupBudget.message("assistant", "황금　열쇠"))
            val offer="v=0\r\no=synthetic\r\n"; val answer="v=0\r\na=synthetic\r\n"
            server.enqueue(MockResponse().setHeader("Content-Type","application/json").setBody(JSONObject().put("ok",true).put("session",JSONObject().put("id","p"))
                .put("transport",JSONObject().put("type","webrtc").put("sdp",answer)).toString()))
            val created = client.createLiveSession(offer, history)
            assertEquals("p", created.id)
            assertEquals(answer, created.sdp)
            assertEquals(com.rumi.hermesvoice.core.live.LiveDialect.FRAMELESS, created.dialect)
            val request=server.takeRequest()
            assertEquals("/api/audio/voice-live/session", request.requestUrl!!.encodedPath)
            assertEquals("Bearer synthetic-at",request.getHeader("Authorization"))
            val j=JSONObject(request.body.readUtf8()); assertEquals(offer,j.getString("sdp"))
            assertEquals(setOf("sdp","history"),j.keySet())
            assertEquals(history.toString(), j.getJSONArray("history").toString())
            assertEquals(listOf(LivePostHistoryCounts(1, 1, 2, 1)), counts)
        } finally { server.shutdown() }
    }
    @Test fun noAuthOrMalformedAnswerDoesNotInventAConnectionOrRetry() = runBlocking {
        val server=MockWebServer(); server.start()
        try {
            val tokens=InMemoryHermesTokenStore()
            val client=HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/").toString()),OkHttpClient(),tokens)
            try { client.createLiveSession("v=0\r\n"); fail("auth required") } catch (_: HermesAuthRequiredException) { }
            assertEquals(0,server.requestCount)
            tokens.save(HermesBearerSession("a","r",null,"basic","test"))
            server.enqueue(MockResponse().setBody("{\"ok\":true}"))
            try { client.createLiveSession("v=0\r\n"); fail("invalid answer") } catch (_: HermesProtocolException) { }
            assertEquals(1,server.requestCount)
        } finally { server.shutdown() }
    }
}
