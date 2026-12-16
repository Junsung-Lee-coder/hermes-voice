package com.rumi.hermesvoice.watch

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.SuppressedRow
import com.rumi.hermesvoice.core.sessions.AtomicFiles
import com.rumi.hermesvoice.core.sessions.BodyArchive
import com.rumi.hermesvoice.core.sessions.FileBodyArchive
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * R99 (Owner94 Watch reader): every message this Watch showed from the Phone, kept on the Watch's own private disk with no conversation
 * or size bound, under the Phone and its stable account ("phone|account"), in its own directory [root] under no-backup storage (apart from
 * every Live record). R111: plain app-private files ([FileBodyArchive]); [clear] removes [root] itself. Display only.
 *
 * R124 (R121 F10/F11): older pages are kept here too, and the rows a page names hidden leave by their trusted identity.
 */
class WatchMessageArchive(private val root: File) : BodyArchive {
    private val bodies = FileBodyArchive(File(root, "bodies"))

    override fun window(ns: String, session: String, below: Long, limit: Int): BodyArchive.Window? = bodies.window(ns, session, below, limit)
    override fun count(ns: String, session: String): Int = bodies.count(ns, session)
    override fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean): Boolean =
        bodies.putPage(ns, session, messages, rawIds, returned, hasOlder, newest)
    override fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean,
        hidden: List<SuppressedRow>): Boolean = bodies.putPage(ns, session, messages, rawIds, returned, hasOlder, newest, hidden)
    override fun putRow(ns: String, session: String, message: HistoryMessage): Boolean = bodies.putRow(ns, session, message)
    override fun putRows(ns: String, session: String, messages: List<HistoryMessage>): Boolean = bodies.putRows(ns, session, messages)
    override fun forget(ns: String, session: String): Boolean = bodies.forget(ns, session)

    /** Every message this Watch kept leaves, for every Phone and account: [root] is removed. */
    override fun clear(): Boolean = synchronized(this) {
        runCatching { root.deleteRecursively(); !root.exists() }.getOrDefault(false)
    }
}

/**
 * R124 (R121 F17): the Phone's Live transcript as this Watch showed it (the fixed Live reader), kept on the Watch's own private disk in its
 * own directory [root], apart from the ordinary chat store ([WatchMessageArchive]): the Watch's "Delete saved chats" never touches it. One
 * record per Phone and stable account ("phone|account"), named by a digest (no account text in a path) and holding its own key, so another
 * account never reads it. Rows keep the Phone's order. Display only; reading it starts nothing.
 *
 * C136 (audit129 A04/A05, R121 F10/F17): every shown row stays, with no count bound, and no file grows with the record. Rows are kept in
 * bounded segments (at most [SEG_ROWS] rows or about [SEG_BYTES] bytes each) listed in order by a small index with each segment's row count
 * and row-id range. A page reads and rewrites only the segments its rows (or the rows it names hidden) are in, and the newest or oldest one
 * it joins; a reader pages from the newest edge reading only the segments of that page ([page]). A write is copy-on-write: new segments are
 * written whole and synced under fresh names, then the index is replaced in one atomic step, then the segments it no longer names leave; an
 * interrupted write leaves the previous index and all its segments whole. A record an earlier build kept in one file moves into segments once.
 */
class WatchLiveMirror(private val root: File) {
    data class Saved(val rows: List<ReaderMessageRow>, val hasOlder: Boolean)

    private class Seg(val name: String, val count: Int, val min: Long, val max: Long, val bytes: Int)
    private class Index(val hasOlder: Boolean, val next: Long, val segs: List<Seg>) { val total: Int get() = segs.sumOf { it.count } }

    private fun digest(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** An earlier build's one-file record. */
    private fun legacyFile(key: String) = File(root, digest(key) + ".json")
    private fun dir(key: String) = File(root, digest(key))
    private fun indexFile(key: String) = File(dir(key), INDEX)

    private fun readIndex(key: String): Index? {
        val text = AtomicFiles.read(indexFile(key)) ?: return null
        val j = JSONObject(text)
        require(j.optInt("v") == 2 && j.optString("key") == key)
        val segs = j.getJSONArray("segs")
        return Index(j.optBoolean("has_older"), j.getLong("next"), (0 until segs.length()).map { i ->
            segs.getJSONObject(i).let { s -> Seg(s.getString("n"), s.getInt("c"), s.getLong("a"), s.getLong("b"), s.optInt("z")) }
        })
    }

    private fun readSeg(key: String, seg: Seg): List<ReaderMessageRow> {
        require(SEGMENT.matches(seg.name))
        val j = JSONObject(AtomicFiles.read(File(dir(key), seg.name)) ?: error("live mirror segment missing"))
        val rows = j.getJSONArray("rows")
        return (0 until rows.length()).map { ReaderMessageRow.fromJson(rows.getJSONObject(it)) }.also { require(it.size == seg.count) }
    }

    /** The index of [key]: an earlier build's one-file record moves into segments here, once. Null when nothing is kept. */
    private fun current(key: String): Index? {
        readIndex(key)?.let { return it }
        val legacy = legacyFile(key)
        val text = AtomicFiles.read(legacy) ?: return null
        val json = JSONObject(text)
        if (json.optInt("v") != 1 || json.optString("key") != key) return null
        val rows = json.getJSONArray("rows").let { a -> (0 until a.length()).map { ReaderMessageRow.fromJson(a.getJSONObject(it)) } }
        val moved = commit(key, null, listOf(Pending(rows)), json.optBoolean("has_older"))
        if (!legacy.delete() && legacy.exists()) error("legacy live mirror not removed")
        return moved
    }

    /** What is kept for [key] (every row, in order), or null when nothing is or the record cannot be read. */
    @Synchronized fun read(key: String): Saved? = runCatching {
        val index = current(key) ?: return null
        Saved(index.segs.flatMap { readSeg(key, it) }, index.hasOlder)
    }.getOrNull()

    /**
     * C136 (A05): one page counted from the newest edge: the [limit] rows that are [offset] rows older than the newest kept one, in order,
     * reading only the segments they are in; [Saved.hasOlder] when older rows are kept here or the Phone had older than the oldest kept one.
     * Null when nothing is kept or the record cannot be read.
     */
    @Synchronized fun page(key: String, offset: Int, limit: Int): Saved? = runCatching {
        val index = current(key) ?: return null
        val end = (index.total - offset.coerceAtLeast(0)).coerceAtLeast(0)
        val from = (end - limit.coerceAtLeast(0)).coerceAtLeast(0)
        val out = ArrayList<ReaderMessageRow>()
        var pos = 0
        for (s in index.segs) {
            val next = pos + s.count
            if (next > from && pos < end) readSeg(key, s).forEachIndexed { i, row -> if (pos + i in from until end) out += row }
            pos = next
            if (pos >= end) break
        }
        Saved(out, from > 0 || index.hasOlder)
    }.getOrNull()

    /**
     * One page of the Phone's Live record that this Watch showed. A newest page that is the whole record ([hasOlder] false) replaces what is
     * kept; otherwise its rows replace theirs (in the page's order) and the rows it names [hidden] leave, while the other kept rows stay (an
     * [older] page goes before them, a newest one after). Nothing is written when nothing changed. False when the disk refused.
     */
    @Synchronized fun put(key: String, page: List<ReaderMessageRow>, hidden: Set<Long>, older: Boolean, hasOlder: Boolean): Boolean =
        runCatching { write(key, page, hidden, older, hasOlder) }.getOrDefault(false)

    /** Rows for new segments (split to the bounds when written). [oldestEdge]: the rows join the oldest edge, so the split leaves the
     *  partly filled segment first (the one the next older page joins) and full ones after it. */
    private class Pending(val rows: List<ReaderMessageRow>, val oldestEdge: Boolean = false)

    private fun write(key: String, page: List<ReaderMessageRow>, hidden: Set<Long>, older: Boolean, hasOlder: Boolean): Boolean {
        val old = current(key)
        if (old == null) {
            if (page.isEmpty()) return true
            // Nothing kept before: older rows exist exactly as the page says (an older page's or a newest one's).
            commit(key, null, listOf(Pending(page)), hasOlder)
            return true
        }
        if (!older && !hasOlder) {
            // The whole record: it replaces what is kept (compared row by row only when the sizes agree).
            if (old.total == page.size && !old.hasOlder && old.segs.flatMap { readSeg(key, it) } == page) return true
            commit(key, old, listOf(Pending(page)), false)
            return true
        }
        val drop = page.mapTo(HashSet()) { it.rowId }.also { it += hidden }
        // Only segments that can hold a dropped row are read (by their row-id range), and the edge segment the page joins.
        val edge = if (older) old.segs.firstOrNull() else old.segs.lastOrNull()
        val touched = old.segs.filter { s -> s === edge || drop.any { it in s.min..s.max } }
        val loaded = touched.associateWith { readSeg(key, it) }
        val filtered = loaded.mapValues { (_, rows) -> rows.filter { it.rowId !in drop } }
        val removed = loaded.entries.sumOf { (s, rows) -> rows.size - filtered.getValue(s).size }
        val rest = old.total - removed
        val keptOlder = when {
            older -> hasOlder
            rest > 0 -> old.hasOlder
            else -> true
        }
        // Nothing changed: the page is already the kept edge, in its order, and nothing else leaves.
        if (removed == page.size && keptOlder == old.hasOlder && edgeRows(old, loaded, page.size, older) == page) return true
        // The new order: untouched segments as they are, touched ones filtered, the page joined at its edge (in the edge segment).
        val parts = ArrayList<Any>()   // Seg (unchanged) or Pending (to write)
        for (s in old.segs) {
            if (s !in loaded) { parts += s; continue }
            if (s === edge) continue
            val rows = filtered.getValue(s)
            // A segment read only because its id range could hold a dropped row, and that holds none, stays as it is.
            if (rows.size == s.count) parts += s else if (rows.isNotEmpty()) parts += Pending(rows)
        }
        val edgeRest = edge?.let { filtered.getValue(it) }.orEmpty()
        if (older) parts.add(0, Pending(page + edgeRest, oldestEdge = true)) else parts += Pending(edgeRest + page)
        commitParts(key, old, parts, keptOlder)
        return true
    }

    /** The kept rows at the page's edge (newest last, or oldest first), when every segment they are in was read; else null. */
    private fun edgeRows(old: Index, loaded: Map<Seg, List<ReaderMessageRow>>, n: Int, older: Boolean): List<ReaderMessageRow>? {
        if (n == 0) return emptyList()
        val order = if (older) old.segs else old.segs.asReversed()
        val out = ArrayList<ReaderMessageRow>()
        for (s in order) {
            val rows = loaded[s] ?: return null
            if (older) out.addAll(rows) else out.addAll(0, rows)
            if (out.size >= n) break
        }
        if (out.size < n) return null
        return if (older) out.take(n) else out.takeLast(n)
    }

    private fun commit(key: String, old: Index?, rows: List<Pending>, hasOlder: Boolean): Index = commitParts(key, old, rows, hasOlder)

    /** Writes the new segments ([Pending] parts), then the index naming the new order, then removes the segments it no longer names. */
    private fun commitParts(key: String, old: Index?, parts: List<Any>, hasOlder: Boolean): Index {
        val d = dir(key)
        if (!d.isDirectory && !d.mkdirs() && !d.isDirectory) error("no directory for the live mirror")
        var next = old?.next ?: 1L
        val segs = ArrayList<Seg>()
        for (part in parts) when (part) {
            is Seg -> segs += part
            is Pending -> for (chunk in if (part.oldestEdge) bounded(part.rows.asReversed()).map { it.asReversed() }.asReversed() else bounded(part.rows)) {
                val name = "s$next.json"; next++
                val text = JSONObject().put("v", 1).put("rows", JSONArray().apply { chunk.forEach { put(it.toJson()) } }).toString()
                AtomicFiles.replace(File(d, name), text)
                segs += Seg(name, chunk.size, chunk.minOf { it.rowId }, chunk.maxOf { it.rowId }, text.length)
            }
        }
        val index = JSONObject().put("v", 2).put("key", key).put("has_older", hasOlder).put("next", next).put("segs", JSONArray().apply {
            segs.forEach { s -> put(JSONObject().put("n", s.name).put("c", s.count).put("a", s.min).put("b", s.max).put("z", s.bytes)) }
        })
        AtomicFiles.replace(indexFile(key), index.toString())
        // The new index is in place: segments it does not name (this write's predecessors, or any an interrupted write left) leave.
        val named = segs.mapTo(HashSet()) { it.name }
        d.listFiles().orEmpty().filter { it.isFile && SEGMENT.matches(it.name) && it.name !in named }.forEach { it.delete() }
        return Index(hasOlder, next, segs)
    }

    /** [rows] in segment-sized chunks (by count and by serialized size). */
    private fun bounded(rows: List<ReaderMessageRow>): List<List<ReaderMessageRow>> {
        val out = ArrayList<List<ReaderMessageRow>>()
        var chunk = ArrayList<ReaderMessageRow>(); var bytes = 0
        for (row in rows) {
            val size = row.toJson().toString().length
            if (chunk.isNotEmpty() && (chunk.size >= SEG_ROWS || bytes + size > SEG_BYTES)) { out += chunk; chunk = ArrayList(); bytes = 0 }
            chunk += row; bytes += size
        }
        if (chunk.isNotEmpty()) out += chunk
        return out
    }

    companion object {
        const val SEG_ROWS = 100
        const val SEG_BYTES = 256 * 1024
        private const val INDEX = "index.json"
        private val SEGMENT = Regex("s\\d+\\.json")
    }
}
