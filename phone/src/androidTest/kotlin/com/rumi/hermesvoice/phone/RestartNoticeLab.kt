package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.*
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.InMemoryHermesTokenStore
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.sessions.OwnedSessionRegistry
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.VoiceOutcomeText
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*

/** A synthetic dashboard on this device's loopback. Its gateway socket is refused with 4513, or takes one call and then drops. */
internal class RestartingDashboard(private val conversation: String) : AutoCloseable {
    @Volatile var refusing = true
    val refused = AtomicInteger()
    val calls: MutableList<JSONObject> = CopyOnWriteArrayList()
    private val server = MockWebServer()
    val url: String

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl!!.encodedPath) {
                "/api/auth/ws-ticket" -> json(JSONObject().put("ticket", "lab-ticket").put("ttl_seconds", 30))
                "/api/sessions" -> json(JSONObject().put("sessions", JSONArray().put(row())).put("total", 1).put("limit", 20).put("offset", 0))
                "/api/sessions/$conversation" -> json(row())
                // The spoken acknowledgement comes before the delivery, and the dashboard's speech works without the gateway.
                "/api/audio/speak" -> json(JSONObject().put("ok", true).put("mime_type", "audio/wav").put("data_url", "data:audio/wav;base64,UklGRg=="))
                "/api/ws" -> MockResponse().withWebSocketUpgrade(Gateway())
                else -> MockResponse().setResponseCode(404)
            }
        }
        // Not "localhost": on Android that name can be the IPv6 loopback, which the address below does not reach.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        url = "http://127.0.0.1:${server.port}"
    }

    private fun json(body: JSONObject) = MockResponse().setHeader("Content-Type", "application/json").setBody(body.toString())
    private fun row() = JSONObject().put("id", conversation).put("source", "recorder-phone").put("created_source", "recorder-phone").put("title", "Work")
        .put("archived", false).put("started_at", 1_700_000_000.0).put("last_active", 1_700_000_100.0).put("message_count", 0)

    private inner class Gateway : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (refusing) {
                refused.incrementAndGet()
                webSocket.close(4513, "gateway_unavailable: gateway_draining:update_paused")
            } else webSocket.send(JSONObject().put("jsonrpc", "2.0").put("method", "event").put("params", JSONObject().put("type", "gateway.ready")
                .put("session_id", "").put("payload", JSONObject().put("replay_epoch", "lab"))).toString())
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            calls += JSONObject(text)
            webSocket.close(1011, "lab")
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }

    override fun close() = server.shutdown()
}

/** The app's own connection, voice turn and routing code against [RestartingDashboard]. Returns the text the user reads. */
internal fun exerciseRestartNotice(store: KeyValueStore): String {
    val conversation = "lab-work"
    RestartingDashboard(conversation).use { dashboard ->
        val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        val registry = OwnedSessionRegistry(store)
        registry.put(OwnedSession(conversation, OwnedRole.CONVERSATION, "Work", "work", "", archived = false, createdAtMs = 1L))
        val (core, connector) = HermesVoiceCore.connect(HermesDashboardEndpoint.parse(dashboard.url), http,
            InMemoryHermesTokenStore(HermesBearerSession("lab-access", "lab-refresh", null, "basic", "lab")), registry,
            AppSettings(store).apply { dashboardUrl = dashboard.url })
        try {
            fun turn(id: String, routing: TurnRouting) = runBlocking {
                withTimeout(60_000) {
                    core.orchestrator.run(VoiceTurnRequest(id, VoiceOrigin.PHONE, ByteArray(0), "text/plain", PlaybackSink { _, _ -> },
                        recognizedText = "Synthetic request", routing = routing))
                }
            }
            val refused = turn("lab-refused-01", TurnRouting.Direct(conversation))
            assertTrue("$refused", refused is VoiceTurnOutcome.NotDelivered && !refused.possiblySent)
            assertTrue("the socket was opened and refused: $refused", dashboard.refused.get() > 0)
            val typed = runBlocking { withTimeout(60_000) { core.chat.send(conversation, "Synthetic message") } }
            assertEquals(SendDelivery.NOT_SENT, (typed as ChatSendResult.Failed).delivery)
            Thread.sleep(1_500)
            assertTrue("no call reached the gateway: ${dashboard.calls}", dashboard.calls.isEmpty())

            // The gateway is back: nothing is sent by itself, and the first routed request makes a routing session without naming a runtime.
            dashboard.refusing = false
            Thread.sleep(1_500)
            assertTrue("nothing is sent again by itself: ${dashboard.calls}", dashboard.calls.isEmpty())
            turn("lab-routed-01", TurnRouting.Model)
            val create = dashboard.calls.first()
            assertEquals("session.create", create.getString("method"))
            val params = create.getJSONObject("params")
            assertTrue(params.getBoolean("hidden"))
            for (key in listOf("model", "provider", "reasoning", "reasoning_effort", "service_tier", "fast")) assertFalse("$key in $params", params.has(key))
            assertTrue(dashboard.calls.none { it.getString("method") in setOf("config.set", "prompt.submit", "session.mutate") })
            return VoiceOutcomeText.describe(refused)
        } finally {
            connector.close()
        }
    }
}
