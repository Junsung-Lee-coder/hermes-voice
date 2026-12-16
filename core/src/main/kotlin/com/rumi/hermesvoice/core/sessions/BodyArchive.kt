package com.rumi.hermesvoice.core.sessions

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.SuppressedRow
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.TreeMap
import java.util.TreeSet
import org.json.JSONArray
import org.json.JSONObject

/**
 * R99/R102 (Owner94/95): every ordinary message this device showed, kept on its own private disk with no conversation, count, size or age
 * bound, under the stable account namespace: the same account signed in again sees it, another account never does. Display only: no
 * registry, token, alias, acceptance, receive cursor, read state or notification state lives here, and nothing here is ever sent.
 *
 * Each app keeps it in its private no-backup storage ([FileBodyArchive]), apart from every Live file. Every call runs on an IO thread; a
 * storage failure returns false/null and never throws to its caller.
 */
interface BodyArchive {
    /**
     * What is kept of one conversation below a row id: [messages] ascending by row id (the newest ones asked for), [rawIds] every raw row id
     * this device saw from the oldest of [messages] upward (shown or not, as the server's pages named them), [older] whether rows older than
     * [messages] are kept too, [ended] whether the server said nothing is older than the oldest kept row, and [returned] the raw offset of
     * the oldest of [messages] counted from the newest kept raw row (the older-page cursor of a reader that shows them).
     * C136 (audit129 A04): a window below a row id (an older page) names no [rawIds] (empty): it reads only its own buckets and counts the
     * newer raw rows for [returned] without reading them; the newest window ([below] = [Long.MAX_VALUE]) still names them.
     */
    data class Window(val messages: List<HistoryMessage>, val rawIds: List<Long>, val older: Boolean, val ended: Boolean, val returned: Int)

    /** The newest [limit] kept rows of [session] below [below] (exclusive), or null when none is kept or the store cannot be read. */
    fun window(ns: String, session: String, below: Long = Long.MAX_VALUE, limit: Int): Window?

    /** How many rows of [session] are kept (0 when none or unreadable). */
    fun count(ns: String, session: String): Int

    /**
     * One authoritative page of [session] as a reader showed it. Its rows are kept or replaced by row id; a kept row inside the page's raw
     * range that the page no longer shows (named internal, hidden or removed by the server) and an older copy of one of its messages under
     * another row id leave. [newest] marks the newest page (its [returned] is the conversation's newest raw count).
     */
    fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean): Boolean

    /**
     * R124 (R121 F11): as [putPage], with the rows the server named hidden on this page by their trusted identity ([hidden]: row id and
     * message uid, never their words). Each leaves wherever it is kept, inside the page's raw range or not, so it never comes back from disk.
     */
    fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean,
        hidden: List<SuppressedRow>): Boolean = putPage(ns, session, messages, rawIds, returned, hasOlder, newest)

    /** One message this device received outside a page (a reply it alerted): kept or replaced by row id, nothing else changes. */
    fun putRow(ns: String, session: String, message: HistoryMessage): Boolean

    /** R124: several messages received outside a page (a mirror's rows), kept or replaced by row id in one write. */
    fun putRows(ns: String, session: String, messages: List<HistoryMessage>): Boolean = messages.all { putRow(ns, session, it) }

    /** Every kept row of [session] leaves (the server removed the conversation or it is no longer this account's). */
    fun forget(ns: String, session: String): Boolean

    /** Everything kept here leaves, for every account (the user's own "Delete chat messages"); false when it could not be removed. */
    fun clear(): Boolean
}

/** R111: small whole-file records written beside their target and moved over it, so a reader never sees half of one. */
object AtomicFiles {
    /** The whole record, or null when there is none. A read that meets a replace in progress (some platforms refuse to open a file that
     *  is being moved over) is tried again a few times. */
    fun read(file: File): String? {
        var attempt = 0
        while (true) {
            if (!file.isFile) return null
            try {
                return file.readText(Charsets.UTF_8)
            } catch (error: java.io.IOException) {
                if (!file.exists()) return null
                if (++attempt >= ATTEMPTS) throw error
                Thread.sleep(10L * attempt)
            }
        }
    }

    /** C136 (audit129 A01): the new record is written whole and synced beside [target] before it is moved over it, and the move itself is
     *  then made durable in its directory where the platform allows that ([syncDirectory]). */
    fun replace(target: File, text: String) {
        val parent = target.absoluteFile.parentFile
        if (!makeDirs(parent)) error("no directory for a store file")
        val temp = File(parent, target.name + ".tmp")
        write(temp, text.toByteArray(Charsets.UTF_8), true)
        try { move(temp, target) } catch (error: Exception) { temp.delete(); throw error }
        syncDirectory(parent)
    }

    /** [bytes] written whole (a directory standing at [file] refuses it); with [sync], also synced to the device before this returns. */
    fun write(file: File, bytes: ByteArray, sync: Boolean = false) {
        FileOutputStream(file).use { out -> out.write(bytes); if (sync) out.fd.sync() }
    }

    /**
     * C136 (A01): the directory entries of [dir] (a file created, moved over or removed in it) synced to the device, where the platform can
     * open a directory for that (Linux and Android can; a platform that cannot, such as Windows, refuses it and its own file system orders the
     * entries). A refusal is not a write failure: every file written before it is already synced.
     */
    fun syncDirectory(dir: File) {
        try {
            java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Not available for a directory on this platform.
        }
    }

    /**
     * C138 (review137 F7): [dir] made, with each missing ancestor, outermost first; after each one is created, the directory that holds it
     * has its entries synced ([syncDirectory]) before the next one is made inside it. So a new account or store root directory is on the
     * device in its parent before anything written in it is. True when [dir] is a directory afterwards; one that already is changes nothing.
     */
    fun makeDirs(dir: File): Boolean {
        if (dir.isDirectory) return true
        val missing = ArrayList<File>()
        var next: File? = dir.absoluteFile
        while (next != null && !next.isDirectory) { missing += next; next = next.parentFile }
        for (made in missing.asReversed()) {
            if (!made.mkdir() && !made.isDirectory) return false
            made.parentFile?.let(::syncDirectory)
        }
        return dir.isDirectory
    }

    /** [from] moved over [to] as one file system step where the platform has one; a reader holding [to] open is waited for briefly. */
    fun move(from: File, to: File) {
        var attempt = 0
        while (true) {
            try {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (error: java.nio.file.FileSystemException) {
                // A reader holding the target open at this instant (on some platforms) refuses the move: tried again a few times.
                if (++attempt >= ATTEMPTS) throw error
                Thread.sleep(10L * attempt)
            }
        }
    }

    private const val ATTEMPTS = 5
}

/**
 * R111/R124: [BodyArchive] in app-private files under [root]. One directory per account and conversation, named by a short digest (no account
 * or session text in a path); rows in buckets of [BUCKET] row ids, so a page rewrites only the buckets it touches and a reader opening a
 * conversation reads only its newest buckets; one small meta record per conversation (the newest page's raw count, whether the server's
 * oldest row is kept, the row count, the lowest kept row); and the stable message uids' rows in a sharded index (`ix/`) whose files split
 * when they grow, so no file holds a share of every kept message (R121 F04).
 *
 * R124 (R121 F07): one write of several files of a conversation is one transaction. Every new file is first written whole and synced beside
 * its target; only then is a small commit record ([TXN]) put in place in one atomic step; the files are then moved over their targets and the
 * record removed. A write refused before the commit record changes nothing (its temporary files are dropped); one interrupted after it is
 * completed by the next access (also in a new process). [clear] removes [root] itself, so no file or fragment of a deleted message stays.
 * Calls are serialized here; a damaged or unreadable record is a failure (false/null), never a silent empty success.
 */
class FileBodyArchive(private val root: File) : BodyArchive {
    private class Meta(var newest: Int = 0, var ended: Boolean = false, var count: Int = 0, var floor: Long? = null,
        /** Only an earlier build's record carries the uids itself; they move into the index with the next write. */
        val legacyUids: HashMap<String, Long> = HashMap(),
        /** C136 (audit129 A04): how many raw row ids each bucket holds, by bucket; null in an earlier build's record (rebuilt once, by the
         *  next write). An older window counts the raw rows above its own buckets from here instead of reading every newer bucket. */
        var rawCounts: TreeMap<Long, Int>? = null)

    private class Bucket(val rows: TreeMap<Long, HistoryMessage> = TreeMap(), val raws: TreeSet<Long> = TreeSet())

    /** The one monitor and recovery record of [root] in this process, shared by every object over the same files (an application object made
     *  while an earlier one still writes never interleaves a write with its recovery or reads). */
    private val shared: SharedArchiveState = SHARED.computeIfAbsent(root.absoluteFile.normalize().path) { SharedArchiveState() }

    /** Conversation directories already brought to a committed state in this process (no recovery owed). */
    private val clean: HashSet<String> get() = shared.clean

    private inline fun <T> guarded(fallback: T, block: () -> T): T = synchronized(shared) {
        try { block() } catch (_: Exception) { fallback }
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun dir(ns: String, session: String) = File(File(root, digest("account|$ns")), digest("conversation|$session"))

    private fun bucketOf(rowId: Long): Long = Math.floorDiv(rowId, BUCKET)

    private fun bucketName(b: Long) = "r$b.json"

    private fun buckets(d: File): List<Long> =
        d.listFiles().orEmpty().mapNotNull { f -> NAME.matchEntire(f.name)?.groupValues?.get(1)?.toLongOrNull() }.sorted()

    // ── transactions ─────────────────────────────────────────────────────────────────────────

    /**
     * Brings [d] to its last committed state once per process: a committed transaction is completed, an uncommitted one dropped. The commit
     * record is written in place and stays (marked done), so a write never makes it appear and vanish; one that is not whole (its write was
     * cut short) is a transaction that never committed: nothing of it was applied, since applying starts only after the record is whole.
     */
    private fun settle(d: File) {
        if (d.path in clean) return
        if (d.isDirectory) {
            val marker = File(d, TXN)
            if (marker.isFile) {
                val record = runCatching { JSONObject(AtomicFiles.read(marker) ?: "") }.getOrNull()
                val files = record?.takeIf { it.optInt("v") == 1 && !it.optBoolean("done") }?.optJSONArray("files")
                if (files != null) {
                    for (i in 0 until files.length()) {
                        val f = files.getJSONObject(i)
                        val name = f.getString("n")
                        require(SAFE.matches(name))
                        val target = File(d, name)
                        if (f.optBoolean("d")) {
                            if (target.exists() && !target.delete() && target.exists()) error("store file not removed")
                        } else {
                            val temp = File(d, name + TMP)
                            if (temp.isFile) AtomicFiles.move(temp, target)
                        }
                    }
                    syncEntries(d)
                }
                if (record == null || files != null) AtomicFiles.write(marker, DONE, true)
            }
            // Temporary files of a write that never committed: files only (a directory there is never this store's).
            for (dir in listOf(d, File(d, INDEX))) dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(TMP) }.forEach { it.delete() }
        }
        clean += d.path
    }

    /** C136 (A01): the directory entries of the conversation and of its index synced (files created, moved or removed there). */
    private fun syncEntries(d: File) {
        AtomicFiles.syncDirectory(d)
        File(d, INDEX).takeIf { it.isDirectory }?.let(AtomicFiles::syncDirectory)
    }

    /**
     * One transaction over files of [d] by relative name: content to write, or null to remove. C136 (audit129 A01): every staged file is
     * written whole and synced, their directory entries synced, and only then is the commit record written and synced; the moves that
     * apply it are synced in their directories before the record is marked done (also synced). So a commit record on the device always
     * names staged files that are on the device too, whatever ends the process.
     */
    private fun commitFiles(d: File, writes: Map<String, String?>) {
        if (writes.isEmpty()) return
        // C138 (review137 F7): a new account or conversation directory (and the store root itself) is synced in its parent first.
        if (!AtomicFiles.makeDirs(d)) error("no directory for a conversation")
        clean -= d.path
        val temps = ArrayList<File>()
        try {
            for ((name, text) in writes) {
                if (text == null) continue
                val temp = File(d, name + TMP)
                val parent = temp.parentFile
                if (!AtomicFiles.makeDirs(parent)) error("no directory for a store file")
                AtomicFiles.write(temp, text.toByteArray(Charsets.UTF_8), true)
                temps += temp
            }
            syncEntries(d)
            val record = JSONObject().put("v", 1).put("files", JSONArray().apply {
                writes.forEach { (name, text) -> put(JSONObject().put("n", name).put("d", text == null)) }
            })
            // The commit: the record written whole in place and synced (see [settle] for one that is not whole).
            AtomicFiles.write(File(d, TXN), record.toString().toByteArray(Charsets.UTF_8), true)
            AtomicFiles.syncDirectory(d)
        } catch (error: Exception) {
            // Refused before the commit record: nothing of this write is applied, and its temporary files go.
            temps.forEach { runCatching { if (it.isFile) it.delete() } }
            clean += d.path
            throw error
        }
        // Committed. Applying it now; whatever this cannot finish, the next access completes from the commit record.
        try {
            for ((name, text) in writes) {
                val target = File(d, name)
                if (text == null) { if (target.exists() && !target.delete() && target.exists()) error("store file not removed") }
                else AtomicFiles.move(File(d, name + TMP), target)
            }
            syncEntries(d)
            AtomicFiles.write(File(d, TXN), DONE, true)
            clean += d.path
        } catch (_: Exception) {
            clean -= d.path
        }
    }

    // ── records ──────────────────────────────────────────────────────────────────────────────

    private fun readMeta(d: File): Meta {
        val raw = AtomicFiles.read(File(d, META)) ?: return Meta()
        val j = JSONObject(raw)
        val v = j.optInt("v")
        require(v == 1 || v == 2)
        val legacy = HashMap<String, Long>()
        if (v == 1) j.optJSONObject("uids")?.let { u -> u.keys().forEach { k -> legacy[k] = u.getLong(k) } }
        val counts = j.optJSONObject("rc")?.let { rc -> TreeMap<Long, Int>().also { out -> rc.keys().forEach { k -> out[k.toLong()] = rc.getInt(k) } } }
        return Meta(j.optInt("newest"), j.optBoolean("ended"), j.optInt("count"), if (j.has("floor")) j.getLong("floor") else null, legacy, counts)
    }

    private fun metaText(m: Meta): String {
        val j = JSONObject().put("v", 2).put("newest", m.newest).put("ended", m.ended).put("count", m.count)
        m.floor?.let { j.put("floor", it) }
        m.rawCounts?.let { counts -> j.put("rc", JSONObject().apply { counts.forEach { (b, n) -> put(b.toString(), n) } }) }
        return j.toString()
    }

    private fun readBucket(d: File, b: Long): Bucket {
        val raw = AtomicFiles.read(File(d, bucketName(b))) ?: return Bucket()
        val j = JSONObject(raw)
        require(j.optInt("v") == 1)
        val out = Bucket()
        val rows = j.getJSONArray("rows")
        for (i in 0 until rows.length()) {
            val r = rows.getJSONObject(i)
            val m = HistoryMessage(r.getLong("id"), r.getString("role"), r.getString("text"), r.optDouble("ts", 0.0).takeIf { it.isFinite() } ?: 0.0,
                r.optBoolean("truncated"), r.optString("uid"), if (r.isNull("finish") || !r.has("finish")) null else r.getString("finish"), r.optBoolean("tools"))
            out.rows[m.rowId] = m
        }
        val raws = j.optJSONArray("raws") ?: JSONArray()
        for (i in 0 until raws.length()) out.raws += raws.getLong(i)
        return out
    }

    /** The bucket's new content, or null when it holds nothing any more (its file is removed). */
    private fun bucketText(bucket: Bucket): String? {
        if (bucket.rows.isEmpty() && bucket.raws.isEmpty()) return null
        val rows = JSONArray()
        for (m in bucket.rows.values) rows.put(JSONObject().put("id", m.rowId).put("role", m.role).put("text", m.text)
            .put("ts", m.timestamp.takeIf { it.isFinite() } ?: 0.0).put("truncated", m.truncated).put("uid", m.messageUid)
            .put("finish", m.finishReason ?: JSONObject.NULL).put("tools", m.hasToolCalls))
        return JSONObject().put("v", 1).put("rows", rows).put("raws", JSONArray(bucket.raws.toList())).toString()
    }

    /**
     * The stable message uids of one conversation and their rows, sharded by the uid's digest: a leaf file holds at most [MAX_LEAF] uids;
     * a fuller one becomes a split marker over sixteen leaves one hex digit deeper. Lookups and changes read only the leaves on their paths.
     * Loaded per operation; [writes] returns the leaves it changed.
     */
    private inner class UidIndex(private val d: File) {
        private inner class Leaf(var split: Boolean, val entries: TreeMap<String, Long>)
        private val loaded = HashMap<String, Leaf>()
        private val touched = LinkedHashSet<String>()

        private fun name(prefix: String) = "$INDEX/u$prefix.json"

        private fun leaf(prefix: String): Leaf = loaded.getOrPut(prefix) {
            val raw = AtomicFiles.read(File(d, name(prefix)))
            if (raw == null) Leaf(false, TreeMap()) else {
                val j = JSONObject(raw)
                require(j.optInt("v") == 1)
                val entries = TreeMap<String, Long>()
                j.optJSONObject("uids")?.let { u -> u.keys().forEach { k -> entries[k] = u.getLong(k) } }
                Leaf(j.optBoolean("split"), entries)
            }
        }

        private fun holderOf(uid: String): String {
            val h = hash(uid)
            var prefix = ""
            while (leaf(prefix).split) prefix += h[prefix.length]
            return prefix
        }

        fun get(uid: String): Long? = leaf(holderOf(uid)).entries[uid]

        fun put(uid: String, rowId: Long) {
            val prefix = holderOf(uid)
            val l = leaf(prefix)
            if (l.entries.put(uid, rowId) != rowId) touched += prefix
            if (l.entries.size > MAX_LEAF) split(prefix)
        }

        fun remove(uid: String, rowId: Long) {
            val prefix = holderOf(uid)
            val l = leaf(prefix)
            if (l.entries[uid] == rowId) { l.entries.remove(uid); touched += prefix }
        }

        private fun split(prefix: String) {
            val parent = leaf(prefix)
            if (prefix.length >= 64) return
            val moved = TreeMap(parent.entries)
            parent.entries.clear(); parent.split = true; touched += prefix
            for (digit in HEX) { val child = prefix + digit; loaded[child] = Leaf(false, TreeMap()); touched += child }
            for ((uid, rowId) in moved) {
                val child = prefix + hash(uid)[prefix.length]
                loaded.getValue(child).entries[uid] = rowId
            }
            for (digit in HEX) { val child = prefix + digit; if (loaded.getValue(child).entries.size > MAX_LEAF) split(child) }
        }

        fun writes(): Map<String, String?> = touched.associate { prefix ->
            val l = loaded.getValue(prefix)
            name(prefix) to JSONObject().put("v", 1).put("split", l.split).put("uids", JSONObject(l.entries as Map<*, *>)).toString()
        }
    }

    // ── reads ────────────────────────────────────────────────────────────────────────────────

    override fun window(ns: String, session: String, below: Long, limit: Int): BodyArchive.Window? = guarded(null) {
        val d = dir(ns, session)
        if (!d.isDirectory) return@guarded null
        settle(d)
        val meta = readMeta(d)
        val all = buckets(d)
        val loaded = HashMap<Long, Bucket>()
        val newestFirst = ArrayList<HistoryMessage>()
        val top = if (below == Long.MAX_VALUE) Long.MAX_VALUE else bucketOf(below - 1)
        for (b in all.filter { it <= top }.sortedDescending()) {
            val bucket = readBucket(d, b).also { loaded[b] = it }
            for (m in bucket.rows.descendingMap().values) if (m.rowId < below && newestFirst.size < limit.coerceAtLeast(1)) newestFirst += m
            if (newestFirst.size >= limit.coerceAtLeast(1)) break
        }
        if (newestFirst.isEmpty()) return@guarded null
        val rows = newestFirst.asReversed().toList()
        val floor = rows.first().rowId
        val older = (meta.floor ?: floor) < floor
        val counts = meta.rawCounts
        if (below != Long.MAX_VALUE && counts != null) {
            // C136 (audit129 A04): an older window reads only its own buckets. The raw rows above them are counted from the meta record's
            // per-bucket counts (the same number the newer buckets' files hold), so a reader walking up reads a bounded few files per page.
            var raws = 0L
            for (b in all.filter { it >= bucketOf(floor) }) {
                val mine = loaded[b]
                raws += mine?.raws?.count { it >= floor }?.toLong() ?: (counts[b] ?: 0).toLong()
            }
            val total = raws.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return@guarded BodyArchive.Window(rows, emptyList(), older, meta.ended, if (total >= meta.newest) total else meta.newest)
        }
        val raw = ArrayList<Long>()
        for (b in all.filter { it >= bucketOf(floor) }) (loaded[b] ?: readBucket(d, b)).raws.filterTo(raw) { it >= floor }
        raw.sortDescending()
        val returned = if (raw.size >= meta.newest) raw.size else meta.newest
        BodyArchive.Window(rows, if (raw.size == returned) raw else emptyList(), older, meta.ended, returned)
    }

    override fun count(ns: String, session: String): Int = guarded(0) {
        val d = dir(ns, session)
        if (!d.isDirectory) return@guarded 0
        settle(d)
        readMeta(d).count
    }

    // ── writes ───────────────────────────────────────────────────────────────────────────────

    /** One write's working set: the meta record, the buckets and index leaves it read, and what it changes. */
    private inner class Change(val d: File) {
        val meta = readMeta(d)
        val index = UidIndex(d)
        val touched = HashMap<Long, Bucket>()
        init {
            // An earlier build's uids move into the index with this write.
            if (meta.legacyUids.isNotEmpty()) { meta.legacyUids.forEach { (uid, rowId) -> index.put(uid, rowId) }; meta.legacyUids.clear() }
            // C136 (A04): an earlier build's record has no per-bucket raw counts: counted once here, from every bucket, and kept from now on.
            if (meta.rawCounts == null) meta.rawCounts = TreeMap<Long, Int>().also { counts ->
                for (b in buckets(d)) readBucket(d, b).raws.size.takeIf { it > 0 }?.let { counts[b] = it }
            }
        }
        fun bucket(b: Long) = touched.getOrPut(b) { readBucket(d, b) }
        fun remove(rowId: Long) {
            val gone = bucket(bucketOf(rowId)).rows.remove(rowId) ?: return
            meta.count = (meta.count - 1).coerceAtLeast(0)
            if (gone.messageUid.isNotBlank()) index.remove(gone.messageUid, rowId)
        }
        fun keep(m: HistoryMessage) {
            // An earlier copy of this message under another row id is the same message moved: only this copy stays.
            if (m.messageUid.isNotBlank()) index.get(m.messageUid)?.takeIf { it != m.rowId }?.let { old -> remove(old) }
            if (bucket(bucketOf(m.rowId)).rows.put(m.rowId, m) == null) meta.count += 1
            if (m.messageUid.isNotBlank()) index.put(m.messageUid, m.rowId)
        }
        /** The lowest kept row id after this write ([touched] buckets are current; others are read from disk, lowest first). */
        fun lowest(): Long? {
            for (b in (buckets(d) + touched.keys).distinct().sorted()) {
                val rows = (touched[b] ?: readBucket(d, b)).rows
                if (rows.isNotEmpty()) return rows.firstKey()
            }
            return null
        }
        fun commit() {
            meta.floor = lowest()
            val writes = LinkedHashMap<String, String?>()
            val counts = meta.rawCounts ?: TreeMap<Long, Int>().also { meta.rawCounts = it }
            for ((b, bucket) in touched) {
                val text = bucketText(bucket)
                if (text != null || File(d, bucketName(b)).exists()) writes[bucketName(b)] = text
                if (bucket.raws.isEmpty()) counts.remove(b) else counts[b] = bucket.raws.size
            }
            writes.putAll(index.writes())
            writes[META] = metaText(meta)
            commitFiles(d, writes)
        }
    }

    override fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean): Boolean =
        putPage(ns, session, messages, rawIds, returned, hasOlder, newest, emptyList())

    override fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean,
        hidden: List<SuppressedRow>): Boolean = guarded(false) {
        val d = dir(ns, session)
        settle(d)
        val change = Change(d)
        val before = change.meta.floor
        val ids = rawIds.ifEmpty { messages.map { it.rowId } }
        if (ids.isNotEmpty()) {
            val low = ids.min(); val high = ids.max()
            val shown = messages.mapTo(HashSet()) { it.rowId }
            // Rows inside this page's raw range that it no longer shows leave (named internal, hidden or removed by the server).
            for (b in buckets(d).filter { it in bucketOf(low)..bucketOf(high) })
                for (rowId in change.bucket(b).rows.keys.filter { it in low..high && it !in shown }) change.remove(rowId)
        }
        // R124 (R121 F11): rows the server named hidden, by their trusted identity, wherever they are kept.
        for (h in hidden) {
            val kept = change.bucket(bucketOf(h.rowId)).rows[h.rowId]
            if (kept != null && (h.uid.isBlank() || kept.messageUid.isBlank() || kept.messageUid == h.uid)) change.remove(h.rowId)
            if (h.uid.isNotBlank()) change.index.get(h.uid)?.let { rowId -> change.remove(rowId) }
        }
        for (m in messages) change.keep(m)
        for (raw in rawIds) change.bucket(bucketOf(raw)).raws += raw
        if (newest) change.meta.newest = returned
        val low = ids.minOrNull()
        // Whether the server has rows older than the oldest kept one is decided by the page that reaches down to it.
        if (low != null && (before == null || low <= before)) change.meta.ended = !hasOlder
        change.commit()
        true
    }

    override fun putRow(ns: String, session: String, message: HistoryMessage): Boolean = putRows(ns, session, listOf(message))

    override fun putRows(ns: String, session: String, messages: List<HistoryMessage>): Boolean = guarded(false) {
        if (messages.isEmpty()) return@guarded true
        val d = dir(ns, session)
        settle(d)
        val change = Change(d)
        for (m in messages) change.keep(m)
        change.commit()
        true
    }

    override fun forget(ns: String, session: String): Boolean = guarded(false) {
        val d = dir(ns, session)
        clean -= d.path
        d.deleteRecursively() || !d.exists()
    }

    override fun clear(): Boolean = guarded(false) {
        clean.clear()
        root.deleteRecursively()
        !root.exists()
    }

    companion object {
        /** Row ids per bucket file. */
        const val BUCKET = 128L
        /** Uids per index file before it splits. */
        const val MAX_LEAF = 256
        private const val META = "meta.json"
        private const val TXN = "txn.json"
        private const val TMP = ".tmp"
        private const val INDEX = "ix"
        private const val HEX = "0123456789abcdef"
        private val NAME = Regex("r(-?\\d+)\\.json")
        private val SAFE = Regex("(ix/u[0-9a-f]{0,64}|r-?\\d+|meta)\\.json")

        /** The commit record once its transaction is applied. */
        private val DONE = "{\"v\":1,\"done\":true}".toByteArray(Charsets.UTF_8)

        /** Per store directory of this process (see [shared]). */
        private val SHARED = java.util.concurrent.ConcurrentHashMap<String, SharedArchiveState>()
    }
}

/** The monitor and recovery record one [FileBodyArchive] directory has in this process. */
private class SharedArchiveState { val clean = HashSet<String>() }
