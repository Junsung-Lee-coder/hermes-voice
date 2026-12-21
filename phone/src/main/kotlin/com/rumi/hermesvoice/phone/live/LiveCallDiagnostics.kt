package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.HermesHttpException
import com.rumi.hermesvoice.core.live.LiveDialect
import org.json.JSONObject

internal const val PHONE_LIVE_DIAGNOSTICS_TAG = "HermesVoiceLiveDiag"

/** LIVE_SESSION only. Bound wrapper traversal and never render exception names or messages. */
internal fun liveSessionFailureCause(error: Throwable?): String {
    if (error == null) return "none"
    val chain = generateSequence(error) { it.cause }.take(6).toList()
    val status = chain.filterIsInstance<HermesHttpException>().firstOrNull()?.status?.takeIf { it in 100..599 }
    val classes = chain.joinToString(">") {
        when (it) {
            is HermesHttpException -> "HTTP"
            is com.rumi.hermesvoice.core.HermesAuthRequiredException -> "AUTH"
            is java.net.UnknownHostException -> "DNS"
            is java.net.NoRouteToHostException -> "NO_ROUTE"
            is java.net.ConnectException -> "CONNECT"
            is java.net.SocketTimeoutException -> "SOCKET_TIMEOUT"
            is javax.net.ssl.SSLHandshakeException -> "TLS_HANDSHAKE"
            is javax.net.ssl.SSLPeerUnverifiedException -> "TLS_PEER"
            is javax.net.ssl.SSLException, is java.security.cert.CertificateException -> "TLS"
            is java.net.SocketException -> "SOCKET"
            is java.net.ProtocolException -> "PROTOCOL"
            is java.io.EOFException -> "EOF"
            is java.io.InterruptedIOException -> "INTERRUPTED_IO"
            is java.io.IOException -> "IO"
            is kotlinx.coroutines.TimeoutCancellationException -> "TIMEOUT"
            is java.util.concurrent.CancellationException -> "CANCELLED"
            else -> "OTHER"
        }
    }
    return classes + (status?.let { " http=$it" } ?: "")
}

internal enum class LiveMediaPath { PHONE, WATCH_DIRECT, WATCH_RELAY }
internal enum class LiveCatalogueDelivery { NOT_ATTEMPTED, OFFERING, SEND_ACCEPTED, SEND_REFUSED }
internal enum class LiveFailureStage {
    PROVIDER_ERROR, RTC_ICE_SIGNAL, CATALOG_SEND_REFUSED, CATALOG_AUTH,
    WATCH_SEQUENCE, WATCH_CONTROL_QUEUE, WATCH_CONTROL_TRANSPORT, WATCH_HEARTBEAT,
    WATCH_REFUSED, WATCH_END, WATCH_CONTROL_LOST, WATCH_SCOPE, WATCH_SETUP,
    WATCH_INPUT, WATCH_OUTPUT, ROUTE_UNCONFIRMED, ROUTE_OR_FOCUS_LOST, ROUTE_POLICY_CHANGED,
    PHONE_MEDIA_SERVICE, BACKGROUND_RELAY_LOST, CONNECT, CONNECT_TIMEOUT, UNATTRIBUTED,
}

internal data class LiveProviderError(
    val category: Category, val commandCorrelated: Boolean, val field: Field, val code: Code,
) {
    enum class Category { INVALID_REQUEST, UNKNOWN }
    enum class Field { SESSION_INPUT, DELEGATION_ID, CONTENT, TYPE, CHANNEL, SESSION_DELEGATION_TYPE, OTHER, ABSENT }
    enum class Code { IMMUTABLE_FIELD_UPDATE, INVALID_REQUEST_ERROR, INVALID_VALUE, UNKNOWN_PARAMETER, UNSUPPORTED_VALUE, OTHER, ABSENT }

    companion object {
        // Both Android WebRTC implementations synthesize exactly this compact event on ICE disconnect/failure.
        fun isIceSignal(raw: String): Boolean = raw == """{"type":"error"}"""

        private fun absent(value: Any?): Boolean =
            value == null || value === JSONObject.NULL || (value is String && value.isBlank())

        fun from(raw: String): LiveProviderError {
            val error = runCatching { JSONObject(raw).optJSONObject("error") }.getOrNull()
            val category = when (error?.opt("type")) {
                "invalid_request_error" -> Category.INVALID_REQUEST
                else -> Category.UNKNOWN
            }
            // The provider uses this field to identify the rejected outgoing command. Keep only whether it supplied one.
            val correlated = (error?.opt("client_event_id") as? String)?.isNotBlank() == true
            val field = when (val param = error?.opt("param")) {
                "session.input" -> Field.SESSION_INPUT
                "delegation_id", "delegation_item_id" -> Field.DELEGATION_ID
                "channel" -> Field.CHANNEL
                "content" -> Field.CONTENT
                "type" -> Field.TYPE
                "session.delegation.type" -> Field.SESSION_DELEGATION_TYPE
                else -> if (absent(param)) Field.ABSENT else Field.OTHER
            }
            val code = when (val value = error?.opt("code")) {
                "immutable_field_update" -> Code.IMMUTABLE_FIELD_UPDATE
                "invalid_request_error" -> Code.INVALID_REQUEST_ERROR
                "invalid_value" -> Code.INVALID_VALUE
                "unknown_parameter" -> Code.UNKNOWN_PARAMETER
                "unsupported_value" -> Code.UNSUPPORTED_VALUE
                else -> if (absent(value)) Code.ABSENT else Code.OTHER
            }
            return LiveProviderError(category, correlated, field, code)
        }
    }
}

/** Main-thread observations of one call. Log messages contain only fixed labels, booleans and counts. */
internal class LiveCallDiagnostics {
    private enum class FirstOutput { NOT_REACHED, ROUTE_ADMITTED, ROUTE_UNADMITTED }
    private var firstOutput = FirstOutput.NOT_REACHED
    private var startup = "path=UNPREPARED"
    private var setupReported = false
    private var ended = false
    var dialect = LiveDialect.PUBLIC
    var catalogueDelivery = LiveCatalogueDelivery.NOT_ATTEMPTED

    fun setup(path: LiveMediaPath, catalogueVerified: Boolean, wakeSeed: Boolean, wakeCue: Boolean,
              display: LiveCatalogueDisplay? = null): String? {
        val catalogue = if (catalogueVerified) display?.partialLabel() ?: "VERIFIED" else "PENDING"
        startup = "path=$path startup_catalog=$catalogue wake_seed=$wakeSeed wake_cue=$wakeCue"
        if (setupReported || ended) return null
        setupReported = true
        return "stage=SETUP $startup"
    }

    fun firstOutput(nonblank: Boolean, routeAdmitted: Boolean): String? {
        if (!nonblank || ended || firstOutput != FirstOutput.NOT_REACHED) return null
        firstOutput = if (routeAdmitted) FirstOutput.ROUTE_ADMITTED else FirstOutput.ROUTE_UNADMITTED
        return "stage=FIRST_OUTPUT $startup dialect=$dialect output=$firstOutput"
    }

    fun failure(substage: LiveFailureStage, focusPaused: Boolean, provider: LiveProviderError?): String? {
        if (ended) return null
        ended = true
        val detail = provider?.let {
            " provider_class=${it.category} command_correlated=${it.commandCorrelated} provider_field=${it.field} provider_code=${it.code}"
        }.orEmpty()
        return "stage=POST_START_FAILURE substage=$substage $startup dialect=$dialect catalog_send=$catalogueDelivery " +
            "output=$firstOutput focus_paused=$focusPaused$detail"
    }
}

/** Call-local evidence from the admitted Watch Direct callback path. Only presence of each category is retained. */
internal class WatchDirectCallEvidence {
    var koreanWakeCue = false
    private var inputEnergy = false
    private var outputEnergy = false
    private var inputReceived = false
    private var inputAccepted = false
    private var outputReceived = false
    private var outputAccepted = false

    fun activity(direction: String) {
        when (direction) {
            "input" -> inputEnergy = true
            "output" -> outputEnergy = true
        }
    }

    /** Accepted means admitted to the documented Live dialogue, independently of caption storage. */
    fun transcript(input: Boolean, accepted: Boolean) {
        if (input) {
            inputReceived = true
            inputAccepted = inputAccepted || accepted
        } else {
            outputReceived = true
            outputAccepted = outputAccepted || accepted
        }
    }

    fun rejectedTranscript(raw: String) {
        when (runCatching { JSONObject(raw).opt("type") }.getOrNull()) {
            "session.input_transcript.delta" -> transcript(input = true, accepted = false)
            "session.output_transcript.delta" -> transcript(input = false, accepted = false)
        }
    }

    fun record(): String = "stage=WATCH_DIRECT_OBSERVATION korean_wake_cue=$koreanWakeCue " +
        "input_energy=$inputEnergy output_energy=$outputEnergy " +
        "input_transcript_received=$inputReceived input_transcript_accepted=$inputAccepted " +
        "output_transcript_received=$outputReceived output_transcript_accepted=$outputAccepted"
}
