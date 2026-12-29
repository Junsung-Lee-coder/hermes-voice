package com.rumi.hermesvoice.core.live

import org.json.JSONObject

/** Branch B (Watch-direct experiment): an ordinary Watch-origin call (Watch microphone and Watch speaker) is the Watch's own WebRTC peer on
 *  the Watch's OS default internet route; the Phone keeps the authenticated session request, settings and every policy decision. These are
 *  the only words both apps share for it. The offer, the answer and provider events cross the exact paired control only and are never logged. */
object WatchDirectLive {
    /** A Watch Start field: its own speaker and microphone are the ordinary route (no private or personal output) and its default network can
     *  carry its own WebRTC media (not the Bluetooth proxy through the Phone), so direct media may be chosen. */
    const val START = "direct"
    /** The Phone's "open" body field choosing the Watch's own direct media instead of the Phone-owned relay. */
    const val OPEN = "direct"
    /** A Phone that keeps alternate envelopes outside delegation authority opts in on its owned open. */
    const val NORMALIZED_TRANSCRIPTS = "normalized_transcripts"
    /** The Phone can assemble added captions and their finals as one display-only turn. */
    const val FRAMELESS_TURNS = "frameless_turns"
    const val FRAMELESS_CONTROL = "frameless_control"
    private val FRAMELESS_CONTROL_EVENTS = setOf("delegation.created", "session.context.appended", "delegation.context.appended")
    /** Exactly the provider event types the Phone acts on ([LiveDialogue.receive], [LiveWire.appended]); the Watch hands on no others. */
    val PHONE_EVENTS = setOf("session.started", "session.closed", "error", "session.input_transcript.delta", "session.output_transcript.delta",
        "session.delegation.created", "session.instructions.appended", "session.thinking.appended", "session.commentary.appended")
    fun forwarded(raw: String): Boolean = (try { JSONObject(raw).optString("type") } catch (_: Exception) { null }) in PHONE_EVENTS

    /** One ordered data channel on an admitted Watch-direct call. */
    class EventRelay(private val openedAtMs: Long, normalizeTranscripts: Boolean,
                     private val framelessTurns: Boolean = false,
                     private val framelessControl: Boolean = false) {
        private val normalizer = if (normalizeTranscripts) LiveTranscriptNormalizer() else null

        fun forward(raw: String, nowMs: Long): String? = forwardAll(raw, nowMs).firstOrNull()

        fun forwardAll(raw: String, nowMs: Long): List<String> {
            if (raw.length > WatchLiveWire.MAX_PAYLOAD || raw.toByteArray(Charsets.UTF_8).size > WatchLiveWire.MAX_PAYLOAD) return emptyList()
            val event = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
            val type = event.opt("type") as? String ?: return emptyList()
            if (framelessControl && type == "turn.created") {
                val id = LiveWire.assistantTurnId(event) ?: return emptyList()
                val turn = JSONObject().put("role", "assistant").put("id", id)
                return listOf(JSONObject().put("type", type).put("turn", turn).toString())
            }
            if (framelessTurns && type in FRAMELESS_EVENTS) {
                val caption = fields(event, "type", "event_id", "start_ms", "end_ms",
                    "role", "id", "transcript", "user_transcript", "assistant_transcript")
                event.optJSONObject("item")?.let { caption.put("item", fields(it, "type", "id", "text")) }
                event.optJSONObject("turn")?.let {
                    caption.put("turn", fields(it, "id", "role", "start_ms", "end_ms", "transcript", "user_transcript", "assistant_transcript"))
                }
                if (!caption.has("start_ms") && !caption.has("end_ms") &&
                    caption.optJSONObject("turn")?.let { it.has("start_ms") || it.has("end_ms") } != true) {
                    val at = (nowMs - openedAtMs).coerceAtLeast(0)
                    caption.put("start_ms", at).put("end_ms", at)
                }
                return listOf(caption.toString()).filter { it.toByteArray(Charsets.UTF_8).size <= WatchLiveWire.MAX_PAYLOAD }
            }
            if (normalizer != null && LiveTranscriptNormalizer.isTranscriptType(type)) {
                return normalizer.acceptAll(event, nowMs - openedAtMs).map { it.toWireEvent().toString() }
            }
            return listOfNotNull(raw.takeIf { type in PHONE_EVENTS || (framelessControl && type in FRAMELESS_CONTROL_EVENTS) })
        }
    }
    private val FRAMELESS_EVENTS = setOf("input_transcript.added", "output_transcript.added", "turn.done")

    private fun fields(source: JSONObject, vararg keys: String): JSONObject = JSONObject().apply {
        for (key in keys) {
            if (!source.has(key)) continue
            val value = source.opt(key)
            put(key, if (value is String || value is Number) value else JSONObject.NULL)
        }
    }

    /** The Watch's SDP offer for the one session request: bounded text that is not the relay's version word. Never inspected further or logged. */
    fun offer(body: String): Boolean = body.startsWith("v=0") && body.toByteArray(Charsets.UTF_8).size <= WatchLiveWire.MAX_PAYLOAD
}
