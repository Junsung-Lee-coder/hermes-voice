package com.rumi.hermesvoice.core.live

/**
 * The immediate answers of one Live call (a request's own result, sent while its call goes on), by history row or notice id. Their append
 * receipt normally settles them. When it is lost, an answer the call has already spoken would stay owed and be spoken again on a later call:
 * its own words in this call's output, after its first piece was offered, are then as good as the receipt. How much of it they must be is
 * [LiveReportSpeech]'s rule, as for a delayed report: a distinctive part of a longer answer, all of a short one.
 *
 * Its own words are those no other text offered on this call has, whichever was offered first: one of two similar answers is never settled by
 * the other's words, and one that nothing tells apart (the same text again, a short answer inside a longer one) is not settled by words at all.
 *
 * Without those words nothing is claimed: such an answer keeps its one more offer, because the first may never have arrived.
 *
 * [output], [turnEnded] and [quiet] return the answers heard for the first time. Not thread-safe: the call's own thread only.
 */
class LiveAnswerWitness<T : Any> {
    private class Entry<T>(val item: T, val speech: LiveReportSpeech)

    private val entries = LinkedHashMap<Long, Entry<T>>()
    /** Every text this call was given to speak, with the answer it belongs to (null: none of these). */
    private val texts = LinkedHashMap<String, Long?>()

    /** [earlier]: other texts this call was given to speak. */
    fun track(id: Long, item: T, body: String, earlier: Collection<String> = emptyList()) {
        if (body.isBlank() || id in entries) return
        earlier.forEach(::alsoOffered)
        if (!offer(body, id)) return
        entries[id] = Entry(item, LiveReportSpeech(body, earlierReports = texts.filterValues { it != id }.keys))
        while (entries.size > MAX_OPEN) entries.remove(entries.keys.first())
    }

    /** The call is given [text] to speak, and it is none of the answers here. */
    fun alsoOffered(text: String) { if (text.isNotBlank()) offer(text, null) }

    /** False when [text] is not [id]'s alone, or there are too many texts to tell them apart any more: then nothing is claimed for the rest. */
    private fun offer(text: String, id: Long?): Boolean {
        if (text in texts) return id != null && texts[text] == id
        if (texts.size >= MAX_TEXTS) { entries.clear(); return false }
        texts[text] = id
        entries.values.forEach { it.speech.alsoOffered(text) }
        return true
    }

    /** The first piece of [id] is being handed to the transport now, after output [sequence]. */
    fun offered(id: Long, sequence: Long) {
        entries[id]?.speech?.let { it.arm(sequence, publicTiming = false); it.sent = true }
    }

    /** The transport took nothing of [id]. */
    fun refused(id: Long) { entries[id]?.speech?.sent = false }

    /** Settled by its receipt, parked, or no longer this call's: nothing is left to witness. */
    fun drop(id: Long) { entries.remove(id) }

    fun clear() { entries.clear(); texts.clear() }

    /** The caller spoke: an answer of a word or two can no longer be told apart from the conversation. */
    fun input(sequence: Long, startMs: Long?, endMs: Long?) = after(sequence) { it.newerInput(startMs, endMs) }

    fun output(fragment: String, sequence: Long): List<T> = heard(sequence) { it.matches(fragment) }

    /** The final caption of a run that started after output [runStart] replaces its provisional words. */
    fun corrected(final: String, runStart: Long?) {
        for (entry in entries.values) if (entry.speech.sent) {
            if (runStart != null && runStart > entry.speech.mediaSequence) entry.speech.correctCaption(final) else entry.speech.newTurn()
        }
    }

    /** One assistant turn is complete ([complete]) or another began: the words of the two never join. */
    fun turnEnded(complete: Boolean): List<T> = heard { it.matchesAccumulated(quiet = complete) }.also { entries.values.forEach { e -> e.speech.newTurn() } }

    /** Output has been quiet long enough to end its last word. */
    fun quiet(): List<T> = heard { it.matchesAccumulated(quiet = true) }

    /** The call ends now with words still open: only a last word that cannot be the start of another one counts. */
    fun ending(context: Collection<String>): List<T> = heard { it.matchesAccumulated(quiet = false, preservingContext = context) }

    private inline fun after(sequence: Long, action: (LiveReportSpeech) -> Unit) {
        for (entry in entries.values) if (entry.speech.sent && sequence > entry.speech.mediaSequence) action(entry.speech)
    }

    private inline fun heard(sequence: Long = Long.MAX_VALUE, matches: (LiveReportSpeech) -> Boolean): List<T> {
        val found = entries.filterValues { it.speech.sent && sequence > it.speech.mediaSequence && matches(it.speech) && it.speech.distinctive }
        found.keys.forEach(entries::remove)
        return found.values.map { it.item }
    }

    private companion object {
        /** Unsettled answers followed at once; an older one keeps its one more offer. */
        const val MAX_OPEN = 16
        const val MAX_TEXTS = 256
    }
}
