package com.rumi.hermesvoice.watch.lab67j

import org.json.JSONObject

/** One ordered provider event stream per call. Outputs contain only caption data and local wire identity. */
class LiveTranscriptNormalizer {
    class Fragment internal constructor(
        val input: Boolean,
        val text: String,
        val startMs: Long,
        val endMs: Long,
        val documentedLive: Boolean,
        private val ordinal: Long
    ) {
        /** A fresh, allowlisted envelope for peers that understand documented Live transcript deltas. */
        fun toWireEvent(): JSONObject = JSONObject()
            .put("type", if (input) Kind.LIVE_INPUT.wire else Kind.LIVE_OUTPUT.wire)
            .put("event_id", (if (documentedLive) LIVE_WIRE_ID_PREFIX else ALTERNATE_WIRE_ID_PREFIX) + ordinal)
            .put("delta", text)
            .put("start_ms", startMs)
            .put("end_ms", endMs)
    }

    private enum class Source { LIVE, FRAMELESS, REALTIME }

    private enum class Kind(val wire: String, val source: Source, val input: Boolean?, val final: Boolean = false) {
        LIVE_INPUT("session.input_transcript.delta", Source.LIVE, true),
        LIVE_OUTPUT("session.output_transcript.delta", Source.LIVE, false),
        FRAMELESS_INPUT("input_transcript.added", Source.FRAMELESS, true),
        FRAMELESS_OUTPUT("output_transcript.added", Source.FRAMELESS, false),
        FRAMELESS_FINAL("turn.done", Source.FRAMELESS, null, true),
        REALTIME_INPUT("conversation.item.input_audio_transcription.delta", Source.REALTIME, true),
        REALTIME_INPUT_FINAL("conversation.item.input_audio_transcription.completed", Source.REALTIME, true, true),
        REALTIME_OUTPUT("response.output_audio_transcript.delta", Source.REALTIME, false),
        REALTIME_OUTPUT_FINAL("response.output_audio_transcript.done", Source.REALTIME, false, true),
        REALTIME_LEGACY_OUTPUT("response.audio_transcript.delta", Source.REALTIME, false),
        REALTIME_LEGACY_OUTPUT_FINAL("response.audio_transcript.done", Source.REALTIME, false, true)
    }

    private data class Interval(val start: Long, val end: Long)
    private data class Part(val input: Boolean, val itemId: String, val index: Int)
    private data class FramelessId(val input: Boolean, val final: Boolean, val id: String)

    private class Prefix(val kind: Kind) {
        private var text: StringBuilder? = StringBuilder()
        var endMs = 0L
            private set

        fun append(delta: String, end: Long) {
            text?.let {
                if (it.length + delta.length <= MAX_TEXT_CHARS) it.append(delta) else text = null
            }
            endMs = maxOf(endMs, end)
        }

        fun suffix(final: String): String? =
            text?.let { if (final.startsWith(it)) final.substring(it.length) else null }
    }

    private class Recent<T> {
        private val keys = LinkedHashSet<T>()
        operator fun contains(key: T): Boolean = key in keys
        fun remember(key: T) {
            keys += key
            if (keys.size > REPLAY_WINDOW) keys.remove(keys.first())
        }
    }

    // The dialects have no shared utterance identity. Use the first caption source per speaker.
    private val sources = HashMap<Boolean, Source>()
    private val events = Recent<String>()
    private val framelessIds = Recent<FramelessId>()
    private val frameless = HashMap<Boolean, Prefix>()
    private val realtime = HashMap<Part, Prefix>()
    private val completed = Recent<Part>()
    private var ordinal = 0L

    /** Call in receive order. [elapsedMs] comes from the owning call's monotonic clock. */
    fun accept(event: JSONObject, elapsedMs: Long): Fragment? {
        val type = event.opt("type") as? String ?: return null
        val kind = kinds[type] ?: return null
        val eventId = event.id("event_id")
        if (event.has("event_id") && (eventId == null || eventId in events)) return null
        val body = when (kind) {
            Kind.FRAMELESS_INPUT, Kind.FRAMELESS_OUTPUT -> event.optJSONObject("item") ?: return null
            Kind.FRAMELESS_FINAL -> event.optJSONObject("turn") ?: return null
            else -> event
        }
        val input = kind.input ?: when (body.opt("role")) {
            "user" -> true
            "assistant" -> false
            else -> return null
        }
        val chosen = sources[input]
        if (chosen != null && chosen != kind.source) return null
        val field = when (kind) {
            Kind.FRAMELESS_INPUT, Kind.FRAMELESS_OUTPUT -> {
                val itemType = if (input) "input_transcript" else "output_transcript"
                if (body.has("type") && body.opt("type") != itemType) return null
                "text"
            }
            else -> if (kind.final) "transcript" else "delta"
        }
        val text = body.opt(field) as? String ?: return null
        if (!validText(text, kind.final)) return null
        val interval = interval(event, kind, elapsedMs) ?: return null
        val fragment = when (kind.source) {
            Source.LIVE -> fragment(input, text, interval, documentedLive = eventId?.startsWith(ALTERNATE_WIRE_ID_PREFIX) != true)
            Source.FRAMELESS -> acceptFrameless(kind, input, body, eventId, text, interval)
            Source.REALTIME -> acceptRealtime(kind, input, event, text, interval)
        }
        if (eventId != null && fragment != null) events.remember(eventId)
        if (fragment != null) sources[input] = kind.source
        return fragment
    }

    private fun acceptFrameless(
        kind: Kind, input: Boolean, body: JSONObject, eventId: String?, text: String, interval: Interval
    ): Fragment? {
        val id = body.id("id")
        if (body.has("id") && id == null) return null
        val key = id?.let { FramelessId(input, kind.final, it) }
        if (key != null && key in framelessIds) return null
        if (key != null) framelessIds.remember(key)
        if (!kind.final) {
            frameless.getOrPut(input) { Prefix(kind) }.append(text, interval.end)
            return fragment(input, text, interval)
        }
        val prefix = frameless.remove(input)
        if (prefix == null && key == null && eventId == null) return null
        // A final with only an event identity must also deduplicate when it emits nothing.
        if (eventId != null) events.remember(eventId)
        return finish(input, text, interval, prefix)
    }

    private fun acceptRealtime(kind: Kind, input: Boolean, event: JSONObject, text: String, interval: Interval): Fragment? {
        val itemId = event.id("item_id") ?: return null
        val index = if (event.has("content_index")) event.integer("content_index") ?: return null else 0L
        if (index < 0 || index > Int.MAX_VALUE) return null
        val part = Part(input, itemId, index.toInt())
        if (part in completed) return null
        if (kind.final) {
            completed.remember(part)
            return finish(input, text, interval, realtime.remove(part))
        }
        val current = realtime[part]
        if (current != null && current.kind != kind) return null // Legacy and current names can describe the same part.
        if (current == null && realtime.size >= MAX_OPEN_PARTS) return null
        realtime.getOrPut(part) { Prefix(kind) }.append(text, interval.end)
        return fragment(input, text, interval)
    }

    private fun finish(input: Boolean, text: String, interval: Interval, prefix: Prefix?): Fragment? {
        if (text.isEmpty()) return null
        if (prefix == null) return fragment(input, text, interval)
        // An append-only consumer already has the fragments. Only an exact new suffix is safe to add.
        val suffix = prefix.suffix(text)?.takeIf { it.isNotEmpty() } ?: return null
        val at = maxOf(interval.end, prefix.endMs)
        return fragment(input, suffix, Interval(at, at))
    }

    private fun fragment(input: Boolean, text: String, interval: Interval, documentedLive: Boolean = false): Fragment =
        Fragment(input, text, interval.start, interval.end, documentedLive, ++ordinal)

    private fun interval(event: JSONObject, kind: Kind, elapsedMs: Long): Interval? {
        if (kind.source != Source.LIVE && !event.has("start_ms") && !event.has("end_ms")) {
            return if (elapsedMs >= 0) Interval(elapsedMs, elapsedMs) else null
        }
        val start = event.integer("start_ms") ?: return null
        val end = event.integer("end_ms") ?: return null
        return if (start >= 0 && end >= start) Interval(start, end) else null
    }

    private fun JSONObject.id(key: String): String? =
        (opt(key) as? String)?.takeIf { it.isNotBlank() && it.length <= MAX_ID_CHARS }

    private fun JSONObject.integer(key: String): Long? = when (val value = opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

    private fun validText(text: String, allowEmpty: Boolean): Boolean =
        (allowEmpty || text.isNotEmpty()) && text.length <= MAX_TEXT_CHARS &&
            Charsets.UTF_8.newEncoder().canEncode(text) && text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES

    companion object {
        private const val LIVE_WIRE_ID_PREFIX = "live-transcript-"
        // Only used to downgrade captions at a newer receiver. Legacy receivers treat it as an opaque event id.
        private const val ALTERNATE_WIRE_ID_PREFIX = "live-transcript-alt-"
        private const val MAX_TEXT_CHARS = 6000
        private const val MAX_TEXT_BYTES = 8192
        private const val MAX_ID_CHARS = 200
        private const val MAX_OPEN_PARTS = 256
        private const val REPLAY_WINDOW = 4096
        private val kinds = Kind.values().associateBy { it.wire }

        fun isTranscriptType(type: String): Boolean = type in kinds
    }
}
