package com.rumi.hermesvoice.core.net

import com.rumi.hermesvoice.core.HermesAuthRequiredException
import com.rumi.hermesvoice.core.HermesHttpException
import com.rumi.hermesvoice.core.HermesProtocolException
import com.rumi.hermesvoice.core.SpokenAudio
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.auth.HermesTokenStore
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveProfileSelection
import com.rumi.hermesvoice.core.live.LiveReplayOverlap
import com.rumi.hermesvoice.core.live.LivePriorVoice
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveStartupContext
import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.core.live.LiveStartupProfile
import com.rumi.hermesvoice.core.live.LiveWire
import com.rumi.hermesvoice.core.live.StartupContextReason
import com.rumi.hermesvoice.core.sessions.HermesSessionsApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.rumi.hermesvoice.core.live.StockLiveProfile
import okhttp3.Call
import okhttp3.Authenticator
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Speech half of the voice turn: the dashboard's existing audio relay routes, nothing new. */
interface HermesSpeechGateway {
    suspend fun transcribe(audio: ByteArray, mimeType: String): String
    suspend fun speak(text: String): SpokenAudio
}

/** One stored session row (`GET /api/sessions`, `GET /api/sessions/{id}`). */
data class StoredSession(
    val id: String,
    val source: String,
    val title: String,
    val preview: String,
    val startedAt: Double,
    val lastActive: Double,
    val messageCount: Int,
    val archived: Boolean,
    /** `sessions.created_source`: stamped once when the row is created; null when the server has no value (or no such field). */
    val createdSource: String? = null,
    val parentSessionId: String? = null,
    val endReason: String? = null,
    val endedAt: Double? = null,
    /** On a list row that is a compression chain projected onto its tip: the chain's root id, all ids root-first, and the kind. */
    val lineageRootId: String? = null,
    val lineageIds: List<String> = emptyList(),
    val continuationKind: String? = null,
    /** `sessions.pinned`. The list back-fills every pinned row a page window missed, archived or not, after that window. */
    val pinned: Boolean = false,
) {
    companion object {
        private fun text(json: JSONObject, key: String): String? =
            if (json.isNull(key)) null else json.optString(key).trim().takeIf { it.isNotEmpty() }

        fun fromJson(json: JSONObject): StoredSession = StoredSession(
            id = json.optString("id"),
            source = json.optString("source"),
            title = json.optString("title").takeUnless { json.isNull("title") }.orEmpty(),
            preview = json.optString("preview").takeUnless { json.isNull("preview") }.orEmpty(),
            startedAt = json.optDouble("started_at", 0.0).takeUnless { it.isNaN() } ?: 0.0,
            lastActive = json.optDouble("last_active", json.optDouble("started_at", 0.0)).takeUnless { it.isNaN() } ?: 0.0,
            messageCount = json.optInt("message_count"),
            archived = json.optBoolean("archived", false),
            createdSource = text(json, "created_source"),
            parentSessionId = text(json, "parent_session_id"),
            endReason = text(json, "end_reason"),
            endedAt = if (json.isNull("ended_at")) null else json.optDouble("ended_at").takeUnless { it.isNaN() },
            lineageRootId = text(json, "_lineage_root_id"),
            lineageIds = json.optJSONArray("_lineage_ids")?.let { ids -> (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotEmpty) } }.orEmpty(),
            continuationKind = text(json, "continuation_kind"),
            pinned = json.optBoolean("pinned", false),
        )
    }
}

data class StoredSessionPage(val sessions: List<StoredSession>, val total: Int)

enum class ArchivedFilter(val wire: String) { EXCLUDE("exclude"), ONLY("only"), INCLUDE("include") }

/** A displayable transcript row. Tool rows, `display_kind: hidden` rows and the server's typed internal rows are dropped by [HistoryPage.parse]. */
data class HistoryMessage(val rowId: Long, val role: String, val text: String, val timestamp: Double, val truncated: Boolean = false,
    val messageUid: String = "", val finishReason: String? = null, val hasToolCalls: Boolean = false, val rawKnown: Boolean = true,
    val hidden: Boolean = false, val queuedPrompt: Boolean = false, val projectedOwnPrompt: Boolean = false, val scaffold: Boolean = false,
    val completedUserRowId: Long? = null, val persistedFinal: Boolean = false) {
    val routingOwnPrompt: Boolean get() = role == "user" && (projectedOwnPrompt ||
        com.rumi.hermesvoice.core.voice.RoutingContract.isOwnPrompt(text))
    /** An assistant row that is exactly the gateway's silence marker is a control, not a message. */
    val silentControl: Boolean get() = role == "assistant" && !hasToolCalls && SilentControl.isWholeResponse(text)
    /** Explicit stop or a successful committed-turn witness. Unproved length/tool/verification continuations are not finals. */
    val final: Boolean get() = role == "assistant" && (finishReason == "stop" || (persistedFinal && !terminalStep)) && !hasToolCalls && text.isNotBlank() && !silentControl
    /** A completed tool-call step cannot become an assistant final. A blank stop row
     * can still be filled in by the persistent transcript writer. */
    val terminalStep: Boolean get() = role == "assistant" &&
        (finishReason in setOf("error", "interrupted", "cancelled", "tool_calls", "function_call") ||
            (hasToolCalls && finishReason == "stop") || silentControl)
    val terminalTurn: Boolean get() = final || (role == "assistant" &&
        (finishReason in setOf("error", "interrupted", "cancelled") || silentControl))
    /** Visible length-limited content is a receipt, not an authoritative final. */
    val received: Boolean get() = role == "assistant" && !hasToolCalls && text.isNotBlank() && !silentControl &&
        (finishReason == null || finishReason == "stop" || finishReason == "length")
}

/** A returned row the projection decided not to show. Identity only (never a body): it names the stale copies a newer page makes obsolete. */
data class SuppressedRow(val rowId: Long, val uid: String)

/**
 * [rawIds] are the ids of every row the server returned, shown or not, in the server's order; [messages] keeps the shown ones only.
 * [suppressed] names the returned rows that were hidden by an internal kind or as a whole-response silent control.
 * [blankStops] identifies empty assistant stops whose body may still be written, without projecting a message.
 */
data class HistoryPage(val sessionId: String, val messages: List<HistoryMessage>, val returned: Int, val rawIds: List<Long> = emptyList(),
    val suppressed: List<SuppressedRow> = emptyList(), val nextCursor: String? = null, val blankStops: List<Long> = emptyList()) {
    companion object {
        private val VISIBLE_ROLES = setOf("user", "assistant")

        /** Rows the server stamps as its own synthetic input or delivery (background-process completions, delegation deliveries): the model reads them, the transcript does not show them. */
        private val INTERNAL_DISPLAY_KINDS = setOf("hidden", "internal_notification", "async_delegation_complete", "process_complete")

        /** An absent or JSON-null kind is untyped; Android reads a JSON null as the string "null", so only a real string is a named kind. */
        private fun kindOf(row: JSONObject): String = if (row.isNull("display_kind")) "" else row.optString("display_kind")

        /** `GET /api/sessions/{id}/messages`: `display_content` (desktop projection) wins over raw `content`. */
        fun parse(json: JSONObject, rawRouting: Boolean = false): HistoryPage {
            val rows = json.optJSONArray("messages") ?: JSONArray()
            val suppressed = ArrayList<SuppressedRow>()
            val blankStops = ArrayList<Long>()
            val messages = (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val role = row.optString("role")
                if (role !in VISIBLE_ROLES) return@mapNotNull null
                val kind = kindOf(row)
                val uid = if (row.isNull("message_uid")) "" else row.optString("message_uid").takeUnless { it == "null" }.orEmpty()
                if (!rawRouting && kind in INTERNAL_DISPLAY_KINDS) {
                    if (row.has("id")) suppressed += SuppressedRow(row.optLong("id"), uid)
                    return@mapNotNull null
                }
                val useRaw = rawRouting && row.has("content") && !row.isNull("content")
                val text = contentText(if (!useRaw && row.has("display_content")) row.opt("display_content") else row.opt("content")).trim()
                if (!rawRouting && text.isEmpty()) {
                    if (role == "assistant" && kind.isEmpty() && row.optString("finish_reason") == "stop" &&
                        (row.optJSONArray("tool_calls")?.length() ?: 0) == 0 &&
                        (!row.has("display_content") || contentText(row.opt("content")).isBlank())) {
                        row.optLong("id").takeIf { it > 0 }?.let { blankStops += it }
                    }
                    return@mapNotNull null
                }
                if (!rawRouting && role == "assistant" && kind.isEmpty() && row.optJSONArray("tool_calls").let { it == null || it.length() == 0 } &&
                    SilentControl.isWholeResponse(text)) {
                    if (row.has("id")) suppressed += SuppressedRow(row.optLong("id"), uid)
                    return@mapNotNull null
                }
                HistoryMessage(row.optLong("id", -1), role, text, row.optDouble("timestamp", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    messageUid = uid,
                    finishReason = row.optString("finish_reason").takeUnless { it.isBlank() || it == "null" },
                    hasToolCalls = row.optJSONArray("tool_calls")?.length()?.let { it > 0 } == true,
                    rawKnown = !rawRouting || (useRaw && (role != "user" || text.isNotBlank())),
                    hidden = kind in INTERNAL_DISPLAY_KINDS || (rawRouting && role == "user" && kind.isNotEmpty()),
                    queuedPrompt = row.optJSONObject("display_metadata")?.optBoolean("_queued_prompt") == true,
                    projectedOwnPrompt = rawRouting && role == "user" &&
                        com.rumi.hermesvoice.core.voice.RoutingContract.isOwnPrompt(contentText(row.opt("display_content")).trim()),
                    scaffold = rawRouting && role == "user" && kind in INTERNAL_DISPLAY_KINDS &&
                        !com.rumi.hermesvoice.core.voice.RoutingContract.isOwnPrompt(text) &&
                        !com.rumi.hermesvoice.core.voice.RoutingContract.isOwnPrompt(contentText(row.opt("display_content")).trim()))
            }
            val pagination = json.optJSONObject("pagination")
            val rawIds = (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.takeIf { it.has("id") }?.optLong("id") }
            return HistoryPage(json.optString("session_id"), messages, pagination?.optInt("returned", rows.length()) ?: rows.length(), rawIds, suppressed,
                (pagination?.opt("next_cursor") as? String)?.takeIf(String::isNotBlank), blankStops)
        }

        /** Content is a string or an OpenAI-style parts list; only text parts are shown. */
        fun contentText(content: Any?): String = when (content) {
            null, JSONObject.NULL -> ""
            is String -> content
            is JSONArray -> (0 until content.length()).mapNotNull { i ->
                when (val part = content.opt(i)) {
                    is String -> part
                    is JSONObject -> part.optString("text").takeIf { part.optString("type", "text") == "text" }
                    else -> null
                }
            }.joinToString("\n")
            is JSONObject -> content.optString("text")
            else -> content.toString()
        }
    }
}

/** Only the facts needed for the billing notice. Hermes reports the last move, which can also be API key to Nous. */
data class LiveAuthFallback(val to: Destination, val quota: Boolean, val fromApiKey: Boolean = false) {
    enum class Destination { API_KEY, NOUS }

    companion object {
        internal fun parse(value: JSONObject?): LiveAuthFallback? {
            if (value == null) return null
            val to = when (value.opt("to")) {
                "api_key" -> Destination.API_KEY
                "nous" -> Destination.NOUS
                else -> return null
            }
            return LiveAuthFallback(to, value.opt("reason") == "quota", value.opt("from") == "api_key")
        }
    }
}

data class LiveSessionAnswer(val id: String, val sdp: String, val dialect: LiveDialect,
                             val authFallback: LiveAuthFallback? = null)

data class LivePostHistoryCounts(
    val developer: Int, val user: Int, val assistant: Int, val adjacentDuplicates: Int,
    val priorVoiceUser: Int = 0, val priorVoiceAssistant: Int = 0,
)

/**
 * Client for the authenticated dashboard REST surface the Phone uses directly:
 * `/auth/native/token` + `/auth/native/refresh` (RFC 8252 bearer pair), `/api/auth/ws-ticket`,
 * `/api/audio/transcribe`, `/api/audio/speak`, and the session routes (`GET /api/sessions`,
 * `GET /api/sessions/{id}`, `GET /api/sessions/{id}/messages`, `PATCH /api/sessions/{id}`).
 * A 401 triggers one coalesced refresh; if the refresh is rejected the stored pair is cleared and
 * [HermesAuthRequiredException] is raised.
 */
class HermesDashboardClient(
    val endpoint: HermesDashboardEndpoint,
    private val http: OkHttpClient,
    private val tokens: HermesTokenStore,
    private val profile: String? = null,
    private val liveProfileEnabled: Boolean = false,
    private val livePostHistoryCounts: ((LivePostHistoryCounts) -> Unit)? = null,
) : HermesSpeechGateway, HermesSessionsApi, StoredFileSource {
    private val refreshLock = Mutex()
    private val wireProfile = profile?.trim()?.takeIf(String::isNotEmpty)

    suspend fun exchangeNativeCode(code: String, codeVerifier: String, persist: Boolean = true): HermesBearerSession = withContext(Dispatchers.IO) {
        val body = JSONObject().put("code", code).put("code_verifier", codeVerifier)
        val url = endpoint.route("auth/native/token")
        val binding = liveProfileLoginBinding()?.takeIf { url.isHttps }
        val session = execute(request(url, "POST", body, bearer = null), if (binding != null) privateHttp else http).use {
            if (it.code != 200) throw HermesHttpException(it.code, "native token exchange failed (${it.code})")
            if (binding != null && !isDirectTlsResponse(it, url))
                throw HermesProtocolException("native token exchange did not use the configured HTTPS endpoint")
            HermesBearerSession.fromJson(it.body?.string().orEmpty()).copy(liveProfileLogin = binding)
        }
        if (persist) {
            forgetLiveStartupProfile()
            tokens.save(session)
        }
        session
    }

    fun signOutLocally() {
        forgetLiveStartupProfile()
        tokens.clear()
    }

    fun isSignedIn(): Boolean = tokens.load() != null

    suspend fun mintWsTicket(): String {
        val json = authorized(endpoint.route("api/auth/ws-ticket"), "POST", JSONObject(), scoped = false)
        return json.optString("ticket").ifBlank { throw HermesProtocolException("ws-ticket response has no ticket") }
    }

    private fun liveProfileLoginBinding(): String? {
        if (!liveProfileEnabled) return null
        val selection = LiveProfileSelection.fromSetting(profile) ?: return null
        return "$endpoint\n${selection.setting}"
    }

    private val privateHttp by lazy {
        http.newBuilder().cache(null).followRedirects(false).followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE).retryOnConnectionFailure(false).build()
    }

    private val profileHttp by lazy { privateHttp.newBuilder().callTimeout(PROFILE_READ_MS, TimeUnit.MILLISECONDS).build() }

    private fun isDirectTlsResponse(response: Response, url: HttpUrl): Boolean =
        url.isHttps && response.request.url == url && response.handshake != null &&
            response.cacheResponse == null && response.priorResponse == null

    private fun isDirectProfileResponse(response: Response, url: HttpUrl): Boolean =
        response.request.url == url && (!url.isHttps || response.handshake != null) &&
            response.cacheResponse == null && response.priorResponse == null &&
            response.header("Age") == null && response.header("Location") == null && !response.cacheControl.isPublic

    private fun profileLoginMatches(session: HermesBearerSession): Boolean {
        val binding = liveProfileLoginBinding() ?: return false
        // A legacy login belongs to the same store and connection epoch as every other dashboard call.
        return session.liveProfileLogin == null || session.liveProfileLogin == binding
    }

    private fun currentProfileLogin(session: HermesBearerSession, load: () -> HermesBearerSession? = tokens::load): Boolean =
        profileLoginMatches(session) && load() == session

    private suspend fun <T> withPrivateCall(client: OkHttpClient, request: Request, block: suspend (Call) -> T): T =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val call = client.newCall(request)
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try { block(call) } finally { watcher.cancel() }
            }
        }

    private class StockRead(val json: JSONObject? = null, val status: Int = 0,
                            val transportError: Class<out IOException>? = null)

    // The client fixes endpoint and selector. Phone wiring also fixes the local sign-in epoch.
    private data class ProfileLogin(val provider: String, val userId: String, val binding: String?) {
        constructor(session: HermesBearerSession) : this(session.provider, session.userId, session.liveProfileLogin)
    }

    private class ProfileMemory(val login: ProfileLogin) {
        @Volatile var home: String? = null
        val documents = AtomicReference(DocumentCache(0, null))

        fun saveDocuments(sequence: Long, profile: RememberedProfile?) {
            documents.updateAndGet { if (sequence >= it.sequence) DocumentCache(sequence, profile) else it }
        }
    }

    // Keep the sequence even after clearing so an older read cannot restore the cache.
    private class DocumentCache(val sequence: Long, val profile: RememberedProfile?)
    private class RememberedProfile(val profile: LiveStartupProfile, val savedAt: Long)
    private class WarmProfileRejected : RuntimeException()

    private class FullProfileRead(val memory: ProfileMemory, @Volatile var session: HermesBearerSession) {
        lateinit var result: Deferred<LiveStartupContext>
        var readers = 0
        @Volatile var refreshReaders = 0
        @Volatile var snapshot: () -> LiveStartupContext = { LiveStartupContext(profileReason = StartupContextReason.TIMEOUT) }
    }

    private val profileMemory = AtomicReference<ProfileMemory?>()
    private val profileReadSequence = AtomicLong()
    private val profileReadLock = Any()
    private var profileEpoch = 0L
    private var fullProfileRead: FullProfileRead? = null
    internal var profileCacheClock: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }

    fun forgetLiveStartupProfile() {
        synchronized(profileReadLock) {
            profileEpoch++
            profileMemory.set(null)
            fullProfileRead?.result?.cancel()
        }
    }

    suspend fun liveStartupProfile(defaultOnly: Boolean = false): LiveStartupProfile? =
        readLiveStartupProfile(defaultOnly).profile

    /** Allow the POST deadline to snapshot fresh and remembered documents without ending this read. */
    suspend fun readLiveStartupProfile(
        defaultOnly: Boolean = false, trackCompleted: ((() -> LiveStartupContext) -> Unit)? = null,
    ): LiveStartupContext = acquireLiveStartupProfile(defaultOnly, allowRefresh = true, trackCompleted)

    suspend fun readLiveStartupProfileForCall(
        defaultOnly: Boolean, onRemembered: () -> Unit, trackCompleted: (() -> LiveStartupContext) -> Unit,
    ): LiveStartupContext = acquireLiveStartupProfile(defaultOnly, allowRefresh = true, trackCompleted, onRemembered)

    /** Check fast-path eligibility at admission using the current login and remembered documents. */
    fun hasRememberedLiveStartupProfile(defaultOnly: Boolean): Boolean {
        val memory = profileMemory.get() ?: return false
        if (!liveProfileEnabled || startupProfileSelection(defaultOnly) == null || rememberedDocuments(memory) == null) return false
        val session = tokens.loadReadOnly() ?: return false
        return profileLoginMatches(session) && ProfileLogin(session) == memory.login && profileMemory.get() === memory
    }

    suspend fun warmLiveStartupProfile() {
        acquireLiveStartupProfile(defaultOnly = false, allowRefresh = false)
    }

    private fun startupProfileSelection(defaultOnly: Boolean): LiveProfileSelection? =
        LiveProfileSelection.fromSetting(profile)?.takeUnless { defaultOnly && it.setting.isNotEmpty() }

    private suspend fun acquireLiveStartupProfile(
        defaultOnly: Boolean, allowRefresh: Boolean, trackCompleted: ((() -> LiveStartupContext) -> Unit)? = null,
        onRemembered: (() -> Unit)? = null,
    ): LiveStartupContext {
        if (!liveProfileEnabled) return LiveStartupContext(profileReason = StartupContextReason.DISABLED)
        val requested = startupProfileSelection(defaultOnly)
            ?: return LiveStartupContext(profileReason = StartupContextReason.NOT_DELIVERABLE)
        val epoch = synchronized(profileReadLock) { profileEpoch }
        val load = if (allowRefresh) tokens::load else tokens::loadReadOnly
        val initialSession = withContext(Dispatchers.IO) { load() }
        if (initialSession == null || !profileLoginMatches(initialSession)) {
            synchronized(profileReadLock) {
                if (epoch != profileEpoch) return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
                forgetLiveStartupProfile()
            }
            return LiveStartupContext(profileReason = if (initialSession == null) StartupContextReason.NO_LOGIN else StartupContextReason.LOGIN_CHANGED)
        }
        val memory = synchronized(profileReadLock) {
            if (epoch != profileEpoch) return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
            val login = ProfileLogin(initialSession)
            val previous = profileMemory.get()
            previous?.takeIf { it.login == login } ?: ProfileMemory(login).also {
                if (previous != null) profileEpoch++
                profileMemory.set(it)
                fullProfileRead?.result?.cancel()
            }
        }
        // A reader's cancellation releases its interest. The remaining readers still own the work.
        var session: HermesBearerSession = initialSession
        var retried = false
        while (true) {
            val (read, joined) = synchronized(profileReadLock) {
                if (profileMemory.get() !== memory) return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
                val existing = fullProfileRead?.takeUnless { it.result.isCompleted }
                if (!retried && onRemembered != null && rememberedDocuments(memory) != null) return@synchronized null to false
                if (existing != null) {
                    if (existing.result.isCancelled || (retried && existing.session != session)) existing to false
                    else {
                        existing.readers++
                        if (allowRefresh) existing.refreshReaders++
                        existing to true
                    }
                } else FullProfileRead(memory, session).also {
                    it.readers = 1
                    if (allowRefresh) it.refreshReaders = 1
                    val sequence = profileReadSequence.incrementAndGet()
                    it.result = CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) {
                        performFullProfileRead(requested, it, sequence, load)
                    }
                    fullProfileRead = it
                    it.result.invokeOnCompletion { _ ->
                        synchronized(profileReadLock) {
                            if (fullProfileRead === it) fullProfileRead = null
                        }
                    }
                    it.result.start()
                } to true
            }
            if (read == null) {
                val sequence = profileReadSequence.incrementAndGet()
                checkNotNull(onRemembered).invoke()
                if (requested.setting.isNotEmpty()) return rememberedProfileContext(memory, session)
                val proof = AtomicReference(LiveStartupContext(profileReason = StartupContextReason.TIMEOUT))
                trackCompleted?.invoke(proof::get)
                return withContext(Dispatchers.IO) {
                    proveRememberedProfile(requested, session, memory, sequence, allowRefresh).also(proof::set)
                }
            }
            // Drain cancelled work or a read using another pair before starting new work.
            if (!joined) {
                read.result.join()
                if (retried) {
                    val current = withContext(Dispatchers.IO) { load() }
                    if (current == null || ProfileLogin(current) != memory.login)
                        return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
                    session = current
                }
                continue
            }
            val result = try {
                trackCompleted?.invoke { read.snapshot() }
                read.result.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (profileMemory.get() !== memory) return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
                throw cancelled
            } finally {
                val draining = synchronized(profileReadLock) {
                    if (allowRefresh) read.refreshReaders--
                    if (--read.readers == 0) read.result.cancel()
                    read.result.isCancelled
                }
                // Keep the application's warm-up lock until cancelled requests have shut down.
                if (!allowRefresh && draining) withContext(NonCancellable) { read.result.join() }
            }
            if (retried || result.profileReason != StartupContextReason.LOGIN_CHANGED || profileMemory.get() !== memory) return result
            trackCompleted?.invoke { result }
            val current = withContext(Dispatchers.IO) { load() } ?: return result
            if (ProfileLogin(current) != memory.login ||
                (current.accessToken == read.session.accessToken && current.refreshToken == read.session.refreshToken)) return result
            // This reader can rejoin with the rotated pair, using the same deadline and cache owner.
            session = current
            retried = true
        }
    }

    private fun rememberedDocuments(memory: ProfileMemory): RememberedProfile? {
        val cache = memory.documents.get()
        val cached = cache.profile ?: return null
        if (profileCacheClock() - cached.savedAt in 0 until PROFILE_CACHE_MS) return cached
        memory.documents.compareAndSet(cache, DocumentCache(cache.sequence, null))
        return null
    }

    private suspend fun proveRememberedProfile(
        requested: LiveProfileSelection, session: HermesBearerSession, memory: ProfileMemory, sequence: Long, allowRefresh: Boolean,
    ): LiveStartupContext {
        fun loginCurrent(candidate: HermesBearerSession) =
            profileMemory.get() === memory && ProfileLogin(candidate) == memory.login && currentProfileLogin(candidate)
        // A concurrent refresh can replace the pair before the rejected proof response is consumed.
        var rejected = false
        var retriedTransport = false
        suspend fun prove(candidate: HermesBearerSession): StockRead {
            suspend fun requestProof() = readStockProfile(
                endpoint.route("api/profiles/active"), requested.profile, candidate, checkScope = true,
                onUnauthorized = { rejected = true }, loginCurrent = { loginCurrent(candidate) },
            )
            val first = requestProof()
            if (first.transportError == null || rejected || retriedTransport || !loginCurrent(candidate)) return first
            // A dropped connection can leave a usable cache without proof. Retry this GET once within the same startup deadline.
            retriedTransport = true
            return requestProof()
        }

        var proofSession = session
        var scope = prove(session)
        if (rejected && allowRefresh && profileMemory.get() === memory) {
            proofSession = refreshForProfile(session, memory)
                ?: return LiveStartupContext(profileReason = StartupContextReason.REFRESH_FAILED)
            rejected = false
            scope = prove(proofSession)
        }
        if (!loginCurrent(proofSession))
            return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
        if (scope.status == 401) return LiveStartupContext(profileReason = StartupContextReason.UNAUTHORIZED)
        if (scope.transportError != null)
            return LiveStartupContext(profileReason = StartupContextReason.ERROR, profileError = scope.transportError)
        if (scope.json?.opt("current") != "default") {
            memory.saveDocuments(sequence, null)
            return LiveStartupContext()
        }
        return rememberedProfileContext(memory, proofSession)
    }

    private fun rememberedProfileContext(memory: ProfileMemory, session: HermesBearerSession): LiveStartupContext {
        if (profileMemory.get() !== memory) return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
        val cached = rememberedDocuments(memory)?.profile?.fillMissing(null, session, emptySet())
        return LiveStartupContext(cached, if (cached == null) StartupContextReason.EMPTY else StartupContextReason.CACHED)
    }

    private suspend fun performFullProfileRead(
        requested: LiveProfileSelection, read: FullProfileRead, sequence: Long, load: () -> HermesBearerSession?,
    ): LiveStartupContext {
        val session = read.session
        val memory = read.memory
        val result = try {
            readStartupProfile(requested, session, memory, sequence, { read.snapshot = it },
                stopOnUnauthorized = { read.refreshReaders == 0 }) { currentProfileLogin(session, load) }
        } catch (_: WarmProfileRejected) {
            LiveStartupContext(profileReason = StartupContextReason.UNAUTHORIZED)
        }
        if (read.refreshReaders == 0 || result.profileReason != StartupContextReason.UNAUTHORIZED) return result
        val refreshed = refreshForProfile(session, memory) ?: return LiveStartupContext(profileReason = StartupContextReason.REFRESH_FAILED)
        read.session = refreshed
        if (!currentProfileLogin(refreshed) || ProfileLogin(refreshed) != memory.login || profileMemory.get() !== memory)
            return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
        return readStartupProfile(requested, refreshed, memory, sequence, { read.snapshot = it }) { currentProfileLogin(refreshed) }
    }

    private suspend fun refreshForProfile(session: HermesBearerSession, memory: ProfileMemory): HermesBearerSession? = withContext(Dispatchers.IO) {
        try { refreshAfterRejection(session, profileOwner = memory).also { currentCoroutineContext().ensureActive() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
    }

    /** Keep completed documents if a sibling stalls. The caller owns the outer startup deadline. */
    private suspend fun readStartupProfile(
        requested: LiveProfileSelection, session: HermesBearerSession, remembered: ProfileMemory, sequence: Long,
        trackCompleted: ((() -> LiveStartupContext) -> Unit), stopOnUnauthorized: () -> Boolean = { false },
        loginCurrent: () -> Boolean,
    ): LiveStartupContext {
        val name = requested.profile
        val scopeAllowed = AtomicReference<Boolean?>(true.takeIf { requested.setting.isNotEmpty() })
        val unauthorized = AtomicBoolean()
        // An empty string records confirmed absence. Missing entries can still use remembered text.
        val soulText = AtomicReference<String?>()
        val memoryDocs = AtomicReference<Map<String, String>>(emptyMap())
        val rosterHome = AtomicReference<String?>()
        val previousHome = remembered.home

        fun rejected() {
            unauthorized.set(true)
            if (stopOnUnauthorized()) throw WarmProfileRejected()
        }

        fun rememberHome() {
            if (scopeAllowed.get() == true && !unauthorized.get()) rosterHome.get()?.let { remembered.home = it }
        }

        fun freshDocuments(): Map<String, String> {
            val docs = memoryDocs.get().toMutableMap()
            soulText.get()?.let { docs["SOUL.md"] = it }
            return docs
        }

        fun timedOutProfile(): LiveStartupContext {
            if (profileMemory.get() !== remembered) return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
            if (scopeAllowed.get() != true || unauthorized.get()) return LiveStartupContext(profileReason = StartupContextReason.TIMEOUT)
            val cache = remembered.documents.get()
            val docs = freshDocuments()
            val fresh = LiveStartupProfile.native(docs, session)
            val cached = cache.profile
            val profile = when {
                cached == null -> fresh
                profileCacheClock() - cached.savedAt in 0 until PROFILE_CACHE_MS ->
                    cached.profile.fillMissing(fresh, session, docs.filterValues(String::isBlank).keys)
                else -> {
                    if (sequence >= cache.sequence) remembered.documents.compareAndSet(cache, DocumentCache(sequence, null))
                    fresh
                }
            }
            return LiveStartupContext(profile, when {
                !profile?.cachedDocuments.isNullOrEmpty() -> StartupContextReason.CACHED
                profile?.hasAllDocuments() == true -> StartupContextReason.OK
                else -> StartupContextReason.TIMEOUT
            })
        }
        trackCompleted(::timedOutProfile)

        suspend fun get(url: HttpUrl, checkScope: Boolean = false): StockRead =
            readStockProfile(url, name, session, checkScope, ::rejected, loginCurrent)

        suspend fun memory(home: String, file: String, docs: MutableMap<String, String>): Boolean {
            val path = "$home/memories/$file"
            suspend fun fileGet(route: String): StockRead {
                if (unauthorized.get() || scopeAllowed.get() == false) return StockRead()
                val url = endpoint.route(route).newBuilder()
                    .addQueryParameter("profile", name).addQueryParameter("path", path).build()
                return get(url)
            }
            val first = fileGet("api/fs/stat")
            val before = first.json?.let { StockLiveProfile.local(it, path) }
            if (first.status == 404 || before?.size == 0L) {
                docs[file] = ""
                return true
            }
            if (before == null) return false
            val row = fileGet("api/fs/read-text").json ?: return false
            val text = StockLiveProfile.memory(row, path, before) ?: return false
            val last = fileGet("api/fs/stat")
            val after = last.json?.let { StockLiveProfile.local(it, path) }
            docs[file] = when {
                last.status == 404 || after?.size == 0L -> ""
                after == before -> text
                else -> return false
            }
            return true
        }

        fun CoroutineScope.readMemory(home: String): Deferred<Boolean> {
            val docs = ConcurrentHashMap<String, String>()
            memoryDocs.set(docs)
            return async {
                val user = async { memory(home, "USER.md", docs) }
                val memory = async { memory(home, "MEMORY.md", docs) }
                val userComplete = user.await()
                memory.await() && userComplete
            }
        }

        var extension: LiveStartupProfile? = null
        var successful = false
        suspend fun read() = coroutineScope {
            // An unscoped POST targets the running dashboard. Proof gates even results read speculatively.
            val scope = if (requested.setting.isEmpty()) async {
                val scope = get(endpoint.route("api/profiles/active"), checkScope = true)
                if (scope.json?.opt("current") != "default") {
                    if (scope.status != 401) {
                        scopeAllowed.set(false)
                        if (scope.transportError == null && loginCurrent()) remembered.saveDocuments(sequence, null)
                    }
                    false
                } else {
                    scopeAllowed.set(true)
                    rememberHome()
                    true
                }
            } else null
            val soul = async {
                get(endpoint.route("api/profiles/$name/soul")).also {
                    val row = it.json
                    soulText.set(if (it.status == 404 || row?.let(StockLiveProfile::soulAbsent) == true) ""
                        else row?.let(StockLiveProfile::soul))
                }
            }
            val earlyFiles = previousHome?.let { readMemory(it) }
            val roster = async {
                val response = get(endpoint.route("api/profiles"))
                val home = response.json?.let { StockLiveProfile.directory(it, name) }
                rosterHome.set(home)
                rememberHome()
                val files = if (home == previousHome) earlyFiles else {
                    earlyFiles?.cancel()
                    memoryDocs.set(emptyMap())
                    home?.let { readMemory(it) }
                }
                response.status to (files?.await() == true)
            }
            if (scope?.await() == false) {
                soul.cancel()
                roster.cancel()
                earlyFiles?.cancel()
                return@coroutineScope
            }
            val soulRead = soul.await()
            val (rosterStatus, filesComplete) = roster.await()
            if (unauthorized.get()) return@coroutineScope
            // Only absent stock routes permit the legacy extension. Never fill a denied or invalid file.
            if (soulRead.status in setOf(404, 405) && rosterStatus in setOf(404, 405)) {
                extension = pluginProfile(requested, session, loginCurrent, ::rejected)
                successful = extension != null
            } else {
                successful = filesComplete && soulText.get() != null
            }
        }
        val complete = withTimeoutOrNull(PROFILE_READ_MS) { read(); true } == true
        currentCoroutineContext().ensureActive()
        if (!loginCurrent() || profileMemory.get() !== remembered)
            return LiveStartupContext(profileReason = StartupContextReason.LOGIN_CHANGED)
        if (scopeAllowed.get() != false && unauthorized.get()) return LiveStartupContext(profileReason = StartupContextReason.UNAUTHORIZED)
        if (!complete) return timedOutProfile()
        val profile = extension?.takeIf { it.hasDocuments() } ?: if (scopeAllowed.get() == true && !unauthorized.get())
            LiveStartupProfile.native(freshDocuments(), session) else null
        if (successful) remembered.saveDocuments(sequence, profile?.let { RememberedProfile(it.forCache(), profileCacheClock()) })
        return LiveStartupContext(profile, if (profile == null) StartupContextReason.EMPTY else StartupContextReason.OK)
    }

    private suspend fun readStockProfile(
        url: HttpUrl, name: String, session: HermesBearerSession, checkScope: Boolean,
        onUnauthorized: () -> Unit = {}, loginCurrent: () -> Boolean,
    ): StockRead {
        val read = request(url, "GET", null, session.accessToken).newBuilder()
            .header("Cache-Control", "no-store").build()
        return try {
            withPrivateCall(profileHttp, read) { call ->
                if (!loginCurrent()) return@withPrivateCall StockRead()
                call.await().use { response ->
                    if (!isDirectProfileResponse(response, url)) return@use StockRead()
                    if (response.code == 401) onUnauthorized()
                    if (!loginCurrent()) return@use StockRead()
                    if (response.code != 200) return@use StockRead(status = response.code)
                    val media = response.body?.contentType()
                    if (media?.type != "application" || media.subtype != "json") return@use StockRead()
                    val body = boundedText(response, LiveStartupProfile.MAX_RESPONSE_BYTES, strictUtf8 = true)
                    if (checkScope && !StockLiveProfile.scopeShape(body)) return@use StockRead()
                    StockRead(StockLiveProfile.decode(body, name), 200)
                }
            }
        } catch (_: CharacterCodingException) { StockRead() }
        catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            StockRead(transportError = error.javaClass)
        }
        catch (_: JSONException) { StockRead() }
        catch (_: StoredFileTooLargeException) { StockRead() }
    }

    private suspend fun pluginProfile(requested: LiveProfileSelection, session: HermesBearerSession, loginCurrent: () -> Boolean,
                                      onUnauthorized: () -> Unit): LiveStartupProfile? {
        val url = endpoint.route(LiveStartupProfile.ROUTE)
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val request = request(url, "GET", null, session.accessToken).newBuilder()
            .header("Cache-Control", "no-store")
            .header(LiveStartupProfile.SELECTOR_HEADER, requested.mode)
            .header(LiveStartupProfile.NONCE_HEADER, nonce)
            .apply { if (requested.mode == "explicit") header(LiveStartupProfile.PROFILE_HEADER, requested.profile) }
            .build()
        return try {
            withPrivateCall(profileHttp, request) { call ->
                if (!loginCurrent()) return@withPrivateCall null
                call.await().use { response ->
                    if (!isDirectProfileResponse(response, url)) return@use null
                    if (response.code == 401) onUnauthorized()
                    if (!loginCurrent()) return@use null
                    val media = response.body?.contentType()
                    val cache = response.cacheControl
                    if (response.code != 200 || !cache.noStore || !cache.isPrivate ||
                        media?.type != "application" || media.subtype != "json") null
                    else LiveStartupProfile.parse(
                        boundedText(response, LiveStartupProfile.MAX_RESPONSE_BYTES, strictUtf8 = true),
                        requested, endpoint.toString(), nonce, session)?.takeIf { loginCurrent() }
                }
            }
        } catch (_: IOException) { currentCoroutineContext().ensureActive(); null }
        catch (_: JSONException) { null }
        catch (_: StoredFileTooLargeException) { null }
    }

    /** Existing host-owned credential boundary; no project key or model override is accepted by the app. */
    suspend fun createLiveSession(
        sdp: String, history: JSONArray = JSONArray(), startupProfile: LiveStartupProfile? = null,
        startupCurrent: (() -> Boolean)? = null,
    ): LiveSessionAnswer =
        createLiveSession(sdp, history, startupProfile, startupCurrent, phoneOrigin = false)

    suspend fun createLiveSession(
        sdp: String, history: JSONArray, startupProfile: LiveStartupProfile? = null,
        startupCurrent: (() -> Boolean)? = null, phoneOrigin: Boolean, startupContext: LiveStartupContext? = null,
    ): LiveSessionAnswer {
        com.rumi.hermesvoice.core.diag.diagMark(com.rumi.hermesvoice.core.diag.DiagStage.LIVE_SESSION)
        require(sdp.isNotBlank() && sdp.length <= 262144)
        val url = endpoint.route("api/audio/voice-live/session")
        val context = if (liveProfileEnabled) startupContext?.resolveProfile()
            ?: startupProfile?.let { LiveStartupContext(it, chatReason = StartupContextReason.EMPTY) }
        else startupContext?.let {
            val reason = it.profileReason.takeIf { reason -> reason == StartupContextReason.AUTOMATIC }
                ?: StartupContextReason.DISABLED
            LiveStartupContext(profileReason = reason, chatReason = reason,
                wake = it.wake, diagnostic = it.diagnostic, wireDiagnostic = it.wireDiagnostic)
        }
        var diagnosticFailed = false
        var lastDiagnostic: String? = null
        fun body(login: HermesBearerSession): JSONObject {
            if (context == null || diagnosticFailed) return JSONObject().put("sdp", sdp).put("history", history)
            val input = context.input(history) { it == login && currentProfileLogin(it) }
            val dispatched = context.diagnostic?.let { report ->
                input.report(history, phoneOrigin, context.wake, url.isHttps) { record ->
                    if (record != lastDiagnostic) {
                        report(record)
                        lastDiagnostic = record
                    }
                }
            } ?: input
            diagnosticFailed = dispatched !== input
            return JSONObject().put("sdp", sdp).put("history", dispatched.history)
        }
        val json = if (phoneOrigin) withContext(Dispatchers.IO) {
            // A Live creation POST cannot be replayed by the normal 401 refresh path.
            val login = synchronized(tokens) {
                if (startupCurrent?.invoke() == false) throw HermesAuthRequiredException("Live sign-in changed")
                tokens.load() ?: throw HermesAuthRequiredException("Hermes dashboard sign-in required")
            }
            val payload = body(login)
            val request = oneShotLiveRequest(scopedUrl(url, scoped = true), payload, login.accessToken)
            val observation = currentCoroutineContext()[com.rumi.hermesvoice.core.diag.DiagTrace]?.live
            val trace = if (context?.wireDiagnostic != null || observation != null) LiveSessionPostTrace(payload, request, observation) else null
            // The derived client shares the existing pool, dispatcher and one-shot policy.
            val client = trace?.let { privateHttp.newBuilder().eventListener(it).build() } ?: privateHttp
            try {
                withPrivateCall(client, request) { call ->
                    if (startupCurrent?.invoke() == false) throw HermesAuthRequiredException("Live sign-in changed")
                    call.await().use { response ->
                        trace?.status = response.code
                        if (response.code == 401) throw HermesAuthRequiredException("Live sign-in rejected")
                        if (response.code !in 200..299) throw failure(url, response, read = false, bounded = true)
                        parseObject(response, maxBytes = 1024 * 1024)
                    }
                }
            } finally {
                if (trace != null) runCatching { context?.wireDiagnostic?.invoke(trace.record()) }
            }
        } else authorized(url, "POST", null, maxBytes = 1024 * 1024, startupCurrent = startupCurrent, liveBody = ::body)
        val id = json.optJSONObject("session")?.optString("id").orEmpty()
        val transport = json.optJSONObject("transport")
        val answer = transport?.optString("sdp").orEmpty()
        if (!json.optBoolean("ok") || id.isBlank() || transport?.optString("type") != "webrtc" || answer.isBlank())
            throw HermesProtocolException("Live session response is incomplete; no automatic reconnect")
        // Preserve the SDP bytes, including the final CRLF.
        return LiveSessionAnswer(id, answer, LiveWire.dialect(json), LiveAuthFallback.parse(json.optJSONObject("auth_fallback")))
    }

    private fun oneShotLiveRequest(target: HttpUrl, body: JSONObject, token: String): Request {
        val original = request(target, "POST", body, token)
        val payload = checkNotNull(original.body)
        return original.newBuilder().post(object : RequestBody() {
            override fun contentType() = payload.contentType()
            override fun contentLength() = payload.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) = payload.writeTo(sink)
        }).header("Cache-Control", "no-store").build()
    }

    override suspend fun transcribe(audio: ByteArray, mimeType: String): String {
        require(audio.isNotEmpty()) { "audio is empty" }
        require(audio.size <= MAX_TRANSCRIBE_BYTES) { "audio exceeds the dashboard's 25 MiB transcription limit" }
        val mime = mimeType.substringBefore(';').trim().lowercase()
        require(mime.startsWith("audio/")) { "transcription payload must be audio/*" }
        val dataUrl = "data:$mime;base64," + Base64.getEncoder().encodeToString(audio)
        val json = authorized(endpoint.route("api/audio/transcribe"), "POST",
            JSONObject().put("data_url", dataUrl).put("mime_type", mime), sttBoundary = true)
        if (!json.optBoolean("ok", false)) throw HermesProtocolException("transcription response not ok")
        return json.optString("transcript").trim()
    }

    override suspend fun speak(text: String): SpokenAudio {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "speech text is empty" }
        val json = authorized(endpoint.route("api/audio/speak"), "POST", JSONObject().put("text", clean), synthesis = true)
        val dataUrl = json.optString("data_url")
        if (!json.optBoolean("ok", false) || !dataUrl.startsWith("data:") || !dataUrl.contains(";base64,")) {
            throw HermesProtocolException("speak response has no base64 data_url")
        }
        val header = dataUrl.substringBefore(";base64,")
        val mime = json.optString("mime_type").ifBlank { header.removePrefix("data:") }
        if (!mime.startsWith("audio/")) throw HermesProtocolException("speak response is not audio")
        val bytes = try {
            Base64.getDecoder().decode(dataUrl.substringAfter(";base64,"))
        } catch (error: IllegalArgumentException) {
            throw HermesProtocolException("speak response audio is not valid base64", error)
        }
        if (bytes.isEmpty()) throw HermesProtocolException("speak response audio is empty")
        return SpokenAudio(bytes, mime)
    }

    /** `GET /api/sessions`, optionally with the server's `source` / `exclude_sources` filters; `source` is a routing label, not access control. */
    override suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int, offset: Int, excludeSources: List<String>): StoredSessionPage =
        sessionsPage(source, archived, limit, offset, excludeSources, "recent")

    /** `GET /api/sessions` with `order=created` (hermes_cli/web_routers/sessions.py: same filters and rows, newest started first). */
    override suspend fun listSessionsByCreation(archived: ArchivedFilter, limit: Int, offset: Int): StoredSessionPage =
        sessionsPage(null, archived, limit, offset, emptyList(), "created")

    private suspend fun sessionsPage(source: String?, archived: ArchivedFilter, limit: Int, offset: Int, excludeSources: List<String>, order: String): StoredSessionPage {
        require(source == null || source.isNotBlank()) { "source filter must not be blank" }
        val url = endpoint.route("api/sessions").newBuilder()
            .apply {
                if (source != null) addQueryParameter("source", source)
                if (excludeSources.isNotEmpty()) addQueryParameter("exclude_sources", excludeSources.joinToString(","))
            }
            .addQueryParameter("archived", archived.wire)
            .addQueryParameter("order", order)
            .addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .build()
        val json = authorized(url, "GET", null, cancelBody = order == "created")
        val rows = json.optJSONArray("sessions") ?: JSONArray()
        val sessions = (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(StoredSession::fromJson) }
        return StoredSessionPage(sessions, json.optInt("total", sessions.size))
    }

    /** `GET /api/sessions/{id}`; null when the dashboard has no such row (404). */
    override suspend fun getSession(sessionId: String): StoredSession? = sessionDetail(sessionId, cancelBody = false)

    override suspend fun getSessionCancellable(sessionId: String): StoredSession? = sessionDetail(sessionId, cancelBody = true)

    private suspend fun sessionDetail(sessionId: String, cancelBody: Boolean): StoredSession? = try {
        StoredSession.fromJson(authorized(endpoint.route("api/sessions").newBuilder().addPathSegment(sessionId).build(), "GET", null, cancelBody = cancelBody))
    } catch (error: HermesHttpException) {
        if (error.status == 404) null else throw error
    }

    /** `GET /api/sessions/{id}/messages`, newest page first when [offset] is 0 (`order=latest`). */
    override suspend fun getMessages(sessionId: String, limit: Int, offset: Int): HistoryPage = historyPage(sessionId,limit,offset,false)
    override suspend fun getReconciliationMessages(sessionId:String,limit:Int,offset:Int):HistoryPage = historyPage(sessionId,limit,offset,true)
    override suspend fun getRoutingMessages(sessionId: String, limit: Int, offset: Int, beforeCursor: String?): HistoryPage =
        historyPage(sessionId, limit, offset, true, rawRouting = true, beforeCursor = beforeCursor)
    private suspend fun historyPage(sessionId:String,limit:Int,offset:Int,reconciliation:Boolean,rawRouting:Boolean=false,beforeCursor:String?=null):HistoryPage {
        val url = endpoint.route("api/sessions").newBuilder().addPathSegment(sessionId).addPathSegment("messages")
            .addQueryParameter("limit", limit.coerceIn(1, 500).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .addQueryParameter("order", "latest")
            .apply {
                if(reconciliation) addQueryParameter("hv_read","reconciliation")
                if(beforeCursor != null) addQueryParameter("before_cursor", beforeCursor)
            }
            .build()
        return HistoryPage.parse(authorized(url, "GET", null, cancelBody = rawRouting), rawRouting = rawRouting)
    }

    /**
     * A stored file named in a message, through the dashboard's existing authenticated routes (bearer header only; the path is
     * the sole query value): images from `GET /api/media?path=`, anything else (or an image that route refuses) from
     * `GET /api/files/read?path=`. Both answer JSON with a base64 `data_url`; the body and the decoded bytes are bounded by
     * [StoredFileSource.MAX_BYTES]. The dashboard decides what it will serve; a refusal is reported, never worked around.
     * A file above that bound is a [StoredFileTooLargeException] carrying the limit of the route that refused it, which
     * [downloadStoredFile] can then receive.
     */
    override suspend fun fetchStoredFile(ref: com.rumi.hermesvoice.core.attachments.AttachmentRef): StoredFile {
        val image = ref.kind == com.rumi.hermesvoice.core.attachments.RefKind.IMAGE ||
            ref.name.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp")
        val first = if (image) "api/media" else "api/files/read"
        return try {
            readStoredFile(first, ref)
        } catch (error: HermesHttpException) {
            if (!image || error.status !in setOf(400, 403, 404, 415)) throw error
            readStoredFile("api/files/read", ref)
        }
    }

    private suspend fun readStoredFile(route: String, ref: com.rumi.hermesvoice.core.attachments.AttachmentRef): StoredFile {
        val url = endpoint.route(route).newBuilder().addQueryParameter("path", ref.path).build()
        val json = try {
            authorized(url, "GET", null, scoped = false, maxBytes = StoredFileSource.MAX_BODY_BYTES)
        } catch (error: HermesHttpException) {
            if (error.status != 413) throw error
            throw if (route == "api/media") previewTooLarge() else downloadTooLarge()
        }
        val dataUrl = json.optString("data_url")
        if (!dataUrl.startsWith("data:") || !dataUrl.contains(";base64,")) throw HermesProtocolException("the file response has no base64 data")
        val encoded = dataUrl.substringAfter(";base64,")
        if (encoded.length > (StoredFileSource.MAX_BYTES.toLong() * 4 / 3 + 8)) throw previewTooLarge()
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (error: IllegalArgumentException) {
            throw HermesProtocolException("the file response is not valid base64", error)
        }
        if (bytes.isEmpty()) throw HermesProtocolException("the file is empty")
        val mime = json.optString("mime_type").ifBlank { dataUrl.substringBefore(";base64,").removePrefix("data:") }
        return StoredFile(ref.name, mime.substringBefore(';').trim().lowercase().ifEmpty { "application/octet-stream" }, bytes)
    }

    /** Prepare the revision-fenced sidebar mutation through the authenticated Dashboard API. */
    override suspend fun setArchived(sessionId: String, archived: Boolean) {
        val url = endpoint.route("api/sessions").newBuilder().addPathSegment(sessionId).build()
        val snapshot = authorized(url.newBuilder().addPathSegment("mutation-snapshot").build(), "GET", null)
        fun counter(json: JSONObject, key: String): Long? {
            val value = json.opt(key) as? Number ?: return null
            val integer = value.toLong()
            return integer.takeIf { it in 0L..9_007_199_254_740_991L && value.toDouble() == it.toDouble() }
        }
        val revision = counter(snapshot, "runtime_revision")
        val generation = counter(snapshot, "runtime_generation")
        if (snapshot.opt("exists") != true || snapshot.opt("session_id") != sessionId ||
            revision == null || generation == null) {
            throw HermesProtocolException("archive mutation snapshot unavailable")
        }
        val body = JSONObject().put("archived", archived)
            .put("request_id", UUID.randomUUID().toString())
            .put("expected_revision", revision)
            .put("expected_generation", generation)
        wireProfile?.let { body.put("profile", it) }
        val receipt = authorized(url, "PATCH", body, scoped = false)
        if (receipt.opt("ok") != true || receipt.opt("session_id") != sessionId ||
            receipt.opt("operation") != "sidebar" || receipt.opt("archived") != archived ||
            counter(receipt, "revision") != revision + 1 ||
            counter(receipt, "execution_generation") != generation) {
            throw HermesProtocolException("archive update was not acknowledged")
        }
    }

    /**
     * [Call.await] resumes on the caller's dispatcher, and reading the response body touches the
     * socket, so every request + parse runs on [Dispatchers.IO]: Android forbids network I/O on the
     * main thread (NetworkOnMainThreadException), which is where ViewModel coroutines run.
     */
    private suspend fun authorized(url: HttpUrl, method: String, body: JSONObject?, scoped: Boolean = true, synthesis: Boolean = false,
                                   maxBytes: Long = Long.MAX_VALUE, sttBoundary: Boolean = false, cancelBody: Boolean = false,
                                   startupCurrent: (() -> Boolean)? = null,
                                   liveBody: ((HermesBearerSession) -> JSONObject)? = null): JSONObject =
        withContext(Dispatchers.IO) {
            if (!synthesis && !sttBoundary && !cancelBody && maxBytes == Long.MAX_VALUE && startupCurrent == null && liveBody == null) return@withContext authorizedOnIo(url, method, body, scoped, http, null, maxBytes, false)
            // The synthesis request has no elapsed limit, a transcription is bounded by its caller's remaining budget or a
            // Stop, and a stored-file read (the only caller of [maxBytes]) can be stopped while its body is still
            // arriving, so their live call (a refresh round trip included) is cancelled with the coroutine: this also ends a
            // blocking body read, which coroutine cancellation alone would not.
            val current = java.util.concurrent.atomic.AtomicReference<Call?>()
            coroutineScope {
                // Install the catalogue guard before body I/O can block this worker. The Call
                // remains owned through the complete success, refusal or refresh body.
                val watcher = launch(start = if (cancelBody) kotlinx.coroutines.CoroutineStart.UNDISPATCHED else kotlinx.coroutines.CoroutineStart.DEFAULT) {
                    try { awaitCancellation() } finally { current.get()?.cancel() }
                }
                try {
                    if (synthesis) authorizedOnIo(url, method, body, scoped, synthesisHttp, current)
                    else authorizedOnIo(url, method, body, scoped, http,
                        current, maxBytes, sttBoundary, cancelBody, startupCurrent, liveBody)
                } finally {
                    watcher.cancel()
                }
            }
        }

    /**
     * `/api/audio/speak` answers one atomic JSON document only after the whole text is synthesized, so no fixed read or
     * call time can tell a healthy long synthesis from a dead one: this client has none (the bounded connect and write
     * timeouts stay). Nothing bounds a request that never answers by time: it ends with the audio, an error or a
     * disconnect, or when its caller's coroutine is cancelled (a Stop), which cancels the live call (an accepted limit:
     * a half-open connection holds its reply's place until then). Every other request (auth, refresh, sessions,
     * transcription) keeps the bounded client.
     */
    private val synthesisHttp: OkHttpClient by lazy {
        http.newBuilder().readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()
    }

    private fun scopedUrl(url: HttpUrl, scoped: Boolean): HttpUrl =
        if (scoped && wireProfile != null) url.newBuilder().addQueryParameter("profile", wireProfile).build() else url

    private suspend fun authorizedOnIo(url: HttpUrl, method: String, body: JSONObject?, scoped: Boolean,
                                       client: OkHttpClient, current: java.util.concurrent.atomic.AtomicReference<Call?>?,
                                       maxBytes: Long = Long.MAX_VALUE, sttBoundary: Boolean = false, cancelBody: Boolean = false,
                                       startupCurrent: (() -> Boolean)? = null,
                                       liveBody: ((HermesBearerSession) -> JSONObject)? = null): JSONObject {
        val target = scopedUrl(url, scoped)
        fun requireCurrentStartup() {
            if (startupCurrent?.invoke() == false) throw HermesAuthRequiredException("Live sign-in changed")
        }
        // Bind the credential read to the Phone's captured login before attaching startup history.
        val initial = if (startupCurrent == null) tokens.load() else synchronized(tokens) {
            requireCurrentStartup()
            tokens.load()
        }
        var session = initial ?: throw HermesAuthRequiredException("Hermes dashboard sign-in required")
        // At the speech boundary only, the request's own I/O failure (and a body cut short) is classified by type; see
        // [SttTransportClassifier]. Everything else, and every other route, keeps the plain IOException.
        val callRef = current ?: if (sttBoundary) java.util.concurrent.atomic.AtomicReference<Call?>() else null
        // A stored-file read ([maxBytes]) also answers to its caller's Stop, and its refusal is read through a small peek.
        val storedRead = maxBytes != Long.MAX_VALUE
        val ownsCancel = sttBoundary || storedRead || cancelBody
        repeat(2) { attempt ->
            requireCurrentStartup()
            val response = try {
                val payload = liveBody?.invoke(session) ?: body
                val outgoing = request(target, method, payload, session.accessToken)
                val observation = if (liveBody != null) currentCoroutineContext()[com.rumi.hermesvoice.core.diag.DiagTrace]?.live else null
                val observed = if (observation != null && payload != null)
                    client.newBuilder().eventListener(LiveSessionPostTrace(payload, outgoing, observation)).build() else client
                execute(outgoing, observed, callRef)
            } catch (error: IOException) {
                // An exceptionally resumed await can win dispatch over Stop. At the STT boundary and for a stored file,
                // an inactive caller still owns cancellation, not a failed attempt.
                if (ownsCancel) currentCoroutineContext().ensureActive()
                throw sttTransportOr(error, callRef, sttBoundary)
            }
            response.use {
                when {
                    response.code == 401 && attempt == 0 -> session = refreshAfterRejection(session, callRef)
                    response.code == 401 -> throw HermesAuthRequiredException("Hermes dashboard rejected the refreshed session")
                    response.code !in 200..299 -> throw failure(url, response, read = method == "GET", bounded = storedRead || cancelBody).also { if (ownsCancel) currentCoroutineContext().ensureActive() }
                    else -> return try {
                        parseObject(response, maxBytes).also { if (ownsCancel) currentCoroutineContext().ensureActive() }
                    } catch (error: IOException) {
                        if (ownsCancel) currentCoroutineContext().ensureActive()
                        throw sttTransportOr(error, callRef, sttBoundary)
                    }
                }
            }
        }
        throw HermesAuthRequiredException("Hermes dashboard sign-in required")
    }

    private fun sttTransportOr(error: IOException, call: java.util.concurrent.atomic.AtomicReference<Call?>?, sttBoundary: Boolean): Exception {
        if (!sttBoundary) return error
        val transport = SttTransportClassifier.classify(error, call?.get()?.isCanceled() == true) ?: return error
        return HermesSttTransportException(transport, error)
    }

    /** Coalesced: callers that saw the same rejected access token share one refresh round trip. */
    private suspend fun refreshAfterRejection(rejected: HermesBearerSession,
                                              call: java.util.concurrent.atomic.AtomicReference<Call?>? = null,
                                              profileOwner: ProfileMemory? = null): HermesBearerSession = refreshLock.withLock {
        val profileRead = profileOwner != null
        val cancellation = if (call != null) currentCoroutineContext() else null
        val current = tokens.load() ?: throw HermesAuthRequiredException("Hermes dashboard sign-in required")
        if (current.provider != rejected.provider || current.userId != rejected.userId) {
            throw HermesAuthRequiredException("Hermes dashboard sign-in changed")
        }
        if (profileOwner != null && (profileMemory.get() !== profileOwner || ProfileLogin(current) != profileOwner.login ||
                !currentProfileLogin(current))) throw HermesAuthRequiredException("Live profile login changed")
        if (current.accessToken != rejected.accessToken) return current
        // The refresh mutex coalesces this client, not a browser sign-in/sign-out. Compare and
        // commit under the token store's own monitor; never retain it over network/body reads.
        fun commitIfCurrent(refreshed: HermesBearerSession?) = synchronized(tokens) {
            cancellation?.ensureActive()
            if (tokens.load() != current) throw HermesAuthRequiredException("Hermes dashboard sign-in changed during refresh")
            // Optional profile acquisition must leave a failed refresh for the normal request path to handle.
            if (refreshed != null) tokens.save(refreshed)
            else if (!profileRead) tokens.clear()
        }
        if (current.refreshToken.isBlank()) {
            commitIfCurrent(null)
            throw HermesAuthRequiredException("Hermes dashboard session expired")
        }
        val body = JSONObject().put("refresh_token", current.refreshToken).put("provider", current.provider)
        val url = endpoint.route("auth/native/refresh")
        val verifyTls = url.isHttps && current.liveProfileLogin != null && current.liveProfileLogin == liveProfileLoginBinding()
        suspend fun refresh(): HermesBearerSession = execute(
            request(url, "POST", body, bearer = null), if (verifyTls) privateHttp else http, call,
        ).use { response ->
            when (response.code) {
                200 -> {
                    if (verifyTls && !isDirectTlsResponse(response, url))
                        throw HermesProtocolException("native refresh did not use the configured HTTPS endpoint")
                    val raw = refreshBody(response, call)
                    val refreshed = HermesBearerSession.fromJson(raw)
                    val sameIdentity = current.provider == refreshed.provider && current.userId == refreshed.userId
                    // The server has rotated the refresh token. Save it before checking profile eligibility.
                    val committed = refreshed.copy(liveProfileLogin = current.liveProfileLogin.takeIf { sameIdentity })
                    commitIfCurrent(committed)
                    if (profileRead) {
                        if (!sameIdentity)
                            throw HermesAuthRequiredException("Live profile refresh returned an unusable login")
                        val json = uniqueJsonObject(raw)
                        // optString can convert JSON null and non-strings into text.
                        if (json == null || (json.opt("access_token") as? String).isNullOrBlank() ||
                            (json.opt("refresh_token") as? String).isNullOrBlank())
                            throw HermesProtocolException("Live profile refresh returned an unusable token pair")
                    }
                    committed
                }
                400, 401 -> {
                    commitIfCurrent(null)
                    throw HermesAuthRequiredException("Hermes dashboard session expired; sign in again")
                }
                else -> throw HermesHttpException(response.code, "session refresh failed (${response.code})")
            }
        }
        if (!profileRead) return refresh()
        // Once sent, a refresh can rotate the token even if startup no longer needs the documents.
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) { refresh() }
    }

    /** A cut-off refresh body (its call cancelled with the caller) is a cancellation, never a half-read session. */
    private suspend fun refreshBody(response: Response, call: java.util.concurrent.atomic.AtomicReference<Call?>?): String = try {
        response.body?.string().orEmpty()
    } catch (error: IOException) {
        if (call != null) currentCoroutineContext().ensureActive()
        throw error
    }

    private fun request(url: HttpUrl, method: String, body: JSONObject?, bearer: String?): Request = Request.Builder()
        .url(url)
        .method(method, serializeRequestBody(url, method, body)?.toRequestBody(JSON))
        .header("Accept", "application/json")
        .apply {
            if (bearer != null) header("Authorization", "Bearer $bearer")
        }
        .build()

    private fun serializeRequestBody(url: HttpUrl, method: String, body: JSONObject?): String? {
        val serialized = body?.toString() ?: return null
        val report = livePostHistoryCounts ?: return serialized
        if (method == "POST" && url.encodedPath == endpoint.route("api/audio/voice-live/session").encodedPath) {
            runCatching {
                val history = JSONObject(serialized).getJSONArray("history")
                var developer = 0
                var user = 0
                var assistant = 0
                var duplicates = 0
                var previous: LiveTextMessage? = null
                for (index in 0 until history.length()) {
                    val row = history.getJSONObject(index)
                    val role = row.getString("role")
                    when (role) {
                        "developer" -> developer++
                        "user" -> user++
                        "assistant" -> assistant++
                    }
                    val current = LiveTextMessage(role, LiveStartupBudget.text(row))
                    if (previous?.let { LiveReplayOverlap.same(it, current) } == true) duplicates++
                    previous = current
                }
                val priorVoice = history.optJSONObject(0)?.takeIf { it.optString("role") == "developer" }
                    ?.let { LivePriorVoice.entries(LiveStartupBudget.text(it)) }.orEmpty()
                report(LivePostHistoryCounts(developer, user, assistant, duplicates,
                    priorVoice.count { it.role == "user" }, priorVoice.count { it.role == "assistant" }))
            }
        }
        return serialized
    }

    private fun parseObject(response: Response, maxBytes: Long = Long.MAX_VALUE): JSONObject = try {
        JSONObject(if (maxBytes == Long.MAX_VALUE) response.body?.string().orEmpty() else boundedText(response, maxBytes))
    } catch (error: JSONException) {
        throw HermesProtocolException("dashboard returned non-JSON for ${response.request.url.encodedPath}", error)
    }

    /**
     * Refuse a bounded JSON reply once its byte limit is exceeded.
     */
    private fun boundedText(response: Response, maxBytes: Long,
                            strictUtf8: Boolean = false): String {
        val body = response.body ?: return ""
        if (body.contentLength() > maxBytes) throw previewTooLarge()
        val source = body.source()
        val buffer = okio.Buffer()
        while (buffer.size <= maxBytes) {
            if (source.read(buffer, 8192) == -1L) break
        }
        if (buffer.size > maxBytes) throw previewTooLarge()
        return if (strictUtf8)
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(buffer.readByteArray())).toString()
        else buffer.readUtf8()
    }

    private fun previewTooLarge() = StoredFileTooLargeException(
        "the file is larger than the ${StoredFileSource.MAX_BYTES / MIB} MiB preview limit", StoredFileSource.MAX_BYTES.toLong())

    private fun downloadTooLarge() = StoredFileTooLargeException(
        "the file is larger than the ${StoredFileSource.MAX_DOWNLOAD_BYTES / MIB} MiB limit", StoredFileSource.MAX_DOWNLOAD_BYTES)

    /**
     * A stored file of up to [StoredFileSource.MAX_DOWNLOAD_BYTES] streamed from the dashboard's authenticated
     * `GET /api/files/download?path=` to [target]: bearer header only, the path the sole query value, at most one coalesced
     * refresh, and never more than a small buffer in memory whatever the size. The file's name is the reference's own and
     * its type the server's claim (parameters stripped); both are checked later by the previewer, not trusted here. A body
     * that is empty, cut short of its declared length, malformed or above the limit is a failure. Whatever happens
     * (cancellation included), nothing is left at [target].
     */
    override suspend fun downloadStoredFile(ref: com.rumi.hermesvoice.core.attachments.AttachmentRef, target: File): StoredDownload =
        withContext(Dispatchers.IO) {
            val current = java.util.concurrent.atomic.AtomicReference<Call?>()
            try {
                coroutineScope {
                    val watcher = launch { try { awaitCancellation() } finally { current.get()?.cancel() } }
                    try {
                        downloadOnIo(ref, target, current)
                    } finally {
                        watcher.cancel()
                    }
                }
            } catch (error: Throwable) {
                target.delete()
                throw error
            }
        }

    private suspend fun downloadOnIo(ref: com.rumi.hermesvoice.core.attachments.AttachmentRef, target: File,
                                     current: java.util.concurrent.atomic.AtomicReference<Call?>): StoredDownload {
        val url = endpoint.route("api/files/download").newBuilder().addQueryParameter("path", ref.path).build()
        var session = tokens.load() ?: throw HermesAuthRequiredException("Hermes dashboard sign-in required")
        repeat(2) { attempt ->
            val request = Request.Builder().url(url).get()
                .header("Accept", "*/*").header("Accept-Encoding", "identity")
                .header("Authorization", "Bearer ${session.accessToken}").build()
            val response = try {
                execute(request, http, current)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                throw error
            }
            response.use {
                when {
                    response.code == 401 && attempt == 0 -> session = refreshAfterRejection(session, current)
                    response.code == 401 -> throw HermesAuthRequiredException("Hermes dashboard rejected the refreshed session")
                    response.code == 413 -> throw downloadTooLarge()
                    response.code != 200 -> throw downloadRefusal(url, response)
                    else -> return receiveDownload(response, ref, target, current)
                }
            }
        }
        throw HermesAuthRequiredException("Hermes dashboard sign-in required")
    }

    /** A refusal is read through a small peek, never whole; only the server's missing route (not its "File not found") is told apart. */
    private suspend fun downloadRefusal(url: HttpUrl, response: Response): Exception {
        val text = try { response.peekBody(ERROR_BODY_BYTES).string() } catch (_: IOException) { "" }
        currentCoroutineContext().ensureActive()
        val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull()
        if (response.code == 404 && detail == "Not Found") {
            return StoredDownloadUnavailableException(
                "this Hermes server cannot send a file larger than ${StoredFileSource.MAX_BYTES / MIB} MiB to the app")
        }
        return failure(url, response.newBuilder().body(text.toResponseBody(response.body?.contentType())).build(), read = true)
    }

    /** Cancels the call first: closing an unread body would otherwise keep draining the sender for a moment. */
    private fun abandoned(current: java.util.concurrent.atomic.AtomicReference<Call?>): StoredFileTooLargeException {
        current.get()?.cancel()
        return downloadTooLarge()
    }

    private suspend fun receiveDownload(response: Response, ref: com.rumi.hermesvoice.core.attachments.AttachmentRef, target: File,
                                        current: java.util.concurrent.atomic.AtomicReference<Call?>): StoredDownload {
        val body = response.body ?: throw HermesProtocolException("the file response has no body")
        val declared = body.contentLength()
        if (declared > StoredFileSource.MAX_DOWNLOAD_BYTES) throw abandoned(current)
        var written = 0L
        try {
            FileOutputStream(target).use { out ->
                val source = body.source()
                val buffer = ByteArray(DOWNLOAD_BUFFER)
                while (true) {
                    val n = source.read(buffer)
                    if (n < 0) break
                    currentCoroutineContext().ensureActive()
                    written += n
                    if (written > StoredFileSource.MAX_DOWNLOAD_BYTES) throw abandoned(current)
                    out.write(buffer, 0, n)
                }
            }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw error
        }
        if (declared >= 0 && written != declared) throw IOException("the file ended after $written of $declared bytes")
        if (written == 0L) throw HermesProtocolException("the file is empty")
        val mime = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase().ifEmpty { "application/octet-stream" }
        return StoredDownload(ref.name, mime, written)
    }

    private fun retryAfterMillis(response: Response): Long? {
        val raw = response.header("Retry-After")?.trim().orEmpty()
        if (raw.isEmpty()) return null
        raw.toLongOrNull()?.let { return if (it < 0 || it > Long.MAX_VALUE / 1000) null else it * 1000 }
        val date = response.headers.getDate("Retry-After") ?: return null
        return (date.time - System.currentTimeMillis()).coerceAtLeast(0)
    }

    private fun failure(url: HttpUrl, response: Response, read: Boolean = false, bounded: Boolean = false): HermesHttpException {
        val path = url.encodedPath
        val retryAfter = retryAfterMillis(response)
        // A refused Live session can include the vendor's raw explanation.
        if (path.endsWith("/api/audio/voice-live/session"))
            return HermesHttpException(response.code, "$path failed (${response.code})", retryAfterMs = retryAfter)
        val detail = runCatching {
            JSONObject(if (bounded) response.peekBody(ERROR_BODY_BYTES).string() else response.body?.string().orEmpty()).optString("detail")
        }.getOrNull()
        // Only the transcription route carries the speech envelope, and only an allowlisted code is taken from it: the
        // server's wording is replaced by the fixed text of that code, never shown. Any other detail on that route (a
        // legacy or proxy answer) is dropped too: it may carry a URL, token or path and must not reach a message or UI.
        if (path.endsWith("/api/audio/transcribe")) {
            val code = SttSafeCode.parse(detail)
            return if (code != null) HermesHttpException(response.code, "$path failed (${response.code}): ${SttSafeCode.message(code)}", code)
            else HermesHttpException(response.code, "$path failed (${response.code})")
        }
        // The speech-synthesis failure text reaches the later-reply status line and the diagnostic log: the server's wording (it may
        // carry a URL, token or path) is not taken there either.
        if (path.endsWith("/api/audio/speak")) return HermesHttpException(response.code, "$path failed (${response.code})")
        return HermesHttpException(response.code, "$path failed (${response.code})" + if (detail.isNullOrBlank()) "" else ": ${detail.take(200)}",
            retryAfterMs = retryAfter, readResponse = read)
    }

    private suspend fun execute(request: Request, client: OkHttpClient = http,
                                current: java.util.concurrent.atomic.AtomicReference<Call?>? = null): Response {
        val call = client.newCall(request)
        current?.set(call)
        return call.await()
    }

    companion object {
        internal const val PROFILE_READ_MS = 15_000L
        private const val PROFILE_CACHE_MS = 24 * 60 * 60 * 1_000L
        const val MAX_TRANSCRIBE_BYTES = 25 * 1024 * 1024
        private const val MIB = 1024 * 1024
        private const val DOWNLOAD_BUFFER = 64 * 1024
        private const val ERROR_BODY_BYTES = 16L * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

internal suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) continuation.resume(response) else response.close()
        }
        override fun onFailure(call: Call, e: IOException) {
            if (!continuation.isCancelled) continuation.resumeWithException(e)
        }
    })
}
