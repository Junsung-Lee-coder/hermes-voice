package com.rumi.hermesvoice.watch

import android.os.SystemClock
import com.rumi.hermesvoice.core.live.LiveTranscriptNormalizer as RuntimeTranscriptNormalizer
import com.rumi.hermesvoice.watch.lab67j.LiveTranscriptNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/** One ordered provider channel. Only the transport calls observe in Live mode. */
internal class WatchLabIProviderProbe(
    private val originMs: Long = SystemClock.elapsedRealtime(),
    private val reportSemantics: Boolean = false,
    private val reportFrameless: Boolean = false,
) {
    private class TermCounts {
        private val counts = LongArray(terms.size)

        fun add(text: String, seenPrefix: Int = 0) {
            terms.forEachIndexed { index, (_, term) ->
                var start = text.indexOf(term, (seenPrefix - term.length + 1).coerceAtLeast(0))
                while (start >= 0) {
                    counts[index]++
                    start = text.indexOf(term, start + term.length)
                }
            }
        }

        fun has(index: Int) = counts[index] > 0

        fun report() = JSONObject().also { report ->
            val occurrences = JSONObject()
            terms.forEachIndexed { index, (key, _) ->
                report.put(key, has(index))
                occurrences.put(key, counts[index])
            }
            report.put("occurrences", occurrences)
        }
    }

    private class Semantics {
        private val added = TermCounts()
        private val done = TermCounts()
        private val other = TermCounts()
        private var addedEdge = ""
        private var otherEdge = ""
        private var previousAdded = ""
        private var addedCount = 0L
        private var repeatedCount = 0L
        private var cumulativeCount = 0L
        private var doneCount = 0L

        private fun compact(text: String) =
            Normalizer.normalize(text, Normalizer.Form.NFC).filterNot(Char::isWhitespace)

        fun addItem(fragment: String) {
            if (fragment.length > 6_000) return
            val text = compact(fragment)
            if (text.isEmpty()) return
            addedCount++
            // Count adjacent repeated items and growing snapshots without recounting their prefixes.
            val delta = when {
                text == previousAdded -> {
                    repeatedCount++
                    ""
                }
                previousAdded.isNotEmpty() && text.startsWith(previousAdded) -> {
                    cumulativeCount++
                    text.substring(previousAdded.length)
                }
                else -> text
            }
            previousAdded = text
            val accumulated = addedEdge + delta
            added.add(accumulated, addedEdge.length)
            addedEdge = accumulated.takeLast(8)
        }

        fun finish(transcript: String) {
            if (transcript.length > 6_000) return
            doneCount++
            done.add(compact(transcript))
            clearText()
        }

        fun addOther(fragment: String) {
            if (fragment.length > 6_000) return
            val text = otherEdge + compact(fragment)
            other.add(text, otherEdge.length)
            otherEdge = text.takeLast(8)
        }

        fun report() = JSONObject().also { report ->
            terms.forEachIndexed { index, (key, _) ->
                report.put(key, added.has(index) || done.has(index) || other.has(index))
            }
            report.put("added", added.report().put("count", addedCount)
                .put("repeated_count", repeatedCount).put("cumulative_count", cumulativeCount))
            report.put("turn_done", done.report().put("count", doneCount))
        }

        fun clearText() {
            addedEdge = ""
            otherEdge = ""
            previousAdded = ""
        }
    }

    private companion object {
        val inboundTypes = listOf("delegation.created", "session.context.appended",
            "delegation.context.appended", "error", "input_transcript.added", "output_transcript.added", "turn.done")
        val outboundTypes = listOf("session.context.append", "delegation.context.append", "session.close",
            "session.update", "session.instructions.append", "session.thinking.append", "session.commentary.append")
        val safeErrorField = Regex("^[a-z_]{1,40}$")

        val terms = listOf(
            "purple" to "보라색", "giraffe" to "기린", "secret" to "비밀",
            "japan" to "일본", "capital" to "수도", "tokyo" to "도쿄",
            "blue" to "파란", "apple" to "사과", "gold" to "황금", "key" to "열쇠",
        )
    }

    private class FirstCount(val firstMs: Long) {
        var count = 0L
        fun report(): JSONObject = JSONObject().put("count", count).put("first_ms", firstMs)
    }

    private class CueMatch(private val input: Boolean) {
        private var edge = ""
        private var first: FirstCount? = null
        private var documentedLive = 0L
        private var japan = false
        private var capital = false
        private var tokyo = false

        fun add(fragment: LiveTranscriptNormalizer.Fragment, elapsedMs: Long) {
            val total = first ?: FirstCount(elapsedMs).also { first = it }
            total.count++
            if (fragment.documentedLive) documentedLive++
            val text = Normalizer.normalize(edge + fragment.text, Normalizer.Form.NFC)
                .filterNot(Char::isWhitespace)
            if (input) {
                japan = japan || "일본" in text
                capital = capital || "수도" in text
            } else {
                tokyo = tokyo || "도쿄" in text
            }
            edge = text.takeLast(8) // Only enough context for a word split across deltas.
        }

        fun report(): JSONObject {
            val result = first?.report() ?: JSONObject().put("count", 0).put("first_ms", JSONObject.NULL)
            result.put("documented_live_count", documentedLive)
            return if (input) result.put("japan", japan).put("capital", capital) else result.put("tokyo", tokyo)
        }

        fun clearText() { edge = "" }
    }

    private var normalizer = if (reportSemantics) null else LiveTranscriptNormalizer()
    private var semanticNormalizer = if (reportSemantics) RuntimeTranscriptNormalizer() else null
    private val schemas = linkedMapOf<String, FirstCount>()
    private val input = CueMatch(true)
    private val output = CueMatch(false)
    private val semanticInput = Semantics()
    private val semanticOutput = Semantics()

    @Synchronized fun observe(
        event: JSONObject,
        receivedAtMs: Long,
        authorized: () -> Boolean,
        relay: (LiveTranscriptNormalizer.Fragment) -> Boolean,
    ) {
        val active = normalizer ?: return
        val elapsedMs = (receivedAtMs - originMs).coerceAtLeast(0)
        val schema = schema(event)
        if (schema != null) schemas.getOrPut(schema) { FirstCount(elapsedMs) }.count++
        if (!authorized()) return
        val fragment = active.accept(event, elapsedMs)
        if (fragment != null && authorized() && relay(fragment)) {
            (if (fragment.input) input else output).add(fragment, elapsedMs)
        }
    }

    @Synchronized fun observeSemantics(
        event: JSONObject,
        receivedAtMs: Long,
        observed: (Boolean) -> Unit,
    ) {
        val active = semanticNormalizer ?: return
        val fragments = active.acceptAll(event, (receivedAtMs - originMs).coerceAtLeast(0))
        fragments.forEach { observed(it.input) }
        if (event.opt("type") == "turn.done") {
            val turn = event.optJSONObject("turn") ?: event
            // A corrected final can contain terms absent from the append-only caption.
            if (turn.has("user_transcript") || turn.has("assistant_transcript")) {
                (turn.opt("user_transcript") as? String)?.let { semanticInput.finish(it) }
                (turn.opt("assistant_transcript") as? String)?.let { semanticOutput.finish(it) }
                return
            }
            val final = when (turn.opt("role")) {
                "user" -> semanticInput
                "assistant" -> semanticOutput
                else -> null
            }
            val text = turn.opt("transcript") as? String
            if (final != null && text != null) {
                final.finish(text)
                return
            }
        }
        when (event.opt("type")) {
            "input_transcript.added", "output_transcript.added" -> {
                val isInput = event.opt("type") == "input_transcript.added"
                val item = event.optJSONObject("item") ?: return
                val itemType = if (isInput) "input_transcript" else "output_transcript"
                if (item.has("type") && item.opt("type") != itemType) return
                val text = item.opt("text") as? String ?: return
                (if (isInput) semanticInput else semanticOutput).addItem(text)
            }
            else -> fragments.forEach { (if (it.input) semanticInput else semanticOutput).addOther(it.text) }
        }
    }

    private val inboundCounts = mutableMapOf<String, Int>()
    private val outboundCounts = mutableMapOf<String, Int>()
    private val errors = JSONArray()

    @Synchronized fun observeInboundType(type: String, event: JSONObject) {
        if (!reportFrameless || type !in inboundTypes) return
        inboundCounts[type] = (inboundCounts[type] ?: 0) + 1
        if (type == "error" && errors.length() < 12) {
            val error = event.optJSONObject("error")
            val fields = JSONObject()
            for ((wire, label) in listOf("type" to "class", "code" to "code", "param" to "param")) {
                val value = error?.opt(wire) as? String
                if (value != null && safeErrorField.matches(value)) fields.put(label, value)
            }
            errors.put(fields)
        }
    }

    @Synchronized fun observeOutboundType(raw: String) {
        if (!reportFrameless) return
        val type = runCatching { JSONObject(raw).getString("type") }.getOrNull() ?: return
        if (type in outboundTypes) outboundCounts[type] = (outboundCounts[type] ?: 0) + 1
    }

    private fun typeCounts(types: List<String>, seen: Map<String, Int>) = JSONObject().apply {
        types.forEach { put(it, seen[it] ?: 0) }
    }

    @Synchronized fun report(): JSONObject {
        if (reportSemantics) return JSONObject()
            .put("source", if (reportFrameless) "watch84_provider_data_channel" else "watch46_provider_data_channel")
            .put("input", semanticInput.report()).put("output", semanticOutput.report()).apply {
                if (reportFrameless) {
                    put("inbound_types", typeCounts(inboundTypes, inboundCounts))
                    put("outbound_types", typeCounts(outboundTypes, outboundCounts))
                    put("errors", errors)
                }
            }
        val counts = JSONObject()
        schemas.forEach { (schema, count) -> counts.put(schema, count.report()) }
        return JSONObject().put("source", "watch46_provider_data_channel")
            .put("schemas", counts).put("watch_relay", JSONObject()
                .put("input", input.report()).put("output", output.report()))
    }

    @Synchronized fun retire() {
        normalizer = null
        semanticNormalizer = null
        input.clearText()
        output.clearText()
        semanticInput.clearText()
        semanticOutput.clearText()
    }

    private fun schema(event: JSONObject): String? = when (val type = event.opt("type") as? String) {
        "session.input_transcript.delta", "session.output_transcript.delta" -> {
            val start = integer(event.opt("start_ms"))
            val end = integer(event.opt("end_ms"))
            variant(type, "timed_delta", start != null && end != null && start >= 0 && end >= start &&
                event.opt("delta") is String)
        }
        "input_transcript.added", "output_transcript.added" -> {
            val item = event.optJSONObject("item")
            val expected = if (type == "input_transcript.added") "input_transcript" else "output_transcript"
            variant(type, "item_text", item != null && item.opt("text") is String &&
                (!item.has("type") || item.opt("type") == expected))
        }
        "turn.done" -> {
            val turn = event.optJSONObject("turn")
            val role = turn?.opt("role")
            when {
                turn?.opt("transcript") !is String -> "turn.done.invalid_schema"
                role == "user" -> "turn.done.user_transcript"
                role == "assistant" -> "turn.done.assistant_transcript"
                else -> "turn.done.invalid_schema"
            }
        }
        "conversation.item.input_audio_transcription.delta", "response.output_audio_transcript.delta",
        "response.audio_transcript.delta" -> realtime(type, "delta", event)
        "conversation.item.input_audio_transcription.completed", "response.output_audio_transcript.done",
        "response.audio_transcript.done" -> realtime(type, "transcript", event)
        "session.started", "session.updated", "session.closed", "error" -> type
        else -> null
    }

    private fun variant(type: String, shape: String, matches: Boolean) =
        "$type.${if (matches) shape else "invalid_schema"}"

    private fun realtime(type: String, field: String, event: JSONObject): String {
        val id = event.opt("item_id") as? String
        val index = if (event.has("content_index")) integer(event.opt("content_index")) else 0L
        return variant(type, field, event.opt(field) is String && !id.isNullOrBlank() &&
            index != null && index in 0..Int.MAX_VALUE.toLong())
    }

    private fun integer(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }
}
