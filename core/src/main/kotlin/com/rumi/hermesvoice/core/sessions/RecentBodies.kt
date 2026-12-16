package com.rumi.hermesvoice.core.sessions

import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Display only. No registry, token, alias, acceptance or notification acknowledgement lives here.
 * A page is kept whole or not kept: clipping a body or discarding a hidden raw row would corrupt
 * canonical text or the older-page cursor. All disk writes are serialized away from first paint.
 *
 * R99/R102 (Owner94/95): beside this bounded recent copy (one sign-in generation, [MAX_CONVERSATIONS] pages), an optional [archive] keeps
 * every message shown under the [stable] account namespace with no bound. It is written first, in the same serialized step as the recent
 * copy; it is read only while a sign-in is current ([namespace] not null) and only when it holds more than the recent page. A sign-out
 * ([invalidate]) ends the recent copy and leaves the archive to the same account; [evict] and [clearAll] remove from both. A write whose
 * read began before [clearAll] ([since]) or that was queued before it is refused, so a delete is never undone by an earlier read.
 *
 * R124 (R121 F06/F11): a recent page of an earlier build moves into the durable store only through the same serialized, delete-fenced write
 * step, and a [load] the delete overtook returns nothing of the deleted page. The rows a page names hidden ([HistoryPage.suppressed]) leave
 * the durable store by their trusted identity. [onArchived] hears each durable write that succeeded (the canonical handoff of a local copy).
 */
class RecentBodies(
    private val store: KeyValueStore,
    private val key: String,
    private val namespace: () -> String?,
    private val scope: CoroutineScope,
    private val archive: BodyArchive? = null,
    private val stable: () -> String? = { null },
    private val onWriteFailure: () -> Unit = {},
) {
    data class Saved(val page: HistoryPage, val hasOlder: Boolean)
    private data class Snapshot(val namespace: String, val epoch: Long, val rows: List<Saved>)
    private val lock = Any()
    private val writes = Mutex()
    private var epoch = 0L
    private var serial = 0L
    @Volatile private var hint: Snapshot? = null
    @Volatile private var blocked = false
    private val revoked = HashSet<String>()
    private var revokedNamespace: String? = null
    private var revocationSerial = 0L
    /** R102: bumped by every [clearAll] (the user's delete); a read that began under an earlier value never stores its page. */
    private val deletes = AtomicLong()

    /** R124: told (on an IO thread, inside the serialized write step) of every row kept in the durable store: its conversation and rows. */
    @Volatile var onArchived: ((String, List<HistoryMessage>) -> Unit)? = null

    /** The delete fence a reader captures before its read and hands back to [remember]/[rememberOlder] with the page it read. */
    fun storeEpoch(): Long = deletes.get()

    private fun handedOff(sessionId: String, rows: List<HistoryMessage>) {
        val hook = onArchived ?: return
        runCatching { hook(sessionId, rows) }
    }

    private fun readRevocations(ns: String) = synchronized(lock) {
        if (revokedNamespace == ns) return@synchronized
        revoked.clear()
        runCatching {
            val root = JSONObject(store.getString(key + "_revoked") ?: "{}")
            if (root.optString("scope") == ns) root.optJSONArray("ids")?.let { ids ->
                for (i in 0 until minOf(ids.length(), 1000)) revoked += ids.getString(i)
            }
        }.onFailure { blocked = true; hint = null; onWriteFailure() }
        revokedNamespace = ns
    }

    private fun saveRevocations(ns: String) {
        val version: Long
        val ids: List<String>
        synchronized(lock) { version = ++revocationSerial; ids = revoked.toList() }
        scope.launch(Dispatchers.IO) { writes.withLock {
            if (namespace() != ns || synchronized(lock) { revocationSerial != version }) return@withLock
            val ok = try { store.commitString(key + "_revoked", JSONObject().put("scope", ns).put("ids", JSONArray(ids)).toString()) } catch (_: Exception) { false }
            if (!ok) onWriteFailure()
        } }
    }

    fun load(sessionId: String, promote: Boolean = true): Saved? {
        // R124 (R121 F06): the delete fence of this read; a delete that overtakes it leaves nothing of the deleted page to it.
        val fence = deletes.get()
        val ns = namespace() ?: return null
        readRevocations(ns)
        if (synchronized(lock) { sessionId in revoked }) return null
        val version = synchronized(lock) { epoch }
        val state = hint?.takeIf { it.namespace == ns && it.epoch == version }
            ?: if (blocked) null else decode(ns, version)
        val recent = state?.rows?.firstOrNull { it.page.sessionId == sessionId }
            ?.takeIf { namespace() == ns && synchronized(lock) { epoch == version } }
        fun current() = deletes.get() == fence && namespace() == ns && synchronized(lock) { epoch == version && sessionId !in revoked }
        // A local value: inside runCatching's own receiver a null check of the member property does not smart-cast it.
        val keep = archive
        val account = if (keep != null) stable() else null
        if (keep == null || account == null) return recent?.takeIf { current() }
        val kept = runCatching { keep.count(account, sessionId) }.getOrDefault(0)
        if (!current()) return null
        if (recent != null && kept < recent.page.messages.size) {
            // A recent page of an earlier build (or one whose archive write failed) moves into the durable store, unchanged: through the
            // serialized write step and only while no delete came since this read began.
            val page = recent.page
            if (promote) scope.launch(Dispatchers.IO) {
                writes.withLock {
                    if (!keptCurrent(ns, account, version, fence) || synchronized(lock) { sessionId in revoked }) return@withLock
                    val ok = runCatching { keep.putPage(account, sessionId, page.messages, page.rawIds, page.returned, recent.hasOlder, newest = true) }.getOrDefault(false)
                    if (ok) handedOff(sessionId, page.messages)
                }
            }
            return recent
        }
        if (recent != null && kept <= recent.page.messages.size) return recent
        val saved = archived(account, sessionId, Long.MAX_VALUE, WINDOW) ?: return recent
        return saved.takeIf { current() && stable() == account } ?: recent?.takeIf { current() }
    }

    /** R99: the kept rows of [sessionId] older than [below] (at most [limit]), for a reader walking up before (or instead of) the server.
     *  Read after every write already queued (a page that just named a row hidden has removed it before this reads). */
    suspend fun older(sessionId: String, below: Long, limit: Int): Saved? {
        val ns = namespace() ?: return null
        val keep = archive ?: return null
        val account = stable() ?: return null
        readRevocations(ns)
        if (synchronized(lock) { sessionId in revoked }) return null
        val window = withContext(Dispatchers.IO) { writes.withLock { runCatching { keep.window(account, sessionId, below, limit) }.getOrNull() } } ?: return null
        if (namespace() != ns || stable() != account || synchronized(lock) { sessionId in revoked }) return null
        return Saved(HistoryPage(sessionId, window.messages.filterNot { it.silentControl }, window.returned), window.older || !window.ended)
    }

    private fun archived(account: String, sessionId: String, below: Long, limit: Int): Saved? {
        val window = runCatching { archive?.window(account, sessionId, below, limit) }.getOrNull() ?: return null
        val rows = window.messages.filterNot { it.silentControl }
        if (rows.isEmpty()) return null
        val raw = window.rawIds.takeIf { it.size == window.returned }.orEmpty()
        return Saved(HistoryPage(sessionId, rows, window.returned, raw), window.older || !window.ended)
    }

    /** A successful authoritative page, already checked by its caller's original scope guard. [since]: the caller's [storeEpoch] taken
     *  before its read (null: no read of its own). */
    fun remember(page: HistoryPage, hasOlder: Boolean, since: Long? = null, current: () -> Boolean = { true }) {
        val ns = namespace() ?: return
        readRevocations(ns)
        if (!current() || (since != null && since != deletes.get())) return
        if (page.messages.any { it.rowId < 0 || it.role !in setOf("user", "assistant") }) return
        val fits = page.messages.size <= MAX_MESSAGES && page.returned in 0..MAX_RAW_ROWS
        val immutable = Saved(page.copy(messages = page.messages.toList(), rawIds = page.rawIds.toList(), suppressed = page.suppressed.toList()), hasOlder)
        val tooLarge = fits && encode(ns, listOf(immutable)).toByteArray(Charsets.UTF_8).size > MAX_BYTES
        val account = if (archive != null) stable() else null
        var snapshot: Snapshot? = null
        var request = -1L
        val version: Long
        val fence: Long
        synchronized(lock) {
            if (!current() || namespace() != ns || page.sessionId in revoked) return
            version = epoch
            fence = deletes.get()
            if (since != null && since != fence) return
            if (fits && !tooLarge) {
                val old = hint?.takeIf { it.namespace == ns && it.epoch == epoch }
                    ?: if (blocked) null else decode(ns, epoch)
                var rows = old?.rows.orEmpty().filterNot { it.page.sessionId == page.sessionId } + immutable
                rows = rows.takeLast(MAX_CONVERSATIONS)
                while (rows.isNotEmpty() && encode(ns, rows).toByteArray(Charsets.UTF_8).size > MAX_BYTES) rows = rows.drop(1)
                val next = Snapshot(ns, epoch, rows)
                hint = next
                snapshot = next
                request = ++serial
            }
        }
        if (tooLarge) onWriteFailure()
        scope.launch(Dispatchers.IO) {
            writes.withLock {
                // The durable copy first: once the recent copy is on disk, every message of this page is kept too.
                // The page was current when it was shown ([current] checked above); its durable copy is fenced only by the sign-in, the
                // account and any delete since, so a reader moving on to another conversation right after does not lose it.
                if (account != null && archive != null && keptCurrent(ns, account, version, fence) &&
                    synchronized(lock) { page.sessionId !in revoked }) {
                    val ok = runCatching { archive.putPage(account, page.sessionId, immutable.page.messages, immutable.page.rawIds, page.returned, hasOlder,
                        newest = true, hidden = immutable.page.suppressed) }.getOrDefault(false)
                    if (!ok) onWriteFailure() else handedOff(page.sessionId, immutable.page.messages)
                }
                val saved = snapshot ?: return@withLock
                if (!valid(saved, request) || !current()) return@withLock
                val ok = try { store.commitString(key, encode(ns, saved.rows)) } catch (_: Exception) { false }
                if (!ok && valid(saved, request)) onWriteFailure()
            }
        }
    }

    /** R99: an older page a reader showed; kept only in the durable store (the recent copy is the newest page alone). */
    fun rememberOlder(page: HistoryPage, hasOlder: Boolean, since: Long? = null, current: () -> Boolean = { true }) {
        val keep = archive ?: return
        val ns = namespace() ?: return
        val account = stable() ?: return
        readRevocations(ns)
        if (!current() || (since != null && since != deletes.get())) return
        if (page.messages.any { it.rowId < 0 || it.role !in setOf("user", "assistant") }) return
        val messages = page.messages.toList(); val rawIds = page.rawIds.toList(); val hidden = page.suppressed.toList()
        val version: Long
        val fence: Long
        synchronized(lock) {
            if (page.sessionId in revoked) return
            version = epoch; fence = deletes.get()
            if (since != null && since != fence) return
        }
        scope.launch(Dispatchers.IO) {
            writes.withLock {
                // As for [remember]: shown and current when called; only the sign-in, account and delete fences apply here.
                if (!keptCurrent(ns, account, version, fence) || synchronized(lock) { page.sessionId in revoked }) return@withLock
                if (!runCatching { keep.putPage(account, page.sessionId, messages, rawIds, page.returned, hasOlder, newest = false, hidden = hidden) }.getOrDefault(false)) onWriteFailure()
                else handedOff(page.sessionId, messages)
            }
        }
    }

    /** R102: one message this device alerted without showing its conversation (a late final reply); kept like a shown one. */
    fun rememberRow(sessionId: String, message: HistoryMessage) {
        val keep = archive ?: return
        val ns = namespace() ?: return
        val account = stable() ?: return
        readRevocations(ns)
        if (message.rowId < 0 || message.role !in setOf("user", "assistant") || message.silentControl) return
        val version: Long
        val fence: Long
        synchronized(lock) {
            if (sessionId in revoked) return
            version = epoch; fence = deletes.get()
        }
        scope.launch(Dispatchers.IO) {
            writes.withLock {
                if (!keptCurrent(ns, account, version, fence) || synchronized(lock) { sessionId in revoked }) return@withLock
                if (!runCatching { keep.putRow(account, sessionId, message) }.getOrDefault(false)) onWriteFailure()
                else handedOff(sessionId, listOf(message))
            }
        }
    }

    private fun keptCurrent(ns: String, account: String, version: Long, fence: Long): Boolean =
        namespace() == ns && stable() == account && synchronized(lock) { epoch == version } && deletes.get() == fence

    /** In-memory tombstone is immediate; the queued clear follows any already-entered disk write. */
    fun invalidate() {
        val fence = synchronized(lock) { blocked = true; hint = null; ++epoch to ++serial }
        scope.launch(Dispatchers.IO) {
            writes.withLock {
                if (synchronized(lock) { epoch != fence.first || serial != fence.second }) return@withLock
                val ok = try { store.commitString(key, "{}") } catch (_: Exception) { false }
                if (!ok) onWriteFailure()
            }
        }
    }

    /**
     * R99/R102 (Owner94/95): the user's "Delete chat messages": every recent page and every kept message of every account leave this
     * device's disk. The fence is immediate (a queued write and a read already under way can no longer store); the recent copy is cleared
     * first and the durable store only after it, so a refused write is reported and nothing is claimed deleted. Messages read after this
     * are stored again.
     */
    suspend fun clearAll(): Boolean {
        synchronized(lock) { hint = null; ++epoch; ++serial; deletes.incrementAndGet() }
        return withContext(Dispatchers.IO) {
            writes.withLock {
                val recent = try { store.commitString(key, "{}") } catch (_: Exception) { false }
                if (!recent) return@withLock false
                archive?.let { runCatching { it.clear() }.getOrDefault(false) } ?: true
            }
        }
    }

    /** Explicit server eligibility/removal, not absence in an unfinished scan. */
    fun evict(sessionId: String) {
        val ns = namespace() ?: return
        readRevocations(ns)
        val account = if (archive != null) stable() else null
        val snapshot: Snapshot
        val request: Long
        synchronized(lock) {
            revoked += sessionId
            val old = hint?.takeIf { it.namespace == ns && it.epoch == epoch } ?: if (blocked) null else decode(ns, epoch)
            snapshot = Snapshot(ns, epoch, old?.rows.orEmpty().filterNot { it.page.sessionId == sessionId })
            hint = snapshot
            request = ++serial
        }
        saveRevocations(ns)
        scope.launch(Dispatchers.IO) { writes.withLock {
            // The durable copy of a removed conversation leaves first, whatever became of the recent snapshot since.
            if (account != null && archive != null && !runCatching { archive.forget(account, sessionId) }.getOrDefault(false)) onWriteFailure()
            if (!valid(snapshot, request)) return@withLock
            val ok = try { store.commitString(key, encode(ns, snapshot.rows)) } catch (_: Exception) { false }
            if (!ok) onWriteFailure()
        } }
    }

    /** Only a newly checked eligible caller can re-admit an evicted entry. */
    fun eligible(sessionId: String) {
        val ns = namespace() ?: return
        readRevocations(ns)
        if (synchronized(lock) { revoked.remove(sessionId) }) saveRevocations(ns)
    }

    private fun valid(state: Snapshot, request: Long): Boolean =
        namespace() == state.namespace && synchronized(lock) { epoch == state.epoch && serial == request }

    private fun decode(ns: String, version: Long): Snapshot? = runCatching {
        val raw = store.getString(key) ?: return null
        if (raw.length > MAX_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return null
        val root = JSONObject(raw)
        if (root.optInt("v") != 1 || root.optString("scope") != ns) return null
        val rows = root.getJSONArray("pages")
        if (rows.length() > MAX_CONVERSATIONS) return null
        val seen = HashSet<String>()
        val saved = (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val id = row.getString("id")
            require(com.rumi.hermesvoice.core.voice.DestinationAllowlist.isValidSessionId(id) && seen.add(id))
            val messages = row.getJSONArray("messages");require(messages.length() <= MAX_MESSAGES)
            val ids = HashSet<Long>()
            val body = (0 until messages.length()).map { j ->
                val m = messages.getJSONObject(j);val rid = m.getLong("id");val role = m.getString("role")
                require(rid >= 0 && ids.add(rid) && role in setOf("user", "assistant"))
                HistoryMessage(rid, role, m.getString("text"), m.optDouble("timestamp", 0.0).takeIf { it.isFinite() } ?: 0.0, m.optBoolean("truncated"),
                    m.optString("uid"), m.optString("finish").takeIf { it.isNotBlank() }, m.optBoolean("tools"))
            }
            val returned = row.getInt("returned");require(returned in 0..MAX_RAW_ROWS)
            val rawIds = row.getJSONArray("raw_ids");require(rawIds.length() <= MAX_RAW_ROWS)
            Saved(HistoryPage(id, body.filterNot { it.silentControl }, returned, (0 until rawIds.length()).map { rawIds.getLong(it) }), row.getBoolean("has_older"))
        }
        Snapshot(ns, version, saved)
    }.getOrNull()

    private fun encode(ns: String, rows: List<Saved>): String = JSONObject().put("v", 1).put("scope", ns)
        .put("pages", JSONArray().apply { rows.forEach { saved ->
            val page = saved.page
            put(JSONObject().put("id", page.sessionId).put("returned", page.returned).put("raw_ids", JSONArray(page.rawIds))
                .put("has_older", saved.hasOlder).put("messages", JSONArray().apply { page.messages.forEach { m ->
                    put(JSONObject().put("id", m.rowId).put("role", m.role).put("text", m.text).put("truncated", m.truncated).put("timestamp", m.timestamp.takeIf { it.isFinite() } ?: 0.0)
                        .put("uid", m.messageUid).put("finish", m.finishReason ?: "").put("tools", m.hasToolCalls))
                } }))
        } }).toString()

    companion object {
        const val MAX_CONVERSATIONS = 4
        const val MAX_MESSAGES = 50
        const val MAX_RAW_ROWS = 500
        const val MAX_BYTES = 1_048_576
        /** How many kept rows a conversation opens with from the durable store (older ones follow from disk as the reader walks up). */
        const val WINDOW = 200
    }
}
