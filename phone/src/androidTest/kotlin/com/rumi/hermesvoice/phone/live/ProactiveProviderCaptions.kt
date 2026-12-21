package com.rumi.hermesvoice.phone.live

import android.os.SystemClock
import com.rumi.hermesvoice.core.live.LiveEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** One call's provider captions. Only counts and public-sentence predicates leave the observer. */
internal class ProactiveProviderCaptions {
    private var events = 0
    private var displayOnlyEvents = 0
    private var firstAt: Long? = null
    // FRAMELESS exposes a local caption run, not the wire item ID. An
    // accepted final replaces that run, even if another run was seen later.
    // PUBLIC captions expose individual fragments instead.
    private data class Item(val run: Long?, val startMs: Long, val endMs: Long, var words: String)
    private val items = mutableListOf<Item>()
    private var corrections = 0
    var inputSeen = false
        private set

    fun observe(event: LiveEvent.Transcript, at: Long = SystemClock.elapsedRealtime()) {
        if (event.input) {
            inputSeen = true
            return
        }
        events++
        if (firstAt == null) firstAt = at
        if (event.displayOnly) {
            displayOnlyEvents++
            return
        }
        val run = event.captionRun
        val existing = run?.let { id -> items.firstOrNull { it.run == id } }
        val correction = event.captionCorrection
        if (correction != null) {
            corrections++
            if (existing != null) existing.words = normalized(correction)
            else if (run != null) items += Item(run, 0, 0, normalized(correction))
            return
        }
        val fragment = event.fragment ?: return
        val words = normalized(fragment.text)
        if (existing != null) existing.words += words
        else items += Item(run, fragment.startMs, fragment.endMs, words)
    }

    fun report(report: JSONObject, nonce: String, callStartedAt: Long?): Int {
        val spoken = nonce.map { character ->
            if (character in '0'..'9') "(?:$character|${digits[character - '0']})" else character.toString()
        }.joinToString("")
        // The normalizer chooses one caption source per speaker. Runs are
        // assigned in provider receive order; PUBLIC fragments carry timestamps.
        val ordered = items.sortedWith(compareBy<Item> { it.run ?: it.startMs }.thenBy { it.endMs })
        val words = ordered.joinToString("") { it.words }
        val boundaries = ordered.runningFold(0) { offset, item -> offset + item.words.length }.dropLast(1)
        val matches = Regex("publictestnotice${spoken}reachedthevoiceapp").findAll(words).toList()
        val count = matches.size
        val spansItems = matches.any { match -> boundaries.any { it > match.range.first && it <= match.range.last } }
        report.put("provider_caption_event_count", events)
            .put("provider_display_only_caption_count", displayOnlyEvents)
            .put("provider_output_item_count", ordered.size)
            .put("provider_item_normalized_char_counts", JSONArray(ordered.map { it.words.length }))
            .put("provider_match_spans_items", spansItems)
            .put("provider_caption_correction_count", corrections)
            .put("provider_normalized_char_count", words.length)
            .put("provider_has_public_test_notice", "publictestnotice" in words)
            .put("provider_has_reached_the_voice_app", "reachedthevoiceapp" in words)
            .put("provider_nonce_hex_match", nonce in words)
            .put("provider_nonce_spoken_match", Regex(spoken).containsMatchIn(words))
            .put("provider_first_caption_elapsed_ms", if (callStartedAt != null) firstAt?.minus(callStartedAt) ?: -1L else -1L)
            .put("provider_no_input_transcript", !inputSeen)
            .put("provider_sentence_count", count).put("provider_words_match", count > 0)
        return count
    }

    companion object {
        private val digits = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
        fun normalized(text: String) = text.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "")
    }
}
