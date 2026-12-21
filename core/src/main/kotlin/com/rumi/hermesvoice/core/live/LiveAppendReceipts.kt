package com.rumi.hermesvoice.core.live

import org.json.JSONObject

/** Call-local command custody. A missing id-less receipt makes later FIFO positions uncertain. */
class LiveAppendReceipts {
    data class Send(val packet: String, val audioPermission: Boolean, val atMs: Long) {
        private val envelope = JSONObject(packet)
        val id: String = envelope.getString("event_id")
        val type: String = envelope.getString("type")
    }

    private val pending = LinkedHashMap<String, Send>()
    private val uncertain = HashSet<String>()
    private val recentFrameless = LinkedHashSet<String>()

    fun sent(send: Send) {
        pending[send.id] = send
        if (send.type == "session.context.append" || send.type == "delegation.context.append") {
            recentFrameless += send.id
            if (recentFrameless.size > MAX_REMEMBERED) recentFrameless.remove(recentFrameless.first())
        } else if (pending.size > MAX_REMEMBERED) pending.remove(pending.keys.first())
    }
    fun refused(id: String) {
        pending.remove(id)
        recentFrameless.remove(id)
    }

    fun rejected(id: String): Boolean {
        pending.remove(id)
        return id in recentFrameless
    }

    fun revokePublicAudio() {
        pending.values.removeAll { it.audioPermission && it.type.startsWith("session.") && it.type != "session.context.append" }
    }

    fun acknowledge(raw: String, dialect: LiveDialect): String? {
        if (raw.length > 65_536) return null
        if (dialect == LiveDialect.PUBLIC) return LiveWire.appended(raw)?.also { pending.remove(it) }
        val type = when (runCatching { JSONObject(raw).optString("type") }.getOrNull()) {
            "session.context.appended" -> "session.context.append"
            "delegation.context.appended" -> "delegation.context.append"
            else -> return null
        }
        if (type in uncertain) return null
        val id = pending.values.firstOrNull { it.type == type }?.id ?: return null
        pending.remove(id)
        return id
    }

    fun takeForFramelessReplay(): List<Send> = pending.values.toList().also { pending.clear() }

    /**
     * Release the caller's wait without claiming delivery. Keep the two streams independent
     * because a late receipt cannot be distinguished from the next receipt of that same type.
     */
    fun expire(nowMs: Long, dialect: LiveDialect): List<String> {
        if (dialect != LiveDialect.FRAMELESS) return emptyList()
        val expired = pending.values.filter { nowMs - it.atMs >= RECEIPT_WINDOW_MS }
        uncertain += expired.map { it.type }
        val ids = expired.map { it.id }
        ids.forEach { pending.remove(it) }
        return ids
    }

    fun clear() {
        pending.clear()
        uncertain.clear()
        recentFrameless.clear()
    }

    private companion object {
        const val MAX_REMEMBERED = 4096
        const val RECEIPT_WINDOW_MS = 8_000L
    }
}
