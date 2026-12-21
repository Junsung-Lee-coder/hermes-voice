package com.rumi.hermesvoice.core.watchlink

import com.rumi.hermesvoice.core.HermesAuthRequiredException
import com.rumi.hermesvoice.core.HermesException
import com.rumi.hermesvoice.core.SessionNotOwnedException
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.live.LiveTranscriptPage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.net.HistoryPages
import com.rumi.hermesvoice.core.net.SuppressedRow
import com.rumi.hermesvoice.core.sessions.AppSessionRepository
import com.rumi.hermesvoice.core.sessions.ConversationListing
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.ReadRetryBudget
import com.rumi.hermesvoice.core.sessions.withReadRetries
import com.rumi.hermesvoice.core.voice.DestinationAllowlist
import java.io.IOException
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import kotlin.coroutines.coroutineContext
import org.json.JSONObject

/**
 * Watch conversation reader over the Data Layer. The Watch never calls Hermes: it asks the Phone
 * for the app-owned, unarchived conversations and for pages of one conversation's history, and
 * the Phone answers from the same ownership-checked repository its own UI uses.
 *
 * - `/hv/v1/reader/request`  message, Watch → Phone: [ReaderRequest]
 * - `/hv/v1/reader/response` message, Phone → Watch (the requesting node only): [ReaderResponse]
 * - `/hv/v1/reader/accepted` message, Phone → Watch (the requesting node only): [ReaderAccepted]
 *
 * Reading is side-effect free: it never submits, archives, or moves the playback route.
 */
object WatchReaderLimits {
    const val MAX_SESSIONS = DestinationAllowlist.MAX_ENTRIES
    const val MAX_PAGE_MESSAGES = 20
    const val MAX_TEXT_CHARS = 1_200
    const val MAX_TITLE_CHARS = 80
    const val MAX_PREVIEW_CHARS = 120
    const val MAX_REQUEST_BYTES = 1_024

    /** Well under the Data Layer message size limit (~100 KB). */
    const val MAX_RESPONSE_BYTES = 60_000

    const val MAX_CACHED_SESSIONS = 4
    const val MAX_MESSAGES_PER_SESSION = 200
    const val REQUEST_TIMEOUT_MS = 15_000L

    /**
     * A request the Phone app accepted ([ReaderAccepted]) inside [REQUEST_TIMEOUT_MS] may be answered until this long after its first try.
     * The owner's Phone answered list reads 26-34 s after the Watch sent them; a request the Phone never accepted keeps the 15 s window.
     */
    const val ACCEPTED_REQUEST_TIMEOUT_MS = 45_000L

    /** A Phone-side retry of a Watch read may START only this long after the request arrived, so the Watch's own window still holds the answer. */
    const val PHONE_RETRY_START_WINDOW_MS = 9_000L

    /** Bound hidden/tool-only raw-page scanning per reader request. */
    const val MAX_HIDDEN_SCAN_PAGES = 8

    /** Every identity in the existing bounded scan, including its newest pages; never a body. */
    const val MAX_HIDDEN_ROWS = MAX_HIDDEN_SCAN_PAGES * MAX_PAGE_MESSAGES

    /** List parts the Phone sends for one read while its dashboard scan is still running (one per unfinished page, at most this many). */
    const val MAX_LIST_PARTS = 8
}

enum class ReaderKind(val wire: String) {
    SESSIONS("sessions"), HISTORY("history"),

    /** The fixed entries: the Phone's own router record and Live transcript record. The Watch names no session for either. */
    ROUTING("routing"), LIVE("live");

    companion object {
        fun parse(raw: String?): ReaderKind? = values().firstOrNull { it.wire == raw }
        fun of(fixed: FixedReader): ReaderKind = if (fixed == FixedReader.ROUTING) ROUTING else LIVE
    }
}

/** Stable error codes the Watch renders; never server text. */
object ReaderError {
    const val NOT_CONFIGURED = "not_configured"
    const val SIGN_IN_REQUIRED = "sign_in_required"
    const val NOT_OWNED = "not_owned"
    const val UNAVAILABLE = "unavailable"
    const val TIMEOUT = "timeout"
    const val OFFLINE = "offline"
    const val HISTORY_SCAN_LIMIT = "history_scan_limit"

    /** The Phone app accepted the read and was answering it, but the answer did not finish inside the bounded window. */
    const val INCOMPLETE = "incomplete"
}

data class ReaderRequest(
    val reqId: String,
    val kind: ReaderKind,
    val sessionId: String? = null,
    val offset: Int = 0,
    val limit: Int = WatchReaderLimits.MAX_PAGE_MESSAGES,
    /** Automatic retries of this logical refresh the Watch has already spent; the Phone continues the same allowance. Absent from older Watches (0). */
    val retriesUsed: Int = 0,
    /** The Watch applies list parts ([ReaderResponse.part]) sent while the scan is still running. Absent from older Watches (false). */
    val progress: Boolean = false,
) {
    fun encode(): ByteArray = JSONObject().put("v", 1).put("req_id", reqId).put("kind", kind.wire)
        .apply { if (sessionId != null) put("session_id", sessionId) }
        .apply { if (retriesUsed > 0) put("retries_used", retriesUsed) }
        .apply { if (progress) put("progress", true) }
        .put("offset", offset).put("limit", limit).toString().toByteArray(StandardCharsets.UTF_8)

    companion object {
        private val SESSION_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")

        fun decode(bytes: ByteArray): ReaderRequest? {
            if (bytes.size > WatchReaderLimits.MAX_REQUEST_BYTES) return null
            val json = runCatching { JSONObject(String(bytes, StandardCharsets.UTF_8)) }.getOrNull() ?: return null
            if (json.optInt("v") != 1) return null
            val reqId = json.optString("req_id").takeIf(WatchLinkPaths::isValidTurnId) ?: return null
            val kind = ReaderKind.parse(json.optString("kind")) ?: return null
            val sessionId = json.optString("session_id").takeIf { it.isNotEmpty() }
            if (kind == ReaderKind.HISTORY && (sessionId == null || !SESSION_ID.matches(sessionId))) return null
            val rawRetries = json.opt("retries_used")
            val retriesUsed = if (rawRetries == null || rawRetries == JSONObject.NULL) 0 else rawRetries as? Int ?: return null
            if (retriesUsed !in 0..ReadRetryBudget.MAX_RETRIES) return null
            return ReaderRequest(reqId, kind, if (kind == ReaderKind.HISTORY) sessionId else null,
                json.optInt("offset", 0).coerceAtLeast(0),
                json.optInt("limit", WatchReaderLimits.MAX_PAGE_MESSAGES).coerceIn(1, WatchReaderLimits.MAX_PAGE_MESSAGES), retriesUsed,
                kind == ReaderKind.SESSIONS && json.opt("progress") == true)
        }
    }
}

/**
 * Phone → Watch: the Phone app holds this exact request and is answering it. A Data Layer `sendMessage` Task that succeeded on the
 * Watch says only that the message left the Watch (delivery is best effort, without retry), so the Watch cannot otherwise tell a
 * Phone that is still answering from one that never got the request. Only an echo of the request: no content, account or endpoint,
 * and no promise of when (or whether) the answer comes.
 */
data class ReaderAccepted(val reqId: String, val kind: ReaderKind, val sessionId: String?, val offset: Int) {
    fun encode(): ByteArray = JSONObject().put("v", 1).put("req_id", reqId).put("kind", kind.wire).put("offset", offset)
        .apply { if (sessionId != null) put("session_id", sessionId) }.toString().toByteArray(StandardCharsets.UTF_8)

    /** Whether this echoes exactly [request]: the same id, kind, conversation and page. */
    fun matches(request: ReaderRequest): Boolean =
        reqId == request.reqId && kind == request.kind && sessionId == request.sessionId && offset == request.offset

    companion object {
        fun of(request: ReaderRequest) = ReaderAccepted(request.reqId, request.kind, request.sessionId, request.offset)

        fun decode(bytes: ByteArray): ReaderAccepted? {
            if (bytes.size > WatchReaderLimits.MAX_REQUEST_BYTES) return null
            val json = runCatching { JSONObject(String(bytes, StandardCharsets.UTF_8)) }.getOrNull() ?: return null
            if (json.optInt("v") != 1) return null
            val reqId = json.optString("req_id").takeIf(WatchLinkPaths::isValidTurnId) ?: return null
            val kind = ReaderKind.parse(json.optString("kind")) ?: return null
            val offset = json.opt("offset") as? Int ?: return null
            if (offset < 0) return null
            return ReaderAccepted(reqId, kind, json.optString("session_id").takeIf { it.isNotEmpty() }, offset)
        }
    }
}

/**
 * Phone side: one logical Watch refresh draws on ONE retry allowance across both devices. A Data Layer Task that failed does not prove the
 * Phone never received the request, so the Watch may send the same request id again: while the first is still being served the repeat
 * is dropped (one piece of work, one answer), and after it was answered the repeat continues with the retries already spent instead of
 * a fresh allowance. Keyed by the sending node as well as the request id; bounded.
 */
class ReaderRequestLedger(private val capacity: Int = 64) {
    private val lock = Any()
    private val inFlight = HashSet<String>()
    private val spent = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > capacity
    }

    private fun key(nodeId: String, reqId: String) = "$nodeId\u0000$reqId"

    /** The retries already spent for this refresh, or null when the same request is already being served (drop it). */
    fun admit(nodeId: String, request: ReaderRequest): Int? = synchronized(lock) {
        val k = key(nodeId, request.reqId)
        if (!inFlight.add(k)) null else maxOf(request.retriesUsed, spent[k] ?: 0)
    }

    fun finish(nodeId: String, reqId: String, retriesSpent: Int?) = synchronized(lock) {
        val k = key(nodeId, reqId)
        inFlight.remove(k)
        if (retriesSpent != null) spent[k] = maxOf(spent[k] ?: 0, retriesSpent.coerceIn(0, ReadRetryBudget.MAX_RETRIES))
    }
}

data class ReaderSessionRow(val id: String, val title: String, val alias: String, val preview: String, val lastActive: Double, val unread: Boolean = false) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("alias", alias).put("preview", preview)
        .put("last_active", lastActive).put("unread", unread)

    companion object {
        fun fromJson(json: JSONObject) = ReaderSessionRow(json.getString("id"), json.optString("title"), json.optString("alias"),
            json.optString("preview"), json.optDouble("last_active", 0.0).takeIf { it.isFinite() } ?: 0.0, json.optBoolean("unread"))
    }
}

/** One transcript row. [sent] (the user's own message) is drawn right/blue; received rows left/grey. */
data class ReaderMessageRow(val rowId: Long, val role: String, val text: String, val truncated: Boolean, val messageUid: String = "", val timestamp: Double = 0.0, val received: Boolean = true) {
    val sent: Boolean get() = role == "user"

    fun toJson(): JSONObject = JSONObject().put("row_id", rowId).put("role", role).put("text", text).put("truncated", truncated).put("uid",messageUid).put("timestamp",timestamp).put("received",received)

    companion object {
        fun fromJson(json: JSONObject) = ReaderMessageRow(json.getLong("row_id"), json.getString("role"), json.optString("text"),
            json.optBoolean("truncated"), json.optString("uid"), json.optDouble("timestamp",0.0).takeIf { it.isFinite() } ?: 0.0, json.optBoolean("received",true))
    }
}

data class ReaderResponse(
    val reqId: String,
    val kind: ReaderKind,
    val ok: Boolean,
    val error: String? = null,
    val sessions: List<ReaderSessionRow> = emptyList(),
    val sessionId: String? = null,
    val messages: List<ReaderMessageRow> = emptyList(),
    /** Raw-row offset this page was read at; [nextOffset] is where the next older page starts. */
    val offset: Int = 0,
    val nextOffset: Int = 0,
    val hasOlder: Boolean = false,
    /** Display-cache namespace, not a permission or token. Old peers omit it. */
    val scope: String? = null,
    val sessionsComplete: Boolean = true,
    val removedSessionIds: List<String> = emptyList(),
    /** Independent scoped final intake, never request ownership or a playback instruction. */
    val finals: List<JSONObject> = emptyList(),
    /** Private body/receive epoch; legacy display-title scope above remains stable. */
    val bodyScope: String? = null,
    /** Rows the Phone's projection hid in the scanned pages: identities only, so the Watch can drop its stale copies. Old peers omit it. */
    val hidden: List<SuppressedRow> = emptyList(),
    /**
     * 0: the answer that settles the read. N >= 1: the Nth list part, everything the still-running scan found so far, never complete;
     * sent only to a Watch that asked for parts ([ReaderRequest.progress]).
     */
    val part: Int = 0,
    /** A fixed record answered with what it could read, while some saved text could not be. */
    val partial: Boolean = false,
) {
    fun encode(): ByteArray = JSONObject().put("v", 1).put("req_id", reqId).put("kind", kind.wire).put("ok", ok)
        .apply {
            if (error != null) put("error", error)
            if (sessionId != null) put("session_id", sessionId)
            if (scope != null) put("scope", scope)
            if (bodyScope != null) put("body_scope", bodyScope)
            if (!sessionsComplete) put("sessions_complete", false)
            if (removedSessionIds.isNotEmpty()) put("removed_session_ids", JSONArray(removedSessionIds))
            if (finals.isNotEmpty()) put("finals", JSONArray(finals))
            if (hidden.isNotEmpty()) put("hidden", JSONArray().apply { hidden.take(WatchReaderLimits.MAX_HIDDEN_ROWS).forEach { put(JSONObject().put("row_id", it.rowId).put("uid", it.uid)) } })
            if (part > 0) put("part", part)
            if (partial) put("partial", true)
        }
        .put("sessions", JSONArray().apply { sessions.forEach { put(it.toJson()) } })
        .put("messages", JSONArray().apply { messages.forEach { put(it.toJson()) } })
        .put("offset", offset).put("next_offset", nextOffset).put("has_older", hasOlder)
        .toString().toByteArray(StandardCharsets.UTF_8)

    companion object {
        fun decode(bytes: ByteArray): ReaderResponse? = runCatching {
            if (bytes.size > WatchReaderLimits.MAX_RESPONSE_BYTES * 2) return null
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            if (json.optInt("v") != 1) return null
            val reqId = json.getString("req_id").takeIf(WatchLinkPaths::isValidTurnId) ?: return null
            val kind = ReaderKind.parse(json.optString("kind")) ?: return null
            val sessions = json.optJSONArray("sessions") ?: JSONArray()
            val messages = json.optJSONArray("messages") ?: JSONArray()
            ReaderResponse(
                reqId, kind, json.getBoolean("ok"), json.optString("error").ifEmpty { null },
                (0 until minOf(sessions.length(), WatchReaderLimits.MAX_SESSIONS)).map { ReaderSessionRow.fromJson(sessions.getJSONObject(it)) },
                json.optString("session_id").ifEmpty { null },
                (0 until minOf(messages.length(), WatchReaderLimits.MAX_PAGE_MESSAGES)).map { ReaderMessageRow.fromJson(messages.getJSONObject(it)) },
                json.optInt("offset"), json.optInt("next_offset"), json.optBoolean("has_older"),
                json.optString("scope").takeIf { it.matches(Regex("[a-f0-9]{64}")) },
                json.optBoolean("sessions_complete", true),
                json.optJSONArray("removed_session_ids")?.let { ids -> (0 until minOf(ids.length(), WatchReaderLimits.MAX_SESSIONS)).mapNotNull { ids.optString(it).takeIf(String::isNotBlank) } }.orEmpty(),
                json.optJSONArray("finals")?.let { rows -> (0 until minOf(rows.length(),100)).map { rows.getJSONObject(it) } }.orEmpty(),
                json.optString("body_scope").takeIf { it.matches(Regex("[a-f0-9]{64}")) },
                json.optJSONArray("hidden")?.let { rows ->
                    (0 until minOf(rows.length(), WatchReaderLimits.MAX_HIDDEN_ROWS)).mapNotNull { i ->
                        rows.optJSONObject(i)?.takeIf { it.has("row_id") }?.let { SuppressedRow(it.optLong("row_id"), it.optString("uid")) }
                    }
                }.orEmpty(),
                (json.opt("part") as? Int)?.takeIf { it in 1..WatchReaderLimits.MAX_LIST_PARTS } ?: if (json.has("part")) return null else 0,
                json.optBoolean("partial"),
            )
        }.getOrNull()
    }
}

/**
 * Phone side: answers one reader request from [AppSessionRepository], failing closed on anything
 * that is not an app-owned, unarchived conversation (same registry + server `source` checks as the
 * Phone's own history). It never touches the voice orchestrator, so it cannot change the playback
 * route (latest voice sender) or which conversation voice turns go to.
 */
class PhoneReaderService(
    private val sessions: AppSessionRepository,
    private val readLog: ((String) -> Unit)? = null,
    private val stillCurrent: (() -> Boolean)? = null,
    /** The Phone's Live transcript record, a bounded page from its newest edge; null: not available here. */
    private val liveTranscript: (suspend (offset: Int, limit: Int) -> LiveTranscriptPage?)? = null,
) {
    /**
     * The encoded response, or null for a request that cannot be decoded (it is ignored). The Phone continues the retry allowance the
     * request says is already spent ([carriedRetries] overrides it, for a duplicate whose earlier run spent more) and reports the
     * total spent through [onRetriesSpent]. For a list read that asked for parts, [onPart] receives each unfinished page's list so far
     * (encoded, at most [WatchReaderLimits.MAX_LIST_PARTS]) while the scan goes on; the returned answer is still the one that settles it.
     */
    suspend fun handle(requestBytes: ByteArray, carriedRetries: Int? = null, onPart: (suspend (ByteArray) -> Unit)? = null,
                       onRetriesSpent: ((Int) -> Unit)? = null): ByteArray? {
        val request = ReaderRequest.decode(requestBytes) ?: return null
        val carried = carriedRetries ?: request.retriesUsed
        val response = try {
            withReadRetries(WatchReaderLimits.PHONE_RETRY_START_WINDOW_MS, readLog, stillCurrent = stillCurrent, carriedRetries = carried) {
                try {
                    when (request.kind) {
                        ReaderKind.SESSIONS -> sessionsResponse(request, onPart)
                        ReaderKind.HISTORY -> historyResponse(request)
                        ReaderKind.ROUTING -> routingResponse(request)
                        ReaderKind.LIVE -> liveResponse(request)
                    }
                } finally {
                    onRetriesSpent?.invoke(coroutineContext[ReadRetryBudget]?.retriesUsed ?: carried)
                }
            }
        } catch (_: SessionNotOwnedException) {
            failure(request, ReaderError.NOT_OWNED)
        } catch (_: HermesAuthRequiredException) {
            failure(request, ReaderError.SIGN_IN_REQUIRED)
        } catch (_: HermesException) {
            failure(request, ReaderError.UNAVAILABLE)
        } catch (_: IOException) {
            failure(request, ReaderError.UNAVAILABLE)
        }
        return fit(response)
    }

    private fun failure(request: ReaderRequest, error: String) =
        ReaderResponse(request.reqId, request.kind, ok = false, error = error, sessionId = request.sessionId)

    private suspend fun sessionsResponse(request: ReaderRequest, onPart: (suspend (ByteArray) -> Unit)?): ReaderResponse {
        var parts = 0
        val progress: (suspend (ConversationListing) -> Unit)? = if (onPart == null || !request.progress) null else { found ->
            if (parts < WatchReaderLimits.MAX_LIST_PARTS) {
                parts += 1
                onPart(fit(listResponse(request, found).copy(part = parts)))
            }
        }
        return listResponse(request, sessions.listConversations(archived = false, adoptMarked = false, onProgress = progress))
    }

    private fun listResponse(request: ReaderRequest, listing: ConversationListing): ReaderResponse {
        val rows = listing
            .filter { !it.owned.archived && !it.stored.archived }
            .sortedByDescending { it.stored.lastActive }
            .take(WatchReaderLimits.MAX_SESSIONS)
            .map {
                ReaderSessionRow(it.owned.storedSessionId, it.stored.title.ifBlank { it.owned.title }.take(WatchReaderLimits.MAX_TITLE_CHARS),
                    it.owned.alias, it.stored.preview.take(WatchReaderLimits.MAX_PREVIEW_CHARS), it.stored.lastActive)
            }
        return ReaderResponse(request.reqId, request.kind, ok = true, sessions = rows,
            sessionsComplete = listing.complete, removedSessionIds = listing.removedIds.toList())
    }

    private suspend fun historyResponse(request: ReaderRequest): ReaderResponse {
        val sessionId = request.sessionId!!
        val owned = sessions.registry.find(sessionId)
        if (owned == null || owned.role != OwnedRole.CONVERSATION || owned.archived) {
            throw SessionNotOwnedException("not an active conversation of this app")
        }
        return scanHistory(request, sessionId) { limit, offset -> sessions.history(sessionId, limit, offset) }
    }

    /** The registered router, read through its own marker check. Its id stays on the Phone; no router is an empty answer, and none is created. */
    private suspend fun routingResponse(request: ReaderRequest): ReaderResponse {
        var absent = false
        val response = scanHistory(request, null) { limit, offset ->
            sessions.routerHistory(limit, offset) ?: HistoryPage("", emptyList(), 0).also { absent = true }
        }
        return if (absent) ReaderResponse(request.reqId, request.kind, ok = true) else response
    }

    private suspend fun liveResponse(request: ReaderRequest): ReaderResponse {
        val page = liveTranscript?.invoke(request.offset, request.limit) ?: return failure(request, ReaderError.UNAVAILABLE)
        return ReaderResponse(request.reqId, request.kind, ok = true,
            messages = page.rows.map { ReaderMessageRow(it.rowId, it.role, it.text, truncated = false, timestamp = it.timestamp) },
            offset = request.offset, nextOffset = page.nextOffset, hasOlder = page.hasOlder, partial = page.partial)
    }

    private suspend fun scanHistory(request: ReaderRequest, sessionId: String?, read: suspend (limit: Int, offset: Int) -> HistoryPage): ReaderResponse {
        // The server's cursor counts RAW rows; its projection filters tool/hidden/empty rows.
        // A raw page with no visible conversation is not an empty conversation or a useful
        // "Load older" landing page. Find the nearest displayable page, latest first, without
        // changing request identity, resubmitting a turn or losing the exact raw cursor.
        var offset = request.offset
        val hidden = ArrayList<SuppressedRow>()
        repeat(WatchReaderLimits.MAX_HIDDEN_SCAN_PAGES) {
            val page = read(request.limit, offset)
            if ((sessionId != null && page.sessionId != sessionId) || page.returned < 0 || page.returned > request.limit ||
                offset > Int.MAX_VALUE - page.returned) return failure(request, ReaderError.UNAVAILABLE)
            val nextOffset = offset + page.returned
            val hasOlder = page.returned >= request.limit
            hidden += page.suppressed
            if (page.messages.isNotEmpty() || !hasOlder) {
                val messages = page.messages.sortedBy { it.rowId }.map { ReaderMessageRow(it.rowId, it.role, it.text, truncated = false, messageUid = it.messageUid, timestamp = it.timestamp, received = it.received) }
                return ReaderResponse(request.reqId, request.kind, ok = true, sessionId = sessionId, messages = messages,
                    offset = request.offset, nextOffset = nextOffset, hasOlder = hasOlder,
                    hidden = hidden)
            }
            offset = nextOffset
        }
        // Bounded work is not proof of no history. Preserve any cached rows and render an honest error.
        return failure(request, ReaderError.HISTORY_SCAN_LIMIT)
    }

    /** Shortens message text, and the title and preview of session rows, step by step until the encoded response fits one Data Layer message. */
    private fun fit(response: ReaderResponse): ByteArray {
        var limit = WatchReaderLimits.MAX_TEXT_CHARS
        var step = 0
        while (true) {
            val previewLimit = WatchReaderLimits.MAX_PREVIEW_CHARS shr step
            val titleLimit = maxOf(WatchReaderLimits.MAX_TITLE_CHARS shr step, MIN_FIT_TITLE_CHARS)
            val clipped = response.copy(
                messages = response.messages.map { row ->
                    if (row.text.length <= limit) row
                    // A Live bubble is still being spoken: its newest words are the ones to keep.
                    else if (response.kind == ReaderKind.LIVE) row.copy(text = "…" + row.text.takeLast(limit - 1).dropWhile { it.isLowSurrogate() }, truncated = true)
                    else row.copy(text = row.text.take(limit - 1) + "…", truncated = true)
                },
                sessions = response.sessions.map { row ->
                    row.copy(title = clip(row.title, titleLimit), preview = clip(row.preview, previewLimit))
                },
            )
            val bytes = clipped.encode()
            if (bytes.size <= WatchReaderLimits.MAX_RESPONSE_BYTES) return bytes
            // Identity metadata cannot be shortened or silently dropped: refuse the read if
            // even minimum text cannot fit it, rather than send an oversized/incomplete page.
            if (limit <= MIN_FIT_CHARS) return ReaderResponse(response.reqId, response.kind, false,
                error = ReaderError.UNAVAILABLE, sessionId = response.sessionId).encode()
            limit /= 2
            step++
        }
    }

    private fun clip(text: String, limit: Int): String = when {
        text.length <= limit -> text
        limit <= 1 -> ""
        else -> text.take(limit - 1) + "…"
    }

    companion object {
        private const val MIN_FIT_CHARS = 60
        private const val MIN_FIT_TITLE_CHARS = 16
    }
}

enum class ReaderSurface { CHAT, SESSIONS, FIXED }

enum class LoadStatus { IDLE, LOADING, READY, ERROR, OFFLINE }

data class ReaderSessionsState(
    val rows: List<ReaderSessionRow> = emptyList(),
    val status: LoadStatus = LoadStatus.IDLE,
    val error: String? = null,
    val pendingReqId: String? = null,
    /** A listed conversation turned out not to be available: the list must be reloaded. */
    val stale: Boolean = false,
    /** List-level cache/partial/save notice; never a per-row annotation. */
    val notice: String? = null,
    val alertNotice: String? = null,
    /** The highest list part of [pendingReqId] shown so far; an older or repeated part changes nothing. */
    val partsSeen: Int = 0,
)

/** Cached history of one conversation, oldest first, de-duplicated by row id. */
data class ReaderHistory(
    val sessionId: String,
    val messages: List<ReaderMessageRow> = emptyList(),
    /** Raw-row offset of the next older page; stale offsets only cause overlap (de-duplicated), never gaps. */
    val nextOlderOffset: Int = 0,
    val hasOlder: Boolean = false,
    val status: LoadStatus = LoadStatus.IDLE,
    val error: String? = null,
    val pendingReqId: String? = null,
    val loadingOlder: Boolean = false,
    /** A fixed record the Phone could read only in part. */
    val partial: Boolean = false,
) {
    /** Older history exists but the Watch cache is full; the Phone shows it. */
    val olderBlocked: Boolean get() = hasOlder && messages.size + WatchReaderLimits.MAX_PAGE_MESSAGES > WatchReaderLimits.MAX_MESSAGES_PER_SESSION
}

/** The fixed entry on screen: the Phone's record, mirrored in memory only and never a selection. */
data class FixedReaderState(val kind: FixedReader, val history: ReaderHistory)

/**
 * The Watch reader's pure state. Every request carries an id; a response is applied only if it
 * answers the request currently pending for that list or conversation, so late, duplicate or
 * foreign responses are dropped. Selecting a conversation only changes what is shown.
 */
data class WatchReaderState(
    val surface: ReaderSurface = ReaderSurface.CHAT,
    val sessions: ReaderSessionsState = ReaderSessionsState(),
    val selectedSessionId: String? = null,
    /** Most recently used last; at most [WatchReaderLimits.MAX_CACHED_SESSIONS]. */
    val histories: List<ReaderHistory> = emptyList(),
    /** Set only on [ReaderSurface.FIXED]. Opening it from the list clears [selectedSessionId]. */
    val fixed: FixedReaderState? = null,
) {
    fun historyFor(sessionId: String): ReaderHistory? = histories.firstOrNull { it.sessionId == sessionId }

    val selectedHistory: ReaderHistory? get() = selectedSessionId?.let(::historyFor)

    fun toggleSurface(): WatchReaderState =
        copy(surface = if (surface == ReaderSurface.CHAT) ReaderSurface.SESSIONS else ReaderSurface.CHAT)

    fun showSurface(target: ReaderSurface): WatchReaderState = copy(surface = target, fixed = fixed.takeIf { target == ReaderSurface.FIXED })

    fun openFixed(kind: FixedReader, reqId: String): WatchReaderState =
        copy(surface = ReaderSurface.FIXED, fixed = FixedReaderState(kind, ReaderHistory("fixed:" + kind.wire, status = LoadStatus.LOADING, pendingReqId = reqId)))

    fun openFixedFromList(kind: FixedReader, reqId: String): WatchReaderState =
        openFixed(kind, reqId).copy(selectedSessionId = null)

    fun closeFixed(): WatchReaderState = copy(surface = ReaderSurface.SESSIONS, fixed = null)

    /** Re-reads the fixed record's newest page; null when none is open or a read is pending. */
    fun refreshFixed(reqId: String): WatchReaderState? {
        val open = fixed ?: return null
        if (open.history.pendingReqId != null) return null
        return copy(fixed = open.copy(history = open.history.copy(status = LoadStatus.LOADING, error = null, pendingReqId = reqId, loadingOlder = false)))
    }

    fun requestFixedOlder(reqId: String): WatchReaderState? {
        val open = fixed ?: return null
        if (!open.history.hasOlder || open.history.olderBlocked || open.history.pendingReqId != null) return null
        return copy(fixed = open.copy(history = open.history.copy(status = LoadStatus.LOADING, error = null, pendingReqId = reqId, loadingOlder = true)))
    }

    fun requestSessions(reqId: String): WatchReaderState =
        copy(sessions = sessions.copy(status = LoadStatus.LOADING, error = null, pendingReqId = reqId, stale = false, partsSeen = 0))

    /** Opens [sessionId] in chat and asks for its latest page. */
    fun select(sessionId: String, reqId: String): WatchReaderState {
        val history = (historyFor(sessionId) ?: ReaderHistory(sessionId))
            .copy(status = LoadStatus.LOADING, error = null, pendingReqId = reqId, loadingOlder = false)
        return copy(surface = ReaderSurface.CHAT, selectedSessionId = sessionId, fixed = null).putHistory(history)
    }

    /** Re-reads the latest page of the selected conversation; null when nothing is selected. */
    fun refreshLatest(reqId: String): WatchReaderState? {
        val history = selectedHistory ?: return null
        return putHistory(history.copy(status = LoadStatus.LOADING, error = null, pendingReqId = reqId, loadingOlder = false))
    }

    /** Asks for the next older page; null when there is none, the cache is full, or a load is pending. */
    fun requestOlder(reqId: String): WatchReaderState? {
        val history = selectedHistory ?: return null
        if (!history.hasOlder || history.olderBlocked || history.pendingReqId != null) return null
        return putHistory(history.copy(status = LoadStatus.LOADING, error = null, pendingReqId = reqId, loadingOlder = true))
    }

    /** The request for the selected conversation that [reqId] would be: latest or older. */
    fun pendingHistoryRequest(reqId: String): ReaderHistory? = histories.firstOrNull { it.pendingReqId == reqId }

    fun onResponse(response: ReaderResponse): WatchReaderState = when (response.kind) {
        ReaderKind.SESSIONS -> {
            if (response.reqId != sessions.pendingReqId) {
                this
            } else if (response.ok) {
                val rows = if (response.sessionsComplete) response.sessions else
                    (response.sessions + sessions.rows.filterNot { it.id in response.removedSessionIds }).distinctBy { it.id }
                copy(histories = histories.filterNot { it.sessionId in response.removedSessionIds },
                    selectedSessionId = selectedSessionId?.takeIf { it !in response.removedSessionIds },
                    sessions = ReaderSessionsState(rows.take(WatchReaderLimits.MAX_SESSIONS), LoadStatus.READY,
                    notice = if (response.sessionsComplete) null else "Partial list"))
            } else {
                copy(sessions = sessions.copy(status = LoadStatus.ERROR, error = response.error, pendingReqId = null))
            }
        }
        ReaderKind.HISTORY -> {
            val history = histories.firstOrNull { it.pendingReqId == response.reqId && it.sessionId == response.sessionId }
            when {
                history == null || response.sessionId != selectedSessionId -> this
                response.ok && response.offset != (if (history.loadingOlder) history.nextOlderOffset else 0) -> this
                response.ok -> putHistory(merge(history, response))
                // An open fixed reader is independent of the selection: only a screen showing this conversation falls back to the list.
                response.error == ReaderError.NOT_OWNED -> copy(selectedSessionId = null, surface = if (surface == ReaderSurface.CHAT) ReaderSurface.SESSIONS else surface,
                    histories = histories.filterNot { it.sessionId == history.sessionId }, sessions = sessions.copy(stale = true))
                else -> putHistory(history.copy(status = LoadStatus.ERROR, error = response.error, pendingReqId = null, loadingOlder = false))
            }
        }
        ReaderKind.ROUTING, ReaderKind.LIVE -> {
            val open = fixed
            val history = open?.history
            when {
                open == null || history == null || history.pendingReqId != response.reqId || ReaderKind.of(open.kind) != response.kind -> this
                response.ok && response.offset != (if (history.loadingOlder) history.nextOlderOffset else 0) -> this
                response.ok -> copy(fixed = open.copy(history = mergeFixed(history, response)))
                // The Phone says the record is not this app's: nothing of it stays on this screen.
                response.error == ReaderError.NOT_OWNED -> copy(fixed = open.copy(history = ReaderHistory(history.sessionId, status = LoadStatus.ERROR, error = response.error)))
                else -> copy(fixed = open.copy(history = history.copy(status = LoadStatus.ERROR, error = response.error, pendingReqId = null, loadingOlder = false)))
            }
        }
    }

    /** The Phone's order is authoritative: a late bubble may sit anywhere, so rows of a page replace theirs and keep that page's order. */
    private fun mergeFixed(history: ReaderHistory, page: ReaderResponse): ReaderHistory {
        val settled = history.copy(status = LoadStatus.READY, error = null, pendingReqId = null, loadingOlder = false, partial = page.partial || (history.loadingOlder && history.partial))
        val pageIds = page.messages.mapTo(HashSet()) { it.rowId }
        val hiddenIds = page.hidden.mapTo(HashSet()) { it.rowId }
        val cached = history.messages.filter { it.rowId !in pageIds && it.rowId !in hiddenIds }
        if (history.loadingOlder) return settled.copy(messages = page.messages + cached, nextOlderOffset = page.nextOffset, hasOlder = page.hasOlder)
        val overlaps = history.messages.any { it.rowId in pageIds }
        val merged = cached + page.messages
        val fresh = history.messages.isEmpty() || (page.messages.isNotEmpty() && !overlaps && page.hasOlder)
        return if (fresh || merged.size > WatchReaderLimits.MAX_MESSAGES_PER_SESSION) settled.copy(messages = page.messages, nextOlderOffset = page.nextOffset, hasOlder = page.hasOlder)
        else settled.copy(messages = merged)
    }

    /**
     * A list part of the pending read: shown at once (merged before the rows already shown, a positively removed row dropped) while the
     * read stays open. It never settles the read, never revokes a row it does not hold, never touches the selection or the histories.
     */
    fun onPart(response: ReaderResponse): WatchReaderState {
        if (response.kind != ReaderKind.SESSIONS || !response.ok || response.part <= sessions.partsSeen || response.reqId != sessions.pendingReqId) return this
        val rows = (response.sessions + sessions.rows.filterNot { it.id in response.removedSessionIds }).distinctBy { it.id }
        return copy(sessions = sessions.copy(rows = rows.take(WatchReaderLimits.MAX_SESSIONS), partsSeen = response.part))
    }

    fun onSendFailed(reqId: String): WatchReaderState = settleFailure(reqId, LoadStatus.OFFLINE, ReaderError.OFFLINE)

    fun onTimeout(reqId: String): WatchReaderState = settleFailure(reqId, LoadStatus.ERROR, ReaderError.TIMEOUT)

    /** The Phone app accepted [reqId] but its answer did not finish inside the bounded window; whatever arrived stays shown. */
    fun onIncomplete(reqId: String): WatchReaderState = settleFailure(reqId, LoadStatus.ERROR, ReaderError.INCOMPLETE)

    private fun settleFailure(reqId: String, status: LoadStatus, error: String): WatchReaderState {
        if (sessions.pendingReqId == reqId) return copy(sessions = sessions.copy(status = status, error = error, pendingReqId = null))
        fixed?.takeIf { it.history.pendingReqId == reqId }?.let { open ->
            return copy(fixed = open.copy(history = open.history.copy(status = status, error = error, pendingReqId = null, loadingOlder = false)))
        }
        val history = pendingHistoryRequest(reqId) ?: return this
        return putHistory(history.copy(status = status, error = error, pendingReqId = null, loadingOlder = false))
    }

    private fun merge(history: ReaderHistory, page: ReaderResponse): ReaderHistory {
        val settled = history.copy(status = LoadStatus.READY, error = null, pendingReqId = null, loadingOlder = false)
        val shownNow = if (history.loadingOlder) emptyList() else page.messages.map { SuppressedRow(it.rowId, it.messageUid) }
        val cached = HistoryPages.withoutStale(history.messages, page.hidden, shownNow, { it.rowId }, { it.messageUid })
        val known = cached.map { it.rowId }.toHashSet()
        if (history.loadingOlder) {
            val older = page.messages.filter { it.rowId !in known }
            return settled.copy(messages = (older + cached).sortedBy { it.rowId }, nextOlderOffset = page.nextOffset,
                hasOlder = page.hasOlder)
        }
        // Latest page. A full page that shares no row with the cache may hide a gap: start over from it.
        val overlaps = page.messages.any { m -> history.messages.any { it.rowId == m.rowId } }
        // Canonical same-id rows may grow from partial to final. Latest page wins by identity,
        // not text; older cached rows and empty transient reads remain intact.
        val merged = (cached + page.messages).associateBy { it.rowId }.values.sortedBy { it.rowId }
        val fresh = history.messages.isEmpty() || (page.messages.isNotEmpty() && !overlaps && page.hasOlder)
        return if (fresh || merged.size > WatchReaderLimits.MAX_MESSAGES_PER_SESSION) {
            settled.copy(messages = page.messages.sortedBy { it.rowId }, nextOlderOffset = page.nextOffset, hasOlder = page.hasOlder)
        } else {
            settled.copy(messages = merged)
        }
    }

    private fun putHistory(history: ReaderHistory): WatchReaderState {
        val others = histories.filterNot { it.sessionId == history.sessionId }
        val keep = others.takeLast(WatchReaderLimits.MAX_CACHED_SESSIONS - 1)
        return copy(histories = keep + history)
    }
}

/** Keeps the reader where the user left it; follows new rows only when the newest row was already visible. */
object ReaderScrollPolicy {
    fun followLatest(wasAtLatest: Boolean, before: List<Long>, after: List<Long>): Boolean {
        if (before.isEmpty()) return after.isNotEmpty()
        return wasAtLatest && after.lastOrNull() != before.lastOrNull()
    }
}

enum class SwipeDirection { RIGHT_TO_LEFT, LEFT_TO_RIGHT }

enum class ReaderAction { TOGGLE_SURFACE, BACKGROUND_APP }

/**
 * Horizontal swipe → reader action, as confirmed by the product owner: right-to-left (dx < 0)
 * toggles the session browser and the conversation; left-to-right (dx > 0) is Back: from a
 * conversation to the browser, and from the browser the app goes to the background (the task and
 * its state stay alive). Vertical movement always scrolls.
 */
object ReaderGestureMapping {
    const val STATUS = "CONFIRMED"

    fun action(direction: SwipeDirection): ReaderAction = when (direction) {
        SwipeDirection.RIGHT_TO_LEFT -> ReaderAction.TOGGLE_SURFACE
        SwipeDirection.LEFT_TO_RIGHT -> ReaderAction.BACKGROUND_APP
    }
}

/**
 * One pointer's horizontal-swipe arbitration against native scrolling and taps. It claims the
 * gesture (so the caller consumes further movement) only once horizontal travel passes the touch
 * slop while dominating vertical travel; anything another handler consumed first (a list scroll)
 * or that starts vertical is rejected for the rest of the gesture.
 */
class SwipeTracker(
    private val touchSlopPx: Float,
    private val minDistancePx: Float,
    private val dominance: Float = 2f,
) {
    private enum class State { TRACKING, CLAIMED, REJECTED }

    private var state = State.TRACKING

    /** Cumulative travel since touch-down. Returns true while this tracker owns the gesture. */
    fun onMove(dx: Float, dy: Float, consumedByOther: Boolean): Boolean {
        val ax = kotlin.math.abs(dx)
        val ay = kotlin.math.abs(dy)
        if (state == State.TRACKING) {
            state = when {
                consumedByOther -> State.REJECTED
                ay > touchSlopPx && ay >= ax -> State.REJECTED
                ax > touchSlopPx && ax > dominance * ay -> State.CLAIMED
                else -> State.TRACKING
            }
        }
        return state == State.CLAIMED
    }

    fun onUp(dx: Float, dy: Float): SwipeDirection? {
        val claimed = state == State.CLAIMED
        state = State.TRACKING
        val ax = kotlin.math.abs(dx)
        if (!claimed || ax < minDistancePx || ax <= dominance * kotlin.math.abs(dy)) return null
        return if (dx < 0) SwipeDirection.RIGHT_TO_LEFT else SwipeDirection.LEFT_TO_RIGHT
    }
}


/**
 * The Watch's talk gesture: a stationary press of [HOLD_MS] anywhere on the main screen toggles
 * recording (start, then a new press to stop). One press fires at most once. Moving past the touch
 * slop (cumulative, so out and back still counts), movement a child (a list) consumed, a second
 * finger, an interruption (bezel, the screen changing, the app leaving the screen) or releasing
 * early cancels it for good. Once it fired, the rest of that press is swallowed so the release is
 * not also a tap, a scroll or a swipe.
 */
class HoldToggleTracker(private val touchSlopPx: Float) {
    private enum class State { PENDING, CANCELLED, FIRED, ENDED }

    private var state = State.PENDING

    /** The press fired and is still down: its events belong to no one else. */
    val swallowing: Boolean get() = state == State.FIRED

    /** Cumulative travel since touch-down. */
    fun onMove(dx: Float, dy: Float, consumedByOther: Boolean) {
        if (state != State.PENDING) return
        if (consumedByOther || dx * dx + dy * dy > touchSlopPx * touchSlopPx) state = State.CANCELLED
    }

    fun onOtherPointer() = cancel()

    fun onInterrupted() = cancel()

    fun onUp() {
        state = State.ENDED
    }

    /** The press stayed down and still for [HOLD_MS]: true exactly once, if nothing cancelled it. */
    fun onHoldElapsed(): Boolean {
        if (state != State.PENDING) return false
        state = State.FIRED
        return true
    }

    private fun cancel() {
        if (state == State.PENDING) state = State.CANCELLED
    }

    companion object {
        /** Deliberately longer than the platform long-press (~500 ms). */
        const val HOLD_MS = 1_000L
    }
}
