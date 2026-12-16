package com.rumi.hermesvoice.core.live

import com.rumi.hermesvoice.core.net.HistoryMessage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.TreeMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The two read-only entries at the top of both session selectors. Never a session id, a destination or a slot of the conversation list. */
enum class FixedReader(val wire: String, val title: String) { ROUTING("routing", "라우팅 대화"), LIVE("live", "Live 대화") }

/** One provider caption. Timing stays private to the Phone's record. */
data class LiveTranscriptFragment(val input: Boolean, val text: String, val startMs: Long, val endMs: Long)

enum class LiveTranscriptSaveFailure { CAPACITY, WRITE }

/** What the reader may truthfully show now. [partial]: some saved text could not be read; never a promise of complete history. */
data class LiveTranscriptView(
    val rows: List<HistoryMessage> = emptyList(),
    val hasOlder: Boolean = false,
    val loading: Boolean = false,
    val loadFailed: Boolean = false,
    val partial: Boolean = false,
    val saveFailure: LiveTranscriptSaveFailure? = null,
)

/** Rows in display order, oldest first. [nextOffset] counts rows from the newest edge; new rows only make a later page overlap, never leave a gap. */
data class LiveTranscriptPage(val rows: List<HistoryMessage>, val nextOffset: Int, val hasOlder: Boolean, val partial: Boolean)

/**
 * Display grouping of one call's fragments, per speaker, on the session timeline. The provider has no item id or turn-final event, so a bubble is an app-local grouping only:
 * a fragment joins the speaker's bubble it overlaps or nearly touches, whatever arrived in between, and a late fragment takes its place by time. The ids come from arrival
 * order, so replaying the saved fragments gives the same ids. Nothing here reaches delegation, confirmation or audio.
 */
internal class LiveTranscriptBubbles(private val callId: Long) {
    private class Piece(val text: String, val start: Long, val end: Long, val order: Int)
    private class Bubble(val ordinal: Int, val input: Boolean) {
        val pieces = ArrayList<Piece>()
        var start = Long.MAX_VALUE
        var end = Long.MIN_VALUE
        var text = ""
        fun add(piece: Piece) {
            pieces += piece
            pieces.sortWith(compareBy<Piece> { it.start }.thenBy { it.end }.thenBy { it.order })
            start = minOf(start, piece.start); end = maxOf(end, piece.end)
            text = pieces.joinToString("") { it.text }
        }
        fun gap(f: LiveTranscriptFragment): Long = when {
            f.startMs > end -> f.startMs - end
            f.endMs < start -> start - f.endMs
            else -> 0L
        }
    }
    private val bubbles = ArrayList<Bubble>()
    private var order = 0
    private var cached: List<HistoryMessage>? = null

    fun add(f: LiveTranscriptFragment) {
        val near = bubbles.filter { it.input == f.input && it.gap(f) <= GROUP_GAP_MS }
            .minWithOrNull(compareBy<Bubble> { it.gap(f) }.thenBy { it.ordinal })
        val bubble = near ?: Bubble(bubbles.size, f.input).also { bubbles += it }
        bubble.add(Piece(f.text, f.startMs, f.endMs, order++))
        cached = null
    }

    fun rows(): List<HistoryMessage> = cached ?: bubbles.filter { it.text.isNotBlank() }.sortedWith(compareBy<Bubble> { it.start }.thenBy { it.ordinal })
        .map { HistoryMessage((callId shl ORDINAL_BITS) or it.ordinal.toLong(), if (it.input) "user" else "assistant", it.text, callId / 1000.0) }.also { cached = it }

    private companion object {
        const val GROUP_GAP_MS = 1_500L
        const val ORDINAL_BITS = 20
    }
}

/**
 * The Phone's one private record of actual Live transcript fragments, separate from the replay cache ([LiveTranscriptArchive] holds no context, catalog or backend text). One append-only
 * file per call under a directory named by the account the login belongs to, in the app's no-backup storage: text, timing and provider provenance, never audio, keys, SDP, tokens, provider, delegation
 * or Hermes work identifiers. [Call.record] touches memory only; fsync and every other file operation run serially on [io], so an audio or provider callback never waits for a disk.
 * Nothing is trimmed to fit: past an explicit [maxCallBytes] or [maxArchiveBytes] (by default there is neither, C136/A06) new speech stays on screen unsaved and [LiveTranscriptView.saveFailure] says so. An unreadable file
 * is left in place and reported as [LiveTranscriptView.partial]. [clear] fences memory at once and removes the record, so a late callback or read of the cleared login cannot publish
 * or write again.
 *
 * R124 (R121 F08/F09, Owner94/95): a login's record lives under its stable account ([stableOf]; the login namespace itself by default), so the same account signed in again finds it
 * and another account never sees or removes it (no other account's directory is touched). [close] is a sign-out's end of access: memory fenced at once, the record kept. A record an
 * earlier build kept under the login namespace moves to its account once. There is no total size after which new speech stops being saved ([MAX_ARCHIVE_BYTES]); a real write failure
 * stays an honest failure.
 */
class LiveTranscriptArchive(
    private val root: File,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxCallBytes: Long = MAX_CALL_BYTES,
    private val maxArchiveBytes: Long = MAX_ARCHIVE_BYTES,
    private val flushDelayMs: Long = FLUSH_DELAY_MS,
    private val onNotice: (String?) -> Unit = {},
) {
    /** One Live call's fragments. A handle of a cleared login or a finished call ignores everything. */
    inner class Call internal constructor(internal val id: Long, internal val generation: Long, internal val bubbles: LiveTranscriptBubbles) {
        internal val unwritten = ArrayDeque<String>()
        internal var fileBytes = 0L
        internal var created = false
        internal var capacityExceeded = false
        internal var finished = false

        fun record(fragment: LiveTranscriptFragment) {
            synchronized(lock) {
                if (finished || generation != this@LiveTranscriptArchive.generation) return
                bubbles.add(fragment)
                if (!capacityExceeded) { unwritten.addLast(encode(fragment)); dirty += this }
                publish()
            }
            schedule(flushDelayMs)
        }

        fun finish() {
            synchronized(lock) {
                if (finished) return
                finished = true
                if (active === this) active = null
            }
            schedule(0L)
        }
    }

    /**
     * R124: the stable account directory of a login namespace (null: no account to keep it under, nothing is read or written). Asked off
     * the caller's thread, once per login.
     */
    @Volatile var stableOf: (String) -> String? = { it }

    private val lock = Any()
    private val mutable = MutableStateFlow(LiveTranscriptView())
    val view: StateFlow<LiveTranscriptView> = mutable

    // All guarded by [lock].
    private var generation = 0L
    private var currentScope: String? = null
    private val calls = TreeMap<Long, Call>()
    private val dirty = LinkedHashSet<Call>()
    private var active: Call? = null
    private var lastCallId = 0L
    private var wanted = 0
    private var unread: ArrayDeque<Long>? = null
    private var partial = false
    private var loadFailed = false
    private var saveFailure: LiveTranscriptSaveFailure? = null
    private var deletePending = false
    private var resolvedGeneration = -1L
    private var resolved: String? = null
    private val migrated = HashSet<String>()
    private var worker: Job? = null
    @Volatile private var archiveBytes: Long? = null
    private val ioLock = Mutex()

    private fun publish() {
        mutable.value = LiveTranscriptView(calls.values.flatMap { it.bubbles.rows() }, unread?.isNotEmpty() == true, wanted > 0 && unread == null && !loadFailed, loadFailed, partial, saveFailure)
    }

    private fun adopt(scopeId: String) {
        require(SCOPE.matches(scopeId)) { "transcript namespace" }
        if (currentScope == scopeId) return
        generation++; currentScope = scopeId
        calls.clear(); dirty.clear(); active = null; wanted = 0; unread = null; partial = false; loadFailed = false; saveFailure = null; lastCallId = 0L
        archiveBytes = null
    }

    /** The reader wants this login's saved rows: read off the caller's thread, newest calls first, only as far as needed. */
    fun open(scopeId: String) {
        synchronized(lock) {
            adopt(scopeId)
            if (loadFailed) { loadFailed = false; unread = null }
            wanted = maxOf(wanted, PAGE_ROWS)
            publish()
        }
        schedule(0L)
    }

    /** A new call's fragments. Memory only; its file appears with its first write. */
    fun begin(scopeId: String): Call = synchronized(lock) {
        adopt(scopeId)
        if (saveFailure == LiveTranscriptSaveFailure.CAPACITY) setSaveFailure(null)
        val id = maxOf(clock(), lastCallId + 1)
        lastCallId = id
        Call(id, generation, LiveTranscriptBubbles(id)).also { calls[id] = it; active = it }
    }

    suspend fun loadOlder() {
        synchronized(lock) {
            if (unread?.isNotEmpty() != true) return
            wanted = calls.values.sumOf { it.bubbles.rows().size } + PAGE_ROWS
        }
        flush()
    }

    /** One bounded page from the newest edge for the Watch's mirror; null when this login's record is not the one open here or could not be read at all. */
    suspend fun page(scopeId: String, offset: Int, limit: Int): LiveTranscriptPage? {
        val start = synchronized(lock) {
            if (currentScope == null) adopt(scopeId)
            if (currentScope != scopeId) return null
            wanted = maxOf(wanted, offset + limit)
            generation
        }
        flush()
        return synchronized(lock) {
            if (generation != start || currentScope != scopeId) return null
            val rows = calls.values.flatMap { it.bubbles.rows() }
            // A record that could not be read is not an empty one.
            if (loadFailed && rows.isEmpty()) return null
            val end = (rows.size - offset).coerceAtLeast(0)
            val from = (end - limit).coerceAtLeast(0)
            LiveTranscriptPage(rows.subList(from, end).toList(), offset + (end - from), from > 0 || unread?.isNotEmpty() == true, partial || loadFailed)
        }
    }

    /** Runs everything owed now: deletion, saved reads and writes. */
    suspend fun flush() = service()

    /** The user's removal of the Live record: forgotten here at once, removed from storage next. Later callbacks of the old login change nothing. */
    fun clear() {
        synchronized(lock) {
            fence()
            deletePending = true
            publish()
        }
        schedule(0L)
    }

    /**
     * R124 (R121 F08): a sign-out or access loss. Nothing of the record is shown from now on and a late callback of the ended login can
     * neither publish nor write; the record itself stays on this phone's private disk for the same account's next sign-in.
     */
    fun close() {
        synchronized(lock) {
            fence()
            publish()
        }
    }

    private fun fence() {
        generation++
        currentScope = null; calls.clear(); dirty.clear(); active = null; wanted = 0; unread = null; partial = false; loadFailed = false
        setSaveFailure(null)
        lastCallId = 0L; archiveBytes = null; resolvedGeneration = -1L; resolved = null
    }

    private fun setSaveFailure(failure: LiveTranscriptSaveFailure?) {
        if (saveFailure == failure) return
        saveFailure = failure
        onNotice(when (failure) {
            LiveTranscriptSaveFailure.CAPACITY -> CAPACITY_NOTICE
            LiveTranscriptSaveFailure.WRITE -> WRITE_NOTICE
            null -> null
        })
    }

    private fun schedule(delayMs: Long) {
        synchronized(lock) {
            if (worker?.isActive == true) return
            worker = scope.launch(io) {
                if (delayMs > 0) delay(delayMs)
                try {
                    service()
                } finally {
                    synchronized(lock) { worker = null }
                }
                val more = synchronized(lock) {
                    deletePending || wantsRead() || (dirty.isNotEmpty() && saveFailure != LiveTranscriptSaveFailure.WRITE)
                }
                if (more) schedule(0L)
            }
        }
    }

    private fun wantsRead(): Boolean {
        if (currentScope == null || wanted <= 0 || loadFailed) return false
        val left = unread ?: return true
        return left.isNotEmpty() && calls.values.sumOf { it.bubbles.rows().size } < wanted
    }

    private suspend fun service() = withContext(io) {
        ioLock.withLock {
            deleteOwed()
            migrateOwed()
            readWanted()
            writeOwed()
        }
    }

    // ── storage (serial, on [io]) ────────────────────────────────────────────────────────────

    private fun isLink(file: File) = Files.isSymbolicLink(file.toPath())
    private fun isRealDir(file: File) = Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun isRealFile(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun removeShallow(file: File): Boolean {
        if (!isLink(file) && isRealDir(file)) file.listFiles()?.forEach { child -> if (!removeShallow(child)) return false }
        return !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.delete()
    }

    private fun deleteOwed() {
        if (!synchronized(lock) { deletePending }) return
        val removed = runCatching { removeShallow(root) }.getOrDefault(false)
        val stillOwed = synchronized(lock) { deletePending = false; !removed }
        if (stillOwed) onNotice(REMOVE_NOTICE)
    }

    /**
     * The account directory of [scopeId] for the generation it was asked under (null: none now, nothing is stored or read). A found account
     * is kept for the login; a sign-in read that gave none is asked again a few times (on [io]) and again at the next service, never kept.
     */
    private fun accountOf(scopeId: String, stamp: Long): String? {
        synchronized(lock) { if (resolvedGeneration == stamp && resolved != null) return resolved }
        var account: String? = null
        for (attempt in 0 until ACCOUNT_ATTEMPTS) {
            account = runCatching { stableOf(scopeId) }.getOrNull()?.takeIf { SCOPE.matches(it) }
            if (account != null || synchronized(lock) { generation != stamp }) break
            if (attempt < ACCOUNT_ATTEMPTS - 1) Thread.sleep(ACCOUNT_RETRY_MS * (attempt + 1))
        }
        synchronized(lock) { if (generation == stamp && account != null) { resolvedGeneration = stamp; resolved = account } }
        return account
    }

    /**
     * R124: a record an earlier build kept under the login namespace itself moves, call by call, into its account's directory (each file's
     * header names the account it now belongs to). Only the open login's own namespace, once; nothing of any other directory is touched.
     */
    private fun migrateOwed() {
        val (scopeId, stamp) = synchronized(lock) { (currentScope ?: return) to generation }
        if (scopeId in synchronized(lock) { migrated.toSet() }) return
        val account = accountOf(scopeId, stamp) ?: return
        if (account == scopeId) { synchronized(lock) { migrated += scopeId }; return }
        val legacy = File(root, scopeId)
        if (!isRealDir(legacy) || isLink(legacy)) { synchronized(lock) { migrated += scopeId }; return }
        val target = File(root, account)
        try {
            if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) && !target.mkdirs() && !isRealDir(target)) throw IOException("transcript path")
            if (!isRealDir(target)) throw IOException("transcript path")
            for (name in legacy.list().orEmpty()) {
                if (CALL_FILE.matchEntire(name) == null) continue
                val from = File(legacy, name)
                if (!isRealFile(from)) continue
                val to = File(target, name)
                if (Files.exists(to.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                val bytes = from.readBytes()
                val lines = split(bytes)
                val header = lines.firstOrNull()?.let(::line) ?: continue
                if (header.opt("v") != 1 || header.opt("scope") != scopeId) continue
                val payload = ByteArrayOutputStream()
                payload.write((JSONObject(header.toString()).put("scope", account).toString() + "\n").toByteArray(Charsets.UTF_8))
                val headerEnd = bytes.indexOf(NEWLINE).let { if (it < 0) bytes.size else it + 1 }
                payload.write(bytes, headerEnd, bytes.size - headerEnd)
                val temp = File(target, "$name.tmp")
                FileOutputStream(temp).use { out -> out.write(payload.toByteArray()); out.flush(); out.fd.sync() }
                try { Files.move(temp.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temp.toPath(), to.toPath()) }
                from.delete()
            }
            if (legacy.list().isNullOrEmpty()) legacy.delete()
            synchronized(lock) { migrated += scopeId }
        } catch (_: Exception) {
            // Left where it was; tried again with the next service. Nothing of it is removed.
        }
    }

    private fun ids(dir: File): ArrayDeque<Long> {
        val out = ArrayList<Long>()
        val names = dir.list() ?: throw IOException("transcript listing")
        for (name in names) CALL_FILE.matchEntire(name)?.let { match -> match.groupValues[1].toLongOrNull(16)?.let { out += it } }
        out.sortDescending()
        return ArrayDeque(out)
    }

    private fun readWanted() {
        while (true) {
            val (scopeId, stamp) = synchronized(lock) {
                if (!wantsRead()) return
                currentScope!! to generation
            }
            val account = accountOf(scopeId, stamp)
            if (synchronized(lock) { unread } == null) {
                val listed: ArrayDeque<Long>? = try {
                    if (account == null) throw IOException("transcript account")
                    val dir = File(root, account)
                    if (Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS) && !isRealDir(root)) throw IOException("transcript path")
                    if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) ArrayDeque()
                    else if (!isRealDir(dir)) throw IOException("transcript path")
                    else ids(dir)
                } catch (_: Exception) { null }
                synchronized(lock) {
                    if (generation != stamp) return
                    if (listed == null) { loadFailed = true; publish(); return }
                    listed.maxOrNull()?.let { lastCallId = maxOf(lastCallId, it) }
                    unread = ArrayDeque(listed.filter { it !in calls })
                    publish()
                }
                continue
            }
            val id = synchronized(lock) { unread?.removeFirstOrNull() } ?: continue
            val call = account?.let { readCall(File(File(root, it), callName(id)), id, it, stamp) }
            synchronized(lock) {
                if (generation != stamp) return
                if (call == null) partial = true else { calls[id] = call.first; if (call.second) partial = true }
                publish()
            }
        }
    }

    /**
     * One saved call rebuilt from its fragments in arrival order, and whether any of it was unreadable; null when none of it can be trusted.
     * C136 (audit129 A06): read as a stream, one line at a time (at most [MAX_LINE_BYTES] of one line held), with no bound on the file: a
     * call that grew large (or one whose earlier build appended a capacity marker) stays readable, its marker read as the one line that is
     * not a fragment (so the call says it is not complete).
     */
    private fun readCall(file: File, id: Long, account: String, stamp: Long): Pair<Call, Boolean>? {
        try {
            if (!isRealFile(file)) return null
            val bubbles = LiveTranscriptBubbles(id)
            var header = false
            var torn = false
            var size = 0L
            var last = -1
            val current = ByteArrayOutputStream()
            var overlong = false
            /** One whole line: the header first (a wrong one: nothing of the file is trusted), then fragments. */
            fun take(raw: ByteArray): Boolean {
                if (!header) {
                    val h = line(raw) ?: return false
                    if (h.opt("v") != 1 || h.opt("scope") != account || (h.opt("call") as? Number)?.toLong() != id) return false
                    header = true
                    return true
                }
                val json = line(raw)
                // Older writers explicitly marked recognition rows. Skip them without dropping the call.
                when (json?.opt("source")) {
                    "wake_recognition", "independent_recognition" -> return true
                }
                val fragment = json?.let(::decode)
                if (fragment == null) torn = true else bubbles.add(fragment)
                return true
            }
            java.io.FileInputStream(file).use { input ->
                // Read in blocks and split them at newlines (a large record is scanned once, never held whole).
                val buf = ByteArray(READ_BUFFER)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    size += n; last = buf[n - 1].toInt()
                    var from = 0
                    while (from < n) {
                        var nl = from
                        while (nl < n && buf[nl] != NEWLINE) nl++
                        if (!overlong) {
                            val len = nl - from
                            if (current.size() + len > MAX_LINE_BYTES) { overlong = true; current.reset() } else current.write(buf, from, len)
                        }
                        if (nl == n) break
                        // A whole line.
                        if (overlong) { if (!header) return null; torn = true } else if (!take(current.toByteArray())) return null
                        current.reset(); overlong = false
                        from = nl + 1
                    }
                }
            }
            if (size == 0L) return null
            if (last != NEWLINE.toInt()) {
                // The last line was cut short (a write that did not finish): what it holds is tried, and the call says it is not whole.
                torn = true
                if (!overlong && current.size() > 0 && !take(current.toByteArray())) return null
            }
            if (!header) return null
            return Call(id, stamp, bubbles).also { it.finishSaved(size) } to torn
        } catch (_: Exception) {
            return null
        }
    }

    private fun Call.finishSaved(size: Long) { fileBytes = size; created = true; finished = true }

    private fun split(bytes: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var from = 0
        for (i in bytes.indices) if (bytes[i] == NEWLINE) { out += bytes.copyOfRange(from, i); from = i + 1 }
        if (from < bytes.size) out += bytes.copyOfRange(from, bytes.size)
        return out
    }

    private fun line(raw: ByteArray): JSONObject? = runCatching {
        JSONObject(Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString())
    }.getOrNull()

    private fun encode(f: LiveTranscriptFragment): String =
        JSONObject().put("i", f.input).put("t", f.text).put("a", f.startMs).put("b", f.endMs)
            .put("source", "provider").toString()

    private fun decode(json: JSONObject): LiveTranscriptFragment? {
        val input = json.opt("i") as? Boolean ?: return null
        val text = json.opt("t") as? String ?: return null
        val start = (json.opt("a") as? Number)?.toLong() ?: return null
        val end = (json.opt("b") as? Number)?.toLong() ?: return null
        if (text.isEmpty() || start < 0 || end < start) return null
        // Legacy provider rows omitted source. An explicit null or unknown source is untrusted.
        if (json.has("source") && json.opt("source") != "provider") return null
        return LiveTranscriptFragment(input, text, start, end)
    }

    private fun writeOwed() {
        val (scopeId, stamp, work) = synchronized(lock) { Triple(currentScope, generation, dirty.toList()) }
        if (scopeId == null) return
        val account = accountOf(scopeId, stamp)
        for (call in work) writeCall(call, account)
    }

    private fun writeCall(call: Call, account: String?) {
        val lines = synchronized(lock) {
            if (call.generation != generation) return
            call.unwritten.toList().also { if (it.isEmpty()) dirty -= call }
        }
        if (lines.isEmpty()) return
        try {
            if (account == null) throw IOException("transcript account")
            val dir = File(root, account)
            if (Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS) && !isRealDir(root)) throw IOException("transcript path")
            if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS) && !dir.mkdirs() && !isRealDir(dir)) throw IOException("transcript path")
            if (!isRealDir(dir)) throw IOException("transcript path")
            // R124 (R121 F09): a total is counted only for an explicit bound; by default there is none.
            val total = if (maxArchiveBytes == Long.MAX_VALUE) 0L
                else archiveBytes ?: (dir.listFiles()?.filter { !isLink(it) && it.isFile }?.sumOf { it.length() } ?: 0L).also { archiveBytes = it }
            val payload = ByteArrayOutputStream()
            if (!call.created) payload.write((JSONObject().put("v", 1).put("scope", account).put("call", call.id).toString() + "\n").toByteArray(Charsets.UTF_8))
            for (text in lines) payload.write((text + "\n").toByteArray(Charsets.UTF_8))
            val size = payload.size().toLong()
            if (call.fileBytes + size > maxCallBytes || (maxArchiveBytes != Long.MAX_VALUE && total + size > maxArchiveBytes)) {
                // One small marker past the bound: reopened later, this call says it is not complete.
                if (call.created) runCatching { FileOutputStream(File(dir, callName(call.id)), true).use { out -> out.write(CAPACITY_MARK); out.flush(); out.fd.sync() } }
                synchronized(lock) {
                    if (call.generation != generation) return
                    call.capacityExceeded = true; call.unwritten.clear(); dirty -= call
                    setSaveFailure(LiveTranscriptSaveFailure.CAPACITY)
                    publish()
                }
                return
            }
            val file = File(dir, callName(call.id))
            if (!call.created) {
                if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("transcript call exists")
            } else {
                if (!isRealFile(file) || file.length() < call.fileBytes) throw IOException("transcript call changed")
                // An earlier failed append may have left part of a line: the saved prefix is exactly what was acknowledged.
                if (file.length() > call.fileBytes) RandomAccessFile(file, "rw").use { it.setLength(call.fileBytes) }
            }
            FileOutputStream(file, true).use { out -> out.write(payload.toByteArray()); out.flush(); out.fd.sync() }
            synchronized(lock) {
                call.created = true; call.fileBytes += size; if (maxArchiveBytes != Long.MAX_VALUE) archiveBytes = total + size
                if (call.generation != generation) return
                repeat(lines.size) { call.unwritten.removeFirstOrNull() }
                if (call.unwritten.isEmpty()) dirty -= call
                if (saveFailure == LiveTranscriptSaveFailure.WRITE) setSaveFailure(null)
                publish()
            }
        } catch (_: Exception) {
            synchronized(lock) {
                if (call.generation != generation) return
                setSaveFailure(LiveTranscriptSaveFailure.WRITE)
                publish()
            }
        }
    }

    private fun callName(id: Long) = "call-%016x.jsonl".format(id)

    companion object {
        /**
         * C136 (audit129 A06, R121 F09): no bound on one call's file by default. Every word a call showed is saved, and a saved call is read as a
         * stream, never refused for its size. A caller may still pass its own bound ([maxCallBytes]); reaching that is said to the user and never
         * removes or hides what was saved.
         */
        const val MAX_CALL_BYTES = Long.MAX_VALUE
        /** The most of one saved line held in memory while a call is read (a provider fragment is far smaller); a longer one is unreadable. */
        private const val MAX_LINE_BYTES = 16 * 1024 * 1024
        private const val READ_BUFFER = 64 * 1024
        /** R124 (R121 F09): no total bound. Every call stays until the user removes it; a caller may still pass its own bound. */
        const val MAX_ARCHIVE_BYTES = Long.MAX_VALUE
        const val PAGE_ROWS = 50
        private const val FLUSH_DELAY_MS = 400L
        /** Tries of one account lookup, and the pause before each next one (growing): a sign-in read refused for a moment is asked again. */
        private const val ACCOUNT_ATTEMPTS = 3
        private const val ACCOUNT_RETRY_MS = 25L
        private const val NEWLINE = '\n'.code.toByte()
        private val CAPACITY_MARK = "{\"x\":\"capacity\"}\n".toByteArray(Charsets.UTF_8)
        private val SCOPE = Regex("[a-f0-9]{64}")
        private val CALL_FILE = Regex("call-([a-f0-9]{16})\\.jsonl")
        const val CAPACITY_NOTICE = "Live transcript storage is full; new speech is shown but not saved. Nothing was deleted."
        const val WRITE_NOTICE = "Live transcript could not be saved on this phone; it is shown here only until the app closes. Check device storage."
        const val REMOVE_NOTICE = "Live transcript could not be removed from device storage; it stays hidden. Check device storage."
    }
}
