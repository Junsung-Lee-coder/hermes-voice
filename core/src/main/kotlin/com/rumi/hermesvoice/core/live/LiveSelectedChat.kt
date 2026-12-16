package com.rumi.hermesvoice.core.live

/** The selection at call admission. Returning to this chat after navigating away needs a new call. */
class LiveSelectedChat(val sessionId: String, private val revision: Long) {
    fun matches(currentId: String?, currentRevision: Long): Boolean =
        sessionId == currentId && revision == currentRevision
}
/** Match repeated speech only across the call boundary. Keep role and ordering, including any later repetitions. */
object LiveReplayOverlap {
    private val whitespace = Regex("[\\s\\p{Z}]+")

    fun normalizedText(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC).replace(whitespace, " ").trim()

    fun same(left: LiveTextMessage, right: LiveTextMessage): Boolean =
        left.role == right.role && normalizedText(left.text) == normalizedText(right.text)

    fun withoutAdjacentDuplicates(rows: List<LiveTextMessage>): List<LiveTextMessage> =
        rows.filterIndexed { i, row -> i == rows.lastIndex || !same(row, rows[i + 1]) }

    fun count(previous: List<LiveTextMessage>, current: List<LiveTextMessage>): Int {
        fun LiveTextMessage.key() = role to normalizedText(text)
        val earlier = previous.map { it.key() }
        val now = current.map { it.key() }
        return (minOf(earlier.size, now.size) downTo 1).firstOrNull { size ->
            earlier.takeLast(size) == now.take(size)
        } ?: 0
    }
}

/** UI-only projection. No chat row or work identity is derived from captions. */
class LiveChatCaptions private constructor(
    private val scope: String,
    private val selection: LiveSelectedChat,
    private val speech: List<LiveTextMessage>,
) {
    fun visibleFor(currentScope: String?, sessionId: String?, revision: Long): List<LiveTextMessage> =
        speech.takeIf { scope == currentScope && selection.matches(sessionId, revision) }.orEmpty()

    companion object {
        fun from(scope: String, selection: LiveSelectedChat, speech: List<LiveTextMessage>): LiveChatCaptions =
            LiveChatCaptions(scope, selection, speech.takeLast(4).map { message ->
                val tail = message.text.takeLast(360)
                message.copy(text = if (tail.firstOrNull()?.isLowSurrogate() == true) tail.drop(1) else tail)
            })
    }
}
