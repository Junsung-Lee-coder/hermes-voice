package com.rumi.hermesvoice.core.notify

import com.rumi.hermesvoice.core.KeyValueStore
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * A conversation has one alert slot on a device and two ways into it: a final known by its history row, and a direct alert without one (an
 * honest notice, or a final whose row is not known yet). This keeps the order between them, so that an alert refused earlier never comes back
 * over a newer one:
 * - a direct alert that was refused and then passed by a newer row or a newer direct alert of its conversation is taken care of;
 * - a row that was refused before a direct alert was first tried is covered once that alert is shown. A row never tried is still shown.
 *
 * It also remembers the last direct final until its own row is learned, so that one answer rings once ([ownRow]). Two answers are never taken
 * for one: only one row, the oldest that matches, can be that answer.
 *
 * [scope], [post][direct] and the store are the only things called from here, [scope] always before this object's monitor is taken.
 *
 * Content-free (identities, conversation ids, row numbers, digests), bounded, and for one [scope] (account) at a time. A refused write costs
 * only what a process death then loses.
 */
class ReplyAlertOrder(
    private val store: KeyValueStore,
    private val key: String = KEY,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: () -> String?,
) {
    enum class Post { SHOWN, REFUSED, PASSED }

    /** A pending final as its history row says it. */
    class Row(val id: Long, val uid: String, val text: String)

    /** [known]: the newest row known when it was first refused; [refused]: the newest row refused before that. */
    private class Refused(val identity: String, val known: Long, val refused: Long)
    private class Final(val identity: String, val known: Long, val uid: String, val text: String, val watch: Boolean, val until: Long, var row: Long?)
    private class Slot {
        var refused = NONE
        var over = NONE
        val waiting = ArrayList<Refused>()
        val passed = LinkedHashSet<String>()
        var last: Final? = null
    }

    private val slots = LinkedHashMap<String, Slot>(16, 0.75f, true)
    private var owner: String? = null

    init {
        runCatching { load() }.onFailure { slots.clear(); owner = null }
    }

    /**
     * Tries [alert] through [post], which says whether the system took it. [known] is the newest row known in its conversation and [uid] and
     * [text] are the answer's own (none for a notice). [Post.PASSED]: a newer alert took its place meanwhile and [post] was not called.
     */
    fun direct(alert: ReplyAlert, known: Long, uid: String = "", text: String? = null, post: () -> Boolean): Post {
        val now = scope()
        synchronized(this) {
            enter(now)
            val slot = slots.getOrPut(alert.storedSessionId) { Slot() }
            if (alert.identity in slot.passed) return Post.PASSED
            val at = slot.waiting.indexOfFirst { it.identity == alert.identity }
            if (!post()) {
                if (at < 0) {
                    slot.waiting += Refused(alert.identity, known, slot.refused)
                    if (slot.waiting.size > MAX_ALERTS) slot.waiting.removeAt(0)
                    save()
                }
                return Post.REFUSED
            }
            val first = slot.waiting.getOrNull(at)
            pass(slot) { index, _ -> at < 0 || index < at }
            if (first != null) slot.waiting.remove(first)
            slot.over = maxOf(slot.over, first?.refused ?: slot.refused)
            slot.last = final(alert, first?.known ?: known, uid, text, watch = false)
            save()
            return Post.SHOWN
        }
    }

    /** The other device took [alert] instead of this one: only [ownRow] uses it here. */
    fun handedOver(alert: ReplyAlert, known: Long, uid: String, text: String?) {
        val now = scope()
        synchronized(this) {
            enter(now)
            slots.getOrPut(alert.storedSessionId) { Slot() }.last = final(alert, known, uid, text, watch = true)
            save()
        }
    }

    /** Tries the alert of [row] through [post]. [Post.PASSED]: a newer direct alert was shown after this row had been refused. */
    fun row(session: String, row: Long, post: () -> Boolean): Post {
        val now = scope()
        synchronized(this) {
            enter(now)
            val slot = slots[session]
            if (slot != null && row <= slot.over) return Post.PASSED
            if (!post()) {
                if (slot == null || row > slot.refused) {
                    (slot ?: Slot().also { slots[session] = it }).refused = row
                    save()
                }
                return Post.REFUSED
            }
            if (slot != null) {
                var changed = pass(slot) { _, waiting -> waiting.known < row }
                if (slot.last?.let { !it.watch && it.known < row } == true) { slot.last = null; changed = true }
                if (changed) save()
            }
            return Post.SHOWN
        }
    }

    /**
     * The one row of [rows] that is the answer the last direct alert of [session] already announced on this device ([watch]: on the other one),
     * by its message id when both have one, else by its exact text; null when there is none.
     */
    fun ownRow(session: String, rows: List<Row>, watch: Boolean = false): Long? {
        val now = scope()
        synchronized(this) {
            enter(now)
            val last = slots[session]?.last?.takeIf { it.watch == watch && it.until > clock() } ?: return null
            last.row?.let { return it }
            val own = rows.filter { row ->
                row.id > last.known && if (last.uid.isNotEmpty() && row.uid.isNotBlank()) last.uid == digest(row.uid)
                else last.text.isNotEmpty() && last.text == body(row.text)
            }.minOfOrNull { it.id } ?: return null
            last.row = own
            save()
            return own
        }
    }

    /** The identity the other device already announced [row] of [session] under ([handedOver], [ownRow]). */
    fun announcedAs(session: String, row: Long): String? = synchronized(this) {
        slots[session]?.last?.takeIf { it.watch && it.row == row }?.identity
    }

    /** [ownRow]'s alert is recorded with its row: from here on the row's own number keeps the order. */
    fun settled(session: String) = synchronized(this) {
        if (slots[session]?.last?.watch == false) { slots[session]?.last = null; save() }
    }

    fun forget(sessions: Collection<String>) = synchronized(this) {
        if (slots.keys.removeAll(sessions.toSet())) save { store.putString(key, it) }
    }

    fun clear() = synchronized(this) {
        slots.clear()
        owner = null
        store.putString(key, "")
    }

    private fun pass(slot: Slot, older: (Int, Refused) -> Boolean): Boolean {
        val gone = slot.waiting.filterIndexed(older)
        slot.waiting.removeAll(gone.toSet())
        gone.forEach { slot.passed += it.identity }
        while (slot.passed.size > MAX_ALERTS) slot.passed.remove(slot.passed.first())
        return gone.isNotEmpty()
    }

    private fun final(alert: ReplyAlert, known: Long, uid: String, text: String?, watch: Boolean): Final? =
        if (uid.isBlank() && text.isNullOrBlank()) null
        else Final(alert.identity, known, if (uid.isBlank()) "" else digest(uid), body(text.orEmpty()), watch, clock() + OWN_ROW_MS, null)

    /** An unknown scope (no sign-in read yet) changes nothing; a different one starts empty. */
    private fun enter(now: String?) {
        if (now == null || now == owner) return
        if (owner != null) slots.clear()
        owner = now
    }

    private fun save(write: (String) -> Unit = { store.commitString(key, it) }) {
        while (slots.size > MAX_SESSIONS) slots.remove(slots.keys.first())
        val sessions = JSONArray()
        for ((id, slot) in slots) {
            val out = JSONObject().put("id", id)
            if (slot.refused != NONE) out.put("refused", slot.refused)
            if (slot.over != NONE) out.put("over", slot.over)
            if (slot.waiting.isNotEmpty()) out.put("waiting", JSONArray(slot.waiting.map { JSONArray(listOf(it.identity, it.known, it.refused)) }))
            if (slot.passed.isNotEmpty()) out.put("passed", JSONArray(slot.passed))
            slot.last?.let { last ->
                out.put("last", JSONObject().put("identity", last.identity).put("known", last.known).put("uid", last.uid).put("text", last.text)
                    .put("watch", last.watch).put("until", last.until).put("row", last.row ?: JSONObject.NULL))
            }
            sessions.put(out)
        }
        runCatching { write(JSONObject().put("scope", owner.orEmpty()).put("sessions", sessions).toString()) }
    }

    private fun load() {
        val saved = JSONObject(store.getString(key)?.takeIf { it.isNotEmpty() } ?: return)
        val sessions = saved.getJSONArray("sessions")
        for (i in 0 until minOf(sessions.length(), MAX_SESSIONS)) {
            val from = sessions.getJSONObject(i)
            val slot = Slot()
            slot.refused = from.optLong("refused", NONE)
            slot.over = from.optLong("over", NONE)
            from.optJSONArray("waiting")?.let { a ->
                for (k in 0 until a.length()) a.getJSONArray(k).let { slot.waiting += Refused(it.getString(0), it.getLong(1), it.getLong(2)) }
            }
            from.optJSONArray("passed")?.let { a -> for (k in 0 until a.length()) slot.passed += a.getString(k) }
            from.optJSONObject("last")?.let {
                slot.last = Final(it.getString("identity"), it.getLong("known"), it.getString("uid"), it.getString("text"), it.getBoolean("watch"),
                    it.getLong("until"), if (it.isNull("row")) null else it.getLong("row"))
            }
            slots[from.getString("id")] = slot
        }
        owner = saved.getString("scope").ifEmpty { null }
    }

    companion object {
        const val KEY = "reply_alert_order_v1"
        const val MAX_SESSIONS = 64
        const val MAX_ALERTS = 16
        /** A direct final's own row is looked for this long; a later identical answer is not taken for it. */
        const val OWN_ROW_MS = 10 * 60_000L
        private const val NONE = -1L

        /** The receive record keeps the first 3000 characters of a body, so both sides compare fewer. */
        private fun body(text: String): String = text.trim().take(2900).trimEnd().let { if (it.isEmpty()) "" else digest(it) }
        private fun digest(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }
    }
}
