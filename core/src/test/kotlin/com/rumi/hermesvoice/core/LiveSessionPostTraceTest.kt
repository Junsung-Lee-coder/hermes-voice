package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveStartupContext
import com.rumi.hermesvoice.core.live.StartupContextReason
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import com.rumi.hermesvoice.core.net.LiveSessionPostTrace
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveSessionPostTraceTest {
    @Test fun automaticPhonePostReportsDisconnectAndNeverReplaysTheRequest() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val tokens = InMemoryHermesTokenStore(HermesBearerSession("private-token", "private-refresh", null, "test", "test"))
            val client = HermesDashboardClient(HermesDashboardEndpoint.parse(server.url("/").toString()), OkHttpClient(), tokens)
            val history = JSONArray().put(LiveStartupBudget.message("developer", "private-catalogue"))
            val offer = "v=0\r\no=private-sdp\r\n"
            val traces = mutableListOf<String>()
            val context = LiveStartupContext(profileReason = StartupContextReason.AUTOMATIC,
                chatReason = StartupContextReason.AUTOMATIC, wireDiagnostic = { traces += it })
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val failure = runCatching { client.createLiveSession(offer, history, phoneOrigin = true, startupContext = context) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(1, server.requestCount)
            val request = server.takeRequest()
            val json = JSONObject(request.body.readUtf8())
            assertEquals(offer, json.getString("sdp"))
            assertEquals(history.toString(), json.getJSONArray("history").toString())
            assertEquals(setOf("sdp", "history"), json.keySet())
            assertEquals("Bearer private-token", request.getHeader("Authorization"))
            assertEquals("no-store", request.getHeader("Cache-Control"))
            assertEquals("live_session_post body_bytes=1k sdp_bytes=1k history_bytes=1k sdp_crlf=true " +
                "sdp=true history=true engine=false profile_query=false authorized=true one_shot=true connection=new " +
                "headers_sent=true body_sent=true status=none", traces.single())
        } finally { server.shutdown() }
    }

    @Test fun recordsOnlyFixedLabelsAndDistinguishesNoResponseFromHttpRefusal() {
        val body = JSONObject().put("sdp", "PRIVATE-SDP\r\n").put("history", JSONArray().put("PRIVATE-HISTORY"))
        val request = Request.Builder().url("http://private.example/api/audio/voice-live/session?profile=PRIVATE")
            .header("Authorization", "Bearer PRIVATE").post(body.toString().toRequestBody()).build()
        val trace = LiveSessionPostTrace(body, request)
        val call = OkHttpClient().newCall(request)
        val prefix = "live_session_post body_bytes=1k sdp_bytes=1k history_bytes=1k sdp_crlf=true " +
            "sdp=true history=true engine=false profile_query=true authorized=true one_shot=false connection=none "
        assertEquals(prefix + "headers_sent=false body_sent=false status=none", trace.record())
        trace.requestHeadersEnd(call, request)
        trace.requestBodyEnd(call, request.body!!.contentLength())
        assertEquals(prefix + "headers_sent=true body_sent=true status=none", trace.record())
        trace.status = 502
        assertEquals(prefix + "headers_sent=true body_sent=true status=502", trace.record())
    }
}
