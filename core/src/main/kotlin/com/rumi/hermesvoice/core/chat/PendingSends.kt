package com.rumi.hermesvoice.core.chat

import com.rumi.hermesvoice.core.net.HistoryMessage

/**
 * A message shown the instant it was admitted, before the server's own row exists. [baselineRowId] is the newest row the
 * conversation had loaded at that moment; only a user row beyond it can ever stand for this send.
 * [claimedRowIds] records matching rows already used by other sends so repeated reads cannot reuse them.
 */
data class PendingSend(val send: DispatchedSend, val baselineRowId: Long, val delivered: Boolean = false,
                       val claimedRowIds: Set<Long> = emptySet())

/** The pure bookkeeping behind the immediate sent bubble: one pending per send, replaced one for one by the server's user row. */
object PendingSends {
    const val MAX_PER_SESSION = 12

    private val blanks = Regex("\\s+")
    private val senderLabel = Regex("""^\[[^\[\]|\r\n]+(?: \| Slack user <@[A-Za-z0-9]+>)?] """)

    fun add(list: List<PendingSend>, pending: PendingSend): List<PendingSend> {
        var next = list + pending
        val session = pending.send.sessionId
        while (next.count { it.send.sessionId == session } > MAX_PER_SESSION) {
            val oldestDelivered = next.firstOrNull { it.send.sessionId == session && it.delivered } ?: break
            next = next - oldestDelivered
        }
        return next
    }

    fun markDelivered(list: List<PendingSend>, id: Long): List<PendingSend> =
        list.map { if (it.send.id == id) it.copy(delivered = true) else it }

    fun remove(list: List<PendingSend>, id: Long): List<PendingSend> = list.filterNot { it.send.id == id }

    fun baseline(history: List<HistoryMessage>): Long = history.maxOfOrNull { it.rowId } ?: 0L

    /**
     * Only user rows beyond each send's baseline in [sessionId] can replace its bubble. Match exact words (ignoring
     * whitespace differences) for all sends first, then try removing one sender label, outer file/image lines and
     * Hermes context sections for comparison. Attachment-only sends take remaining rows with no words left.
     * Each pass claims rows one for one in send order. An unaccepted [inFlight] send reserves its row but stays visible.
     */
    fun reconcile(list: List<PendingSend>, sessionId: String, history: List<HistoryMessage>,
                  inFlight: Set<Long> = emptySet()): List<PendingSend> {
        val mine = list.filter { it.send.sessionId == sessionId }
        if (mine.isEmpty()) return list
        val rows = history.filter { it.role == "user" && it.text.isNotBlank() }.sortedBy { it.rowId }
        if (rows.isEmpty()) return list
        val claimed = HashSet<Long>()
        val matched = HashSet<Long>()
        val resolved = HashMap<Long, HistoryMessage>()
        fun claim(sends: List<PendingSend>, matches: (String, String) -> Boolean) {
            for (pending in sends) {
                if (pending.send.id in matched) continue
                val text = normalise(pending.send.text)
                val row = rows.firstOrNull { row ->
                    row.rowId > pending.baselineRowId && row.rowId !in claimed && row.rowId !in pending.claimedRowIds &&
                        matches(row.text, text)
                } ?: continue
                claimed += row.rowId
                matched += pending.send.id
                if (pending.delivered || pending.send.id !in inFlight) resolved[pending.send.id] = row
            }
        }
        val (textual, attachmentsOnly) = mine.partition { it.send.text.isNotBlank() }
        claim(textual) { raw, text -> normalise(raw) == text }
        claim(textual, ::matchesReduced)
        claim(attachmentsOnly, ::matchesReduced)

        if (resolved.isEmpty()) return list
        return list.mapNotNull { pending ->
            if (pending.send.sessionId != sessionId) return@mapNotNull pending
            if (pending.send.id in resolved) return@mapNotNull null
            val text = normalise(pending.send.text)
            val taken = resolved.values.filter { row ->
                row.rowId > pending.baselineRowId && (normalise(row.text) == text || matchesReduced(row.text, text))
            }.mapTo(HashSet()) { it.rowId }
            if (taken.isEmpty()) pending else pending.copy(claimedRowIds = pending.claimedRowIds + taken)
        }
    }

    private fun normalise(text: String) = text.replace(blanks, " ").trim()

    private fun matchesReduced(raw: String, text: String): Boolean {
        val body = raw.replaceFirst(senderLabel, "")
        // A line starting with @file: can itself be what the user typed.
        if (body != raw && normalise(body) == text) return true
        val lines = body.lineSequence().takeWhile { it != "--- Context Warnings ---" && it != "--- Attached Context ---" }.toList()
        fun reference(line: String) = line.isBlank() || line.trimStart().let { it.startsWith("@file:") || it.startsWith("@image:") }
        return normalise(lines.dropWhile(::reference).dropLastWhile(::reference).joinToString("\n")) == text
    }
}
