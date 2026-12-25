package com.rumi.hermesvoice.core.net

import com.rumi.hermesvoice.core.diag.LiveObservation
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy

/** A one-shot POST's wire stages, with bounded size labels and no content or identifiers. */
internal class LiveSessionPostTrace(body: JSONObject, request: Request, private val live: LiveObservation? = null) : EventListener() {
    private val bodySize = bucket(request.body?.contentLength() ?: 0)
    private val sdpSize = bucket(body.optString("sdp").toByteArray(Charsets.UTF_8).size.toLong())
    private val crlf = body.optString("sdp").endsWith("\r\n")
    private val historySize = bucket(body.optJSONArray("history")?.toString()?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0)
    private val fields = "sdp=${body.has("sdp")} history=${body.has("history")} " +
        "engine=${body.has("engine")} profile_query=${request.url.queryParameterNames.contains("profile")}"
    private val authorized = request.header("Authorization") != null
    private val oneShot = request.body?.isOneShot() == true
    @Volatile private var connecting = false
    @Volatile private var acquired = false
    @Volatile private var headers = false
    @Volatile private var bodySent = false
    @Volatile var status: Int? = null

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { connecting = true }
    override fun connectionAcquired(call: Call, connection: Connection) { acquired = true }
    override fun requestHeadersEnd(call: Call, request: Request) { headers = true }
    override fun requestBodyEnd(call: Call, byteCount: Long) { bodySent = true; live?.milestone("post_sent") }
    override fun responseHeadersEnd(call: Call, response: Response) { status = response.code; live?.milestone("post_response", response.code) }

    fun record(): String {
        val connection = when {
            acquired && connecting -> "new"
            acquired -> "reused"
            connecting -> "connecting"
            else -> "none"
        }
        return "live_session_post body_bytes=$bodySize sdp_bytes=$sdpSize history_bytes=$historySize " +
            "sdp_crlf=$crlf $fields authorized=$authorized one_shot=$oneShot connection=$connection " +
            "headers_sent=$headers body_sent=$bodySent status=${status ?: "none"}"
    }

    private fun bucket(bytes: Long): String = when {
        bytes <= 0 -> "0"
        bytes <= 1024 -> "1k"
        bytes <= 4096 -> "4k"
        bytes <= 8192 -> "8k"
        bytes <= 16384 -> "16k"
        bytes <= 32768 -> "32k"
        bytes <= 65536 -> "64k"
        else -> "over64k"
    }
}
