package com.rumi.hermesvoice.phone

import android.util.Log
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.SuppressedRow
import com.rumi.hermesvoice.core.sessions.AtomicFiles
import com.rumi.hermesvoice.core.sessions.BodyArchive
import com.rumi.hermesvoice.core.sessions.FileBodyArchive
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * R99/R102 (Owner94/95): this phone's private durable store of the ordinary chat it showed, in its own directory [root] under no-backup
 * storage (never in a backup or device transfer), apart from every Live file.
 *
 * - Shown messages ([BodyArchive], [FileBodyArchive] in `bodies/`): every message of every conversation, under the stable account
 *   namespace, with no count, size or age bound.
 * - Kept typed requests ([KeptSend], one file each in `sends/`): a typed message shown as a provisional bubble or failed row, with its id,
 *   words, attachment references and state, so a new process shows it again; never sent again on its own. R124 (R121 F02): an attachment's
 *   bytes are kept beside it (`files/`) only as this phone's temporary copy, until the conversation's own row carries the message.
 * - New chat records ([KeptTurn] in `turns/`, [KeptLine] in `lines/`): every New chat request with its phase and the router's words, and
 *   every outcome line with whether a screen said it (R124, R121 F01: durable until the user's own delete).
 *
 * R111/R124: plain app-private files replaced atomically, no database (a database file could not be opened under the native test runner's
 * long paths); one small file per record, so no file grows with the number kept (R121 F04), and a store of an earlier build (one file of
 * each kind) is split into them once. A write the disk refuses is tried again a few times ([WRITE_ATTEMPTS], bounded; never a resend) and
 * then reported as false. [clear] removes [root] itself. Every call is serialized here; callers run it off the main thread.
 */
class MessageArchive(private val root: File) : BodyArchive {
    /** An attachment of a kept request: its name, type and size; [stored] when this phone's temporary copy of its bytes is kept. */
    data class KeptAttachment(val name: String, val mime: String, val size: Long, val stored: Boolean = false)

    /** A typed request kept on disk: [stable] the account, [generation] the sign-in it was sent under, [state] one of [PENDING],
     *  [ACCEPTED], [DELIVERED], [UNCERTAIN] or [NOT_SENT]. */
    data class KeptSend(val id: Long, val stable: String, val generation: String?, val session: String, val text: String, val state: String,
        val reason: String = "", val label: String? = null, val baseline: Long = 0L, val attachments: List<KeptAttachment> = emptyList())

    /** A New chat request kept for its account: its words, the router's reply or what became of it, and its [phase]. C136 (audit129 A02):
     *  [dismissed] once the user dismissed its offer: the request stays kept with its words, and is never offered or sent again. */
    data class KeptTurn(val id: Long, val stable: String, val generation: String?, val text: String, val reply: String?,
        val phase: String = "NOT_SENT", val dismissed: Boolean = false)

    /** An outcome line of a New chat request; [said] once a screen said it. */
    data class KeptLine(val seq: Long, val stable: String, val generation: String?, val line: String, val said: Boolean = false)

    /** C136 (audit129 A04): one entry of a small index: a kept request's id (or an outcome line's seq) and its owner, never its words. */
    data class PendingRef(val id: Long, val stable: String, val generation: String?)

    private val bodies = FileBodyArchive(File(root, "bodies"))
    private val sendsDir = File(root, "sends")
    /** C136 (A02): typed requests the user dismissed: kept with their words, apart from the ones a new process offers again. */
    private val dismissedSendsDir = File(sendsDir, "dismissed")
    private val turnsDir = File(root, "turns")
    private val linesDir = File(root, "lines")
    private val filesDir = File(root, "files")
    /** C136 (A04): the New chat requests still offered (NOT_SENT, not dismissed) and the outcome lines not yet said, by id and owner only:
     *  a new process reads these small indexes, and the words of only those it shows, instead of every record ever kept. */
    private val pendingTurnsIndex = File(turnsDir, "pending.idx")
    private val unsaidLinesIndex = File(linesDir, "unsaid.idx")
    private val legacySends = File(root, "sends.json")
    private val legacyTurns = File(root, "turns.json")
    private val legacyLines = File(root, "lines.json")
    @Volatile private var migrated = false
    private var nextLine = -1L

    private inline fun <T> read(fallback: T, block: () -> T): T = synchronized(this) {
        try { runCatching { migrate() }; block() } catch (error: Exception) { Log.w(TAG, "message store read failed type=${error.javaClass.simpleName}"); fallback }
    }

    /** One write, tried again a few times when the disk refuses it; false when it still could not be made. */
    private inline fun write(block: () -> Unit): Boolean = synchronized(this) {
        var attempt = 0
        var done = false
        while (!done) {
            try {
                runCatching { migrate() }; block()
                done = true
            } catch (error: Exception) {
                if (++attempt >= WRITE_ATTEMPTS) {
                    Log.w(TAG, "message store write failed type=${error.javaClass.simpleName} attempts=$attempt")
                    break
                }
                Thread.sleep(RETRY_MS * attempt)
            }
        }
        done
    }

    private fun legacyItems(file: File): List<JSONObject> = AtomicFiles.read(file)?.let { raw ->
        val j = JSONObject(raw); require(j.optInt("v") == 1); j.getJSONArray("items").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    }.orEmpty()

    /** An earlier build's one-file stores are split into one file per record, once; each legacy file goes only after all its records are in place. */
    private fun migrate() {
        if (migrated) return
        for ((file, dir, key) in listOf(Triple(legacySends, sendsDir, "id"), Triple(legacyTurns, turnsDir, "id"), Triple(legacyLines, linesDir, "seq"))) {
            if (!file.isFile) continue
            // C136 (A04): records added here are not in an index yet: the index is rebuilt from the records at its next read.
            listOf(pendingTurnsIndex, unsaidLinesIndex).filter { it.parentFile == dir }.forEach { if (it.exists() && !it.delete() && it.exists()) error("index not reset") }
            for (item in legacyItems(file)) {
                val target = File(dir, "${item.getLong(key)}.json")
                if (!target.exists()) AtomicFiles.replace(target, item.toString())
            }
            if (!file.delete() && file.exists()) error("legacy store not removed")
        }
        migrated = true
    }

    private fun records(dir: File): List<JSONObject> = dir.listFiles().orEmpty()
        .filter { it.isFile && RECORD.matches(it.name) }
        .mapNotNull { f -> runCatching { JSONObject(AtomicFiles.read(f) ?: return@mapNotNull null) }.getOrNull() }

    /** One kept record by id, or null when there is none (a damaged one is null too: it is never offered or shown from here). */
    private fun record(dir: File, id: Long): JSONObject? = AtomicFiles.read(File(dir, "$id.json"))?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }

    // ── C136 (audit129 A04): small owner indexes, so a new process reads ids and owners, not every kept body ───────────────────

    private fun readIndex(file: File): LinkedHashMap<Long, PendingRef>? {
        val raw = AtomicFiles.read(file) ?: return null
        val j = JSONObject(raw)
        require(j.optInt("v") == 1)
        val items = j.getJSONArray("items")
        val out = LinkedHashMap<Long, PendingRef>()
        for (i in 0 until items.length()) {
            val a = items.getJSONArray(i)
            out[a.getLong(0)] = PendingRef(a.getLong(0), a.getString(1), if (a.isNull(2)) null else a.getString(2))
        }
        return out
    }

    private fun writeIndex(file: File, items: Map<Long, PendingRef>) {
        val array = JSONArray()
        for (ref in items.values.sortedBy { it.id }) array.put(JSONArray().put(ref.id).put(ref.stable).put(ref.generation ?: JSONObject.NULL))
        AtomicFiles.replace(file, JSONObject().put("v", 1).put("items", array).toString())
    }

    /** The index at [file], or (absent: an earlier build, or records just migrated) rebuilt once from every record of [dir] that [member]
     *  admits, and written. A directory with no records gets no index file. */
    private fun index(file: File, dir: File, member: (JSONObject) -> PendingRef?): LinkedHashMap<Long, PendingRef> {
        // A damaged index is rebuilt from the records (they, not the index, hold what is kept).
        runCatching { readIndex(file) }.getOrNull()?.let { return it }
        val rebuilt = LinkedHashMap<Long, PendingRef>()
        records(dir).mapNotNull { runCatching { member(it) }.getOrNull() }.sortedBy { it.id }.forEach { rebuilt[it.id] = it }
        if (dir.isDirectory && recordIds(dir).isNotEmpty()) runCatching { writeIndex(file, rebuilt) }
        return rebuilt
    }

    private fun turnMember(j: JSONObject): PendingRef? =
        if (j.optString("phase", "NOT_SENT") == "NOT_SENT" && !j.optBoolean("dismissed")) PendingRef(j.getLong("id"), j.getString("stable"), j.text("generation")) else null

    private fun lineMember(j: JSONObject): PendingRef? =
        if (!j.optBoolean("said")) PendingRef(j.getLong("seq"), j.getString("stable"), j.text("generation")) else null

    private fun pendingTurnIndex() = index(pendingTurnsIndex, turnsDir, ::turnMember)
    private fun unsaidLineIndex() = index(unsaidLinesIndex, linesDir, ::lineMember)

    /** [ref] in (non-null) or [id] out of the index at [file]; the index file is rewritten only when that changes it. */
    private fun updateIndex(file: File, current: LinkedHashMap<Long, PendingRef>, id: Long, ref: PendingRef?) {
        if (ref != null) { if (current[id] == ref) return; current[id] = ref } else { if (current.remove(id) == null) return }
        writeIndex(file, current)
    }

    private fun recordIds(dir: File): List<Long> = dir.list().orEmpty().mapNotNull { RECORD.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }

    private fun put(dir: File, id: Long, json: JSONObject) = AtomicFiles.replace(File(dir, "$id.json"), json.toString())

    private fun remove(dir: File, id: Long) {
        val f = File(dir, "$id.json")
        if (f.exists() && !f.delete() && f.exists()) error("store record not removed")
    }

    private fun JSONObject.text(key: String): String? = if (isNull(key) || !has(key)) null else getString(key)

    // ── shown messages ───────────────────────────────────────────────────────────────────────

    override fun window(ns: String, session: String, below: Long, limit: Int): BodyArchive.Window? = bodies.window(ns, session, below, limit)
    override fun count(ns: String, session: String): Int = bodies.count(ns, session)
    override fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean): Boolean =
        bodies.putPage(ns, session, messages, rawIds, returned, hasOlder, newest)
    override fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean,
        hidden: List<SuppressedRow>): Boolean = bodies.putPage(ns, session, messages, rawIds, returned, hasOlder, newest, hidden)
    override fun putRow(ns: String, session: String, message: HistoryMessage): Boolean = bodies.putRow(ns, session, message)
    override fun putRows(ns: String, session: String, messages: List<HistoryMessage>): Boolean = bodies.putRows(ns, session, messages)
    override fun forget(ns: String, session: String): Boolean = bodies.forget(ns, session)

    /** Everything this store keeps leaves (shown messages, kept requests and their copies, New chat records, of every account): [root] is removed. */
    override fun clear(): Boolean = synchronized(this) {
        try {
            root.deleteRecursively()
            nextLine = -1L
            !root.exists()
        } catch (error: Exception) {
            Log.w(TAG, "message store clear failed type=${error.javaClass.simpleName}")
            false
        }
    }

    // ── kept typed requests ──────────────────────────────────────────────────────────────────

    private fun KeptSend.json() = JSONObject().put("id", id).put("stable", stable).put("generation", generation ?: JSONObject.NULL).put("session", session)
        .put("text", text).put("state", state).put("reason", reason).put("label", label ?: JSONObject.NULL).put("baseline", baseline)
        .put("attachments", JSONArray().apply { attachments.forEach { put(JSONObject().put("name", it.name).put("mime", it.mime).put("size", it.size).put("stored", it.stored)) } })

    private fun send(j: JSONObject) = KeptSend(j.getLong("id"), j.getString("stable"), j.text("generation"), j.getString("session"), j.getString("text"),
        j.getString("state"), j.optString("reason"), j.text("label"), j.optLong("baseline"),
        j.optJSONArray("attachments")?.let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { x ->
            KeptAttachment(x.getString("name"), x.optString("mime", "application/octet-stream"), x.optLong("size"), x.optBoolean("stored")) } } }.orEmpty())

    fun keepSend(send: KeptSend): Boolean = write { put(sendsDir, send.id, send.json()) }

    /** This phone's temporary copy of attachment [index] of request [id] (kept until the conversation's own row carries the message). */
    fun keepAttachment(id: Long, index: Int, bytes: ByteArray): Boolean = write {
        // C138 (review137 F7): a new directory is synced in its parent, and the moved copy in its own directory.
        if (!AtomicFiles.makeDirs(filesDir)) error("no directory for a store file")
        val target = File(filesDir, "$id-$index.bin")
        val temp = File(filesDir, "$id-$index.bin.tmp")
        AtomicFiles.write(temp, bytes, sync = true)
        AtomicFiles.move(temp, target)
        AtomicFiles.syncDirectory(filesDir)
    }

    fun attachmentBytes(id: Long, index: Int): ByteArray? = read(null) { File(filesDir, "$id-$index.bin").takeIf { it.isFile }?.readBytes() }

    /** R124 (R121 F02): request [id]'s temporary attachment copies leave (the conversation's own row now carries it); its record stays. */
    fun dropAttachmentCopies(id: Long): Boolean = write {
        filesDir.listFiles().orEmpty().filter { it.name.startsWith("$id-") }.forEach { if (!it.delete() && it.exists()) error("copy not removed") }
    }

    /** Request [ids] leave (their conversation's own rows carry them now, or the user deleted them): kept or dismissed, with their copies. */
    fun dropSends(ids: Collection<Long>): Boolean = if (ids.isEmpty()) true else write {
        for (id in ids) {
            remove(sendsDir, id)
            remove(dismissedSendsDir, id)
            filesDir.listFiles().orEmpty().filter { it.name.startsWith("$id-") }.forEach { if (!it.delete() && it.exists()) error("copy not removed") }
        }
    }

    /**
     * C136 (audit129 A02): the user dismissed the failed request [id]: it is never offered or sent again, and its record stays with its words
     * and attachment references ([DISMISSED]) until the user's own "Delete chat messages" or its conversation's row carrying it. Only this
     * phone's temporary copy of its attachment bytes (kept for a Retry that can no longer come) leaves. The dismissed copy is written before
     * the offered one is removed, so an interrupted dismissal can only offer it again, never lose its words.
     */
    fun dismissSend(id: Long): Boolean = write {
        val j = record(sendsDir, id)
        if (j != null) {
            val kept = send(j)
            put(dismissedSendsDir, id, kept.copy(state = DISMISSED, attachments = kept.attachments.map { it.copy(stored = false) }).json())
            remove(sendsDir, id)
        }
        filesDir.listFiles().orEmpty().filter { it.name.startsWith("$id-") }.forEach { if (!it.delete() && it.exists()) error("copy not removed") }
    }

    /** Every kept typed request, dismissed ones too ([DISMISSED]). */
    fun keptSends(): List<KeptSend> = read(emptyList()) {
        (records(sendsDir) + records(dismissedSendsDir)).mapNotNull { runCatching { send(it) }.getOrNull() }.distinctBy { it.id }.sortedBy { it.id }
    }

    /** C136 (A02/A04): the kept typed requests a new process shows again (not the dismissed ones, whose records it does not read). */
    fun activeSends(): List<KeptSend> = read(emptyList()) {
        records(sendsDir).mapNotNull { runCatching { send(it) }.getOrNull() }.filter { !File(dismissedSendsDir, "${it.id}.json").exists() }.sortedBy { it.id }
    }

    // ── New chat records ─────────────────────────────────────────────────────────────────────

    private fun turnJson(turn: KeptTurn) = JSONObject().put("id", turn.id).put("stable", turn.stable).put("generation", turn.generation ?: JSONObject.NULL)
        .put("text", turn.text).put("reply", turn.reply ?: JSONObject.NULL).put("phase", turn.phase).put("dismissed", turn.dismissed)

    private fun turn(j: JSONObject) = KeptTurn(j.getLong("id"), j.getString("stable"), j.text("generation"), j.getString("text"), j.text("reply"),
        j.optString("phase", "NOT_SENT"), j.optBoolean("dismissed"))

    /** C136 (A04): the record and its place in the offered index; one still offered is indexed before its record is written, one no longer
     *  offered leaves the index after it (an interruption can only leave an index entry whose record says otherwise, which is skipped). */
    fun keepTurn(turn: KeptTurn): Boolean = write {
        val index = pendingTurnIndex()
        val offered = turnMember(turnJson(turn))
        if (offered != null) updateIndex(pendingTurnsIndex, index, turn.id, offered)
        put(turnsDir, turn.id, turnJson(turn))
        if (offered == null) updateIndex(pendingTurnsIndex, index, turn.id, null)
    }

    /** C136 (audit129 A02): the user dismissed the New chat request [id]'s offer: its record stays with its words, marked dismissed (never
     *  offered or sent again), until the user's own "Delete chat messages". */
    fun dismissTurn(id: Long): Boolean = write {
        val j = record(turnsDir, id)
        if (j != null && !j.optBoolean("dismissed")) put(turnsDir, id, j.put("dismissed", true))
        updateIndex(pendingTurnsIndex, pendingTurnIndex(), id, null)
    }

    fun dropTurns(ids: Collection<Long>): Boolean = if (ids.isEmpty()) true else write {
        val index = pendingTurnIndex()
        ids.forEach { remove(turnsDir, it); updateIndex(pendingTurnsIndex, index, it, null) }
    }

    /** Every kept New chat request (dismissed ones too). */
    fun keptTurns(): List<KeptTurn> = read(emptyList()) {
        records(turnsDir).mapNotNull { j -> runCatching { turn(j) }.getOrNull() }.sortedBy { it.id }
    }

    /** C136 (A04): the New chat requests still offered (NOT_SENT, not dismissed), by id and owner, oldest first: their words are not read. */
    fun pendingTurns(): List<PendingRef> = read(emptyList()) { pendingTurnIndex().values.sortedBy { it.id } }

    /** C136 (A04): one kept New chat request by id (null: none, or unreadable). */
    fun keptTurn(id: Long): KeptTurn? = read(null) { record(turnsDir, id)?.let { runCatching { turn(it) }.getOrNull() } }

    private fun line(j: JSONObject) = KeptLine(j.getLong("seq"), j.getString("stable"), j.text("generation"), j.getString("line"), j.optBoolean("said"))

    /** Keeps an outcome line; its sequence number, or null when it could not be kept. C136 (A04): indexed as unsaid before it is written. */
    fun keepLine(stable: String, generation: String?, line: String): Long? {
        var seq: Long? = null
        val ok = write {
            if (nextLine < 0) nextLine = (recordIds(linesDir).maxOrNull() ?: 0L) + 1
            val next = nextLine
            updateIndex(unsaidLinesIndex, unsaidLineIndex(), next, PendingRef(next, stable, generation))
            put(linesDir, next, JSONObject().put("seq", next).put("stable", stable).put("generation", generation ?: JSONObject.NULL).put("line", line).put("said", false))
            nextLine = next + 1
            seq = next
        }
        return seq.takeIf { ok }
    }

    /** The lines [seqs] were said on a screen: they stay kept, marked said (and leave the unsaid index after that). */
    fun markSaid(seqs: Collection<Long>): Boolean = if (seqs.isEmpty()) true else write {
        val index = unsaidLineIndex()
        for (seq in seqs) {
            val f = File(linesDir, "$seq.json")
            val j = AtomicFiles.read(f)?.let { JSONObject(it) }
            if (j != null && !j.optBoolean("said")) put(linesDir, seq, j.put("said", true))
            updateIndex(unsaidLinesIndex, index, seq, null)
        }
    }

    fun dropLines(seqs: Collection<Long>): Boolean = if (seqs.isEmpty()) true else write {
        val index = unsaidLineIndex()
        seqs.forEach { remove(linesDir, it); updateIndex(unsaidLinesIndex, index, it, null) }
    }

    fun keptLines(): List<KeptLine> = read(emptyList()) {
        records(linesDir).mapNotNull { j -> runCatching { line(j) }.getOrNull() }.sortedBy { it.seq }
    }

    /** C136 (A04): the outcome lines no screen has said yet, by seq and owner, oldest first: their words are not read. */
    fun unsaidLines(): List<PendingRef> = read(emptyList()) { unsaidLineIndex().values.sortedBy { it.id } }

    /** C136 (A04): one kept outcome line by seq (null: none, or unreadable). */
    fun keptLine(seq: Long): KeptLine? = read(null) { record(linesDir, seq)?.let { runCatching { line(it) }.getOrNull() } }

    /** The largest request id any kept request (dismissed too) or New chat request has, so a new process never issues one again. */
    fun maxKeptId(): Long = read(0L) { (recordIds(sendsDir) + recordIds(dismissedSendsDir) + recordIds(turnsDir)).maxOrNull() ?: 0L }

    companion object {
        private const val TAG = "HermesVoice"
        const val PENDING = "pending"
        const val ACCEPTED = "accepted"
        /** R124: answered; kept until the conversation's own row carries it on this phone's disk. */
        const val DELIVERED = "delivered"
        const val UNCERTAIN = "uncertain"
        const val NOT_SENT = "not_sent"
        /** C136 (audit129 A02): dismissed by the user: kept with its words, never offered, restored as an offer or sent again. */
        const val DISMISSED = "dismissed"
        /** Bounded tries of one refused write (never a resend of anything to Hermes). */
        const val WRITE_ATTEMPTS = 3
        private const val RETRY_MS = 20L
        private val RECORD = Regex("(\\d+)\\.json")
    }
}
