package com.rumi.hermesvoice.core.sessions

import com.rumi.hermesvoice.core.HermesAuthRequiredException
import com.rumi.hermesvoice.core.HermesException
import com.rumi.hermesvoice.core.HermesRpcException
import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.SessionNotOwnedException
import com.rumi.hermesvoice.core.net.ArchivedFilter
import com.rumi.hermesvoice.core.net.CreatedSession
import com.rumi.hermesvoice.core.net.LEGACY_ROUTER_TITLE
import com.rumi.hermesvoice.core.net.RouterTitleRepair
import com.rumi.hermesvoice.core.net.routerTitleNumber
import com.rumi.hermesvoice.core.net.HermesConversationPort
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.net.LiveSubmitAuthority
import com.rumi.hermesvoice.core.net.OutgoingAttachment
import com.rumi.hermesvoice.core.net.SessionRuntimeException
import com.rumi.hermesvoice.core.net.SessionRuntimeSpec
import com.rumi.hermesvoice.core.net.StoredSession
import com.rumi.hermesvoice.core.net.StoredSessionPage
import com.rumi.hermesvoice.core.net.SubmittedTurn
import com.rumi.hermesvoice.core.voice.CreateIntent
import com.rumi.hermesvoice.core.voice.CreatedRecipient
import com.rumi.hermesvoice.core.voice.DestinationAllowlist
import com.rumi.hermesvoice.core.voice.DestinationEntry
import com.rumi.hermesvoice.core.voice.PriorCreate
import com.rumi.hermesvoice.core.voice.RecipientCreator
import com.rumi.hermesvoice.core.voice.RoutingContract
import com.rumi.hermesvoice.core.voice.TextSanitizer
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The dashboard session routes the repository needs; [com.rumi.hermesvoice.core.net.HermesDashboardClient] implements them. */
interface HermesSessionsApi {
    suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int = 100, offset: Int = 0, excludeSources: List<String> = emptyList()): StoredSessionPage
    /** The same rows as [listSessions] without a source filter, newest started first (`order=created`), which the dashboard reads
     * more cheaply. Only for a complete scan whose outcome does not depend on the order; the default order serves without it. */
    suspend fun listSessionsByCreation(archived: ArchivedFilter, limit: Int = 100, offset: Int = 0): StoredSessionPage =
        listSessions(null, archived, limit, offset)
    suspend fun getSession(sessionId: String): StoredSession?
    /** Detail read whose response body is also interrupted by caller cancellation. */
    suspend fun getSessionCancellable(sessionId: String): StoredSession? = getSession(sessionId)
    suspend fun getMessages(sessionId: String, limit: Int = 50, offset: Int = 0): HistoryPage
    /** Same authorized read, distinct caller intent for diagnostics; never changes eligibility or pagination. */
    suspend fun getReconciliationMessages(sessionId:String,limit:Int=50,offset:Int=0):HistoryPage = getMessages(sessionId,limit,offset)
    suspend fun getRoutingMessages(sessionId: String, limit: Int, offset: Int, beforeCursor: String? = null): HistoryPage = getMessages(sessionId, limit, offset)
    suspend fun setArchived(sessionId: String, archived: Boolean)
}

object AppSources {
    /** Immutable markers of sessions created by older app builds. */
    const val CONVERSATION = "recorder-phone"

    const val ROUTER = "recorder-phone-router"
    const val CANONICAL_CONVERSATION = "desktop"
    const val CANONICAL_ROUTER = "desktop"

    internal fun accepts(createdSource: String?, role: OwnedRole, locallyCreated: Boolean, kind: RouterKind = RouterKind.TOOL): Boolean = when (role) {
        OwnedRole.CONVERSATION -> createdSource == CONVERSATION || (locallyCreated && createdSource == CANONICAL_CONVERSATION)
        OwnedRole.ROUTER -> when (kind) {
            RouterKind.GUI -> locallyCreated && createdSource == CANONICAL_ROUTER
            RouterKind.TOOL -> createdSource == ROUTER || (locallyCreated && createdSource == "tool")
        }
    }
}

enum class RouterKind { TOOL, GUI }

enum class OwnedRole { CONVERSATION, ROUTER }

/**
 * The model the hidden routing session runs on: a fast, inexpensive one at low reasoning, for that
 * session ONLY (never a recipient conversation, a conversation made by hand, or the profile's
 * default). `gpt-5.6-luna` on `openai-codex` is the Luna slug the installed Hermes catalog lists
 * (hermes_cli/codex_models.py, models_catalog_static.py); it is applied through tui_gateway's own
 * per-session mechanisms ([SessionRuntimeSpec]) and checked by reading the session back.
 */
object RouterRuntime {
    val LUNA_LOW = SessionRuntimeSpec(model = "gpt-5.6-luna", provider = "openai-codex", reasoningEffort = "low")
}

/** The routing session's model could not be set or proven: nothing was routed or sent (no fallback to another model). */
class RouterModelException(val reason: String, message: String) : HermesException(message)

/**
 * The FIRST routing session could not be created (no earlier one to keep): nothing was registered, routed or sent.
 * [reason] is router_create_refused (the gateway answered with an error code), router_create_unknown (no answer: it may
 * still have been created) or router_create_failed; the message is written by the app, never the gateway's own text.
 */
class RouterCreateException(val reason: String, message: String) : HermesException(message)

/**
 * One session this app created, by its exact stored id. [alias] is how the voice router may name
 * it. For the routing session, [contract] is the routing contract version at creation,
 * and [retired] marks one that was replaced by a newer one (kept: its history stays
 * on the dashboard and it is still this app's, but it is never used again).
 */
data class OwnedSession(
    val storedSessionId: String,
    val role: OwnedRole,
    val title: String,
    val alias: String,
    val description: String,
    val archived: Boolean,
    val createdAtMs: Long,
    val contract: Int = 1,
    val retired: Boolean = false,
    /** For the routing session: the [SessionRuntimeSpec.key] verified on it, "" before that. */
    val modelSpec: String = "",
    /** The ids this conversation had before the server's own compression edges moved it, newest last. */
    val formerIds: List<String> = emptyList(),
    /** Durable provenance for canonical source labels shared with other clients. */
    val locallyCreated: Boolean = false,
    val routerKind: RouterKind = RouterKind.TOOL,
) {
    fun toJson(): JSONObject = JSONObject().put("id", storedSessionId).put("role", role.name).put("title", title)
        .put("alias", alias).put("description", description).put("archived", archived).put("created_at_ms", createdAtMs)
        .put("contract", contract).put("retired", retired).put("model_spec", modelSpec)
        .put("locally_created", locallyCreated)
        .also { json ->
            if (role == OwnedRole.ROUTER) json.put("router_kind", routerKind.name)
            if (formerIds.isNotEmpty()) {
                json.put("former_ids", JSONArray().apply { formerIds.forEach { put(it) } })
            }
        }

    /** This conversation under its compression continuation's id, remembering the one it leaves. */
    fun continuedAs(id: String): OwnedSession = copy(storedSessionId = id, formerIds = (formerIds + storedSessionId).takeLast(MAX_FORMER_IDS))

    companion object {
        /** Strict on what identifies a session: a missing or blank id, or an unknown role, is a corrupt entry. */
        fun fromJson(json: JSONObject): OwnedSession = OwnedSession(
            storedSessionId = json.getString("id").also { require(it.isNotBlank()) { "blank id" } },
            role = OwnedRole.valueOf(json.getString("role")),
            title = json.optString("title"),
            alias = json.optString("alias"),
            description = json.optString("description"),
            archived = json.optBoolean("archived"),
            createdAtMs = json.optLong("created_at_ms"),
            contract = json.optInt("contract", 1),
            retired = json.optBoolean("retired"),
            modelSpec = json.optString("model_spec"),
            locallyCreated = json.optBoolean("locally_created"),
            routerKind = if (json.has("router_kind")) RouterKind.valueOf(json.getString("router_kind")) else RouterKind.TOOL,
            formerIds = json.optJSONArray("former_ids")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
        )
        private const val MAX_FORMER_IDS = 16
    }
}

/**
 * The Phone's saved session data could not be read or written safely. Everything that depends on
 * it fails closed: nothing is created, acknowledged or sent, and the saved bytes are left as
 * they are. [reason] is `store_corrupt` or `store_write_failed`.
 */
class LocalStoreException(val reason: String, message: String) : HermesException(message)

/**
 * A JSON list under one key with an explicit durability boundary:
 * - no value at all is an empty list; a value that is not a JSON array of objects is CORRUPT:
 *   [read] throws and nothing is ever written over it;
 * - [write] uses [KeyValueStore.commitString] and succeeds only when that reports the data is on
 *   storage. After a failed write the in-memory copy may already show the new value, so the list
 *   is poisoned for the rest of the process: every later read and write throws, and only a fresh
 *   process, which reads what really reached storage, uses it again.
 * Writes block; callers run them off the main thread.
 */
internal class DurableList(private val store: KeyValueStore, private val key: String, private val what: String) {
    @Volatile private var writeFailed = false

    @Synchronized
    fun read(): List<JSONObject> {
        if (writeFailed) throw failed()
        val raw = store.getString(key) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { array.get(it) as? JSONObject ?: throw JSONException("not an object") }
        } catch (_: JSONException) {
            throw corrupt()
        }
    }

    @Synchronized
    fun write(items: List<JSONObject>) {
        if (writeFailed) throw failed()
        if (!store.commitString(key, JSONArray().apply { items.forEach { put(it) } }.toString())) {
            writeFailed = true
            throw failed()
        }
    }

    fun corrupt() = LocalStoreException("store_corrupt",
        "store_corrupt: the saved $what on this phone can't be read; it was left untouched and nothing was sent")

    private fun failed() = LocalStoreException("store_write_failed",
        "store_write_failed: the $what couldn't be saved on this phone; nothing was sent. Restart the app and try again")
}

/**
 * The exact stored session ids created by this install, persisted locally. `source` on the server
 * is only a categorization filter; this registry is what makes a session "ours". A session id
 * that is not in here is never listed, read, archived or submitted to. An unreadable registry
 * throws [LocalStoreException] and is never replaced; writes are durable or throw.
 */
class OwnedSessionRegistry(internal val store: KeyValueStore) {
    private val list = DurableList(store, KEY, "conversation list")

    // A failed optional migration commit can still change the preference cache. Keep the
    // last confirmed list until a successful write or a fresh process reads durable state.
    private var beforeMigration: List<OwnedSession>? = null

    @Synchronized
    fun all(): List<OwnedSession> = beforeMigration ?: list.read().map {
        try {
            OwnedSession.fromJson(it)
        } catch (_: JSONException) {
            throw list.corrupt()
        } catch (_: IllegalArgumentException) {
            throw list.corrupt()
        }
    }

    fun find(storedSessionId: String): OwnedSession? = all().firstOrNull { it.storedSessionId == storedSessionId }

    /** The routing session in use (never a retired one). */
    fun router(): OwnedSession? = all().firstOrNull { it.role == OwnedRole.ROUTER && !it.retired }

    @Synchronized
    fun put(session: OwnedSession) = replaceAll { all -> all.filterNot { it.storedSessionId == session.storedSessionId } + session }

    @Synchronized
    fun update(storedSessionId: String, transform: (OwnedSession) -> OwnedSession): OwnedSession {
        val current = find(storedSessionId) ?: throw SessionNotOwnedException("session was not created by this app")
        return transform(current).also { require(it.storedSessionId == storedSessionId); put(it) }
    }

    /** How many writes of the list were attempted in this process, saved or not: a reader can tell that the list changed. */
    @Volatile var writes = 0L
        private set

    /** One durable write of the whole list: either all of [transform]'s changes are saved or none. */
    @Synchronized
    fun replaceAll(transform: (List<OwnedSession>) -> List<OwnedSession>) {
        writes++
        val next = transform(all())
        beforeMigration = null
        list.write(next.map { it.toJson() })
    }

    @Synchronized
    internal fun replaceLegacyRouter(old: OwnedSession, replacement: OwnedSession): Boolean {
        val previous = all()
        if (old !in previous || previous.any { it.storedSessionId == replacement.storedSessionId }) return false
        val next = previous.map { if (it == old) it.copy(retired = true) else it } + replacement
        writes++
        val saved = store.commitString(KEY, JSONArray(next.map { it.toJson() }).toString())
        beforeMigration = if (saved) null else previous
        return saved
    }

    companion object {
        const val KEY = "owned_sessions_v1"
    }
}

/** How far a voice turn that asked for a new conversation got. Persisted, so it survives a restart. */
enum class TurnCreateState {
    /** `session.create` was about to be sent; whether the server created a session is unknown. */
    PENDING,

    /** The server session exists, its id is recorded here; the transcript has not been submitted. */
    CREATED,

    /** The transcript was handed to `prompt.submit` (or that was about to happen): never submit again. */
    SUBMITTED,
}

data class TurnCreateRecord(
    val turnId: String,
    val state: TurnCreateState,
    val title: String,
    val alias: String,
    val description: String,
    val storedSessionId: String = "",
    val createdAtMs: Long = 0L,
    /** What the router wrote for this conversation, so a replayed turn delivers the same words. */
    val request: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("turn_id", turnId).put("state", state.name).put("title", title)
        .put("alias", alias).put("description", description).put("id", storedSessionId).put("created_at_ms", createdAtMs).put("request", request)

    companion object {
        fun fromJson(json: JSONObject): TurnCreateRecord = TurnCreateRecord(
            json.getString("turn_id").also { require(it.isNotBlank()) { "blank turn id" } },
            TurnCreateState.valueOf(json.getString("state")), json.optString("title"), json.optString("alias"),
            json.optString("description"), json.optString("id"), json.optLong("created_at_ms"), json.optString("request"))
    }
}

/**
 * Durable journal of voice turns that created a conversation, kept next to the registry (same
 * dashboard and profile). It is what makes a replayed turn id create at most one session and
 * submit its transcript at most once, across a process restart. It holds no transcript. Every
 * write is committed to storage or throws; an unreadable journal throws and is never replaced.
 */
class TurnCreateJournal(store: KeyValueStore) {
    private val list = DurableList(store, KEY, "record of created conversations")

    @Synchronized
    fun all(): List<TurnCreateRecord> = list.read().map {
        try {
            TurnCreateRecord.fromJson(it)
        } catch (_: JSONException) {
            throw list.corrupt()
        } catch (_: IllegalArgumentException) {
            throw list.corrupt()
        }
    }

    fun find(turnId: String): TurnCreateRecord? = all().firstOrNull { it.turnId == turnId }

    @Synchronized
    fun put(record: TurnCreateRecord) =
        list.write((all().filterNot { it.turnId == record.turnId } + record).takeLast(MAX_RECORDS).map { it.toJson() })

    @Synchronized
    fun remove(turnId: String) = list.write(all().filterNot { it.turnId == turnId }.map { it.toJson() })

    companion object {
        const val KEY = "turn_create_journal_v1"
        const val MAX_RECORDS = 64
    }
}

/** The router asked for a new conversation and the Phone could not provide one. Nothing was delivered. */
class RecipientCreateException(val reason: String, message: String) : HermesException(message)

/** A conversation row for the Phone UI: our registry entry joined with the dashboard's row. */
data class AppConversation(val owned: OwnedSession, val stored: StoredSession, val unread: Boolean = false, val receivedAt: Double = 0.0)

/**
 * What [AppSessionRepository.listConversations] found: the conversations (this object is that list), and how far the look went.
 * [inProgress] marks a listing handed over while more pages are still being read; its conversations are already registered and
 * usable. [complete] is false when the scan stopped early (a page failed, or the server's pages stopped advancing) or a check
 * failed, and always while [inProgress]; [scanned] distinct server rows of [total] were read. [notAdopted] counts marked sessions
 * that were seen but not taken in (no free place or alias, an unusable id, an unverifiable lineage, or a creation-order read that did
 * not finish). [error] names a failure by
 * class only.
 */
class ConversationListing(
    val conversations: List<AppConversation>,
    val complete: Boolean = true,
    val scanned: Int = 0,
    val total: Int = 0,
    val notAdopted: Int = 0,
    val error: String? = null,
    val inProgress: Boolean = false,
    /** Positive observations only; an unseen row in an unfinished scan is not a revocation. */
    val removedIds: Set<String> = emptySet(),
) : List<AppConversation> by conversations {
    override fun equals(other: Any?): Boolean = conversations == other
    override fun hashCode(): Int = conversations.hashCode()
    override fun toString(): String = conversations.toString()
}

/**
 * App-only session management over the existing dashboard + gateway surface, with no Hermes
 * change. A session is this app's when its exact id is in the local registry AND the server row
 * is marked for the app by `created_source` (see [judge]); `source` is a mutable routing label and
 * does not decide it. Listing, history, archive and submit check both before touching a session,
 * and fail closed otherwise. This does not stop the same dashboard
 * identity from reaching its other sessions through other clients; it only keeps this app to its own.
 *
 * Everything that changes the registry or the journal (a conversation the router asked for, one
 * made by hand, a rename, archive and unarchive, the routing session) runs under ONE lock, so an
 * alias is checked and registered without anything else changing in between, and the limit of
 * [DestinationAllowlist.MAX_ENTRIES] active conversations holds. Writes are durable
 * ([KeyValueStore.commitString], on [io]) and their failure is an error, never ignored.
 */
class AppSessionRepository(
    private val api: HermesSessionsApi,
    private val conversations: HermesConversationPort,
    val registry: OwnedSessionRegistry,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The routing session's own model ([RouterRuntime]); null leaves it on the profile's default. */
    private val routerRuntime: SessionRuntimeSpec? = RouterRuntime.LUNA_LOW,
    /** Metadata-only diagnostics (never text or ids): the router model's state. */
    private val diagnostic: (String) -> Unit = {},
) {
    internal var onConversationCreated: suspend (String) -> Unit = {}
    internal var onConversationVerified: suspend (String,Double) -> Unit = { _,_ -> }
    /** After a compression rekey is durable: the old id and its continuation, moved only along the server's own compression edge. */
    internal var onConversationRekeyed: suspend (String,String) -> Unit = { _,_ -> }
    /** The id a compression rekey moved this conversation to, by the registry's durable record; the same id otherwise. */
    fun continuationOf(storedSessionId: String): String =
        registry.all().firstOrNull { it.role == OwnedRole.CONVERSATION && storedSessionId in it.formerIds }?.storedSessionId ?: storedSessionId
    private val verifiedSources = HashSet<String>()
    private val ineligible = HashSet<String>()
    private val journal = TurnCreateJournal(registry.store)
    private val lock = Mutex()

    /**
     * The active scan (archived = false, adopting) being read now, if any; a Live catalogue read ([catalogue]) can be joined by another
     * one ([listOrJoinConversations]). [startWrites] is [OwnedSessionRegistry.writes] when it started and [ownWrites] counts the writes it
     * made itself (all registry writes are made under [lock], so they are counted exactly). [listing] is null when it ended without one.
     */
    private class InFlightScan(val startWrites: Long, val catalogue: Boolean = false) {
        val listing = CompletableDeferred<ConversationListing?>()
        @Volatile var ownWrites = 0L
    }
    private val inFlightLock = Any()
    private var inFlight: InFlightScan? = null

    /** Marks the coroutines of a Live catalogue read ([listOrJoinConversations]); see [yieldToCatalogue]. */
    private class CatalogueRead : AbstractCoroutineContextElement(CatalogueRead) { companion object Key : CoroutineContext.Key<CatalogueRead> }
    /** Live catalogue reads in progress. */
    private val catalogueReads = MutableStateFlow(0)

    /**
     * While a Live call's catalogue is being read, every other complete scan and reconciliation read waits here before its next
     * dashboard request, so on a dashboard that answers one list read at a time the call is not queued behind them. A request already
     * sent is never cut off and nothing is dropped: they continue where they were once the catalogue is read. Interactive conversation
     * reads ([history]) never wait here.
     */
    private suspend fun yieldToCatalogue() {
        if (coroutineContext[CatalogueRead] == null && catalogueReads.value > 0) catalogueReads.first { it == 0 }
    }

    /** What the journal knows about [turnId], if it ever asked for a new conversation. */
    fun turnCreateRecord(turnId: String): TurnCreateRecord? = journal.find(turnId)

    private fun active(all: List<OwnedSession> = registry.all()) = all.filter { it.role == OwnedRole.CONVERSATION && !it.archived }

    /** [storedSessionId] if it is one of this app's active conversations (e.g. a routed turn's destination to open), else null. */
    fun activeConversation(storedSessionId: String): OwnedSession? = active().firstOrNull { it.storedSessionId == storedSessionId }

    /**
     * Creates the conversation a voice turn's router asked for, at most once per [turnId], in
     * this order, each step only after the one before it is safely done:
     * 1. the journal entry PENDING is committed to storage (if that fails, nothing is asked of the server);
     * 2. `session.create`;
     * 3. CREATED with the server's id is committed (if that fails, the turn ends; after a restart
     *    the entry still reads PENDING and the turn stays ambiguous);
     * 4. the created row is read back (this app's source, not archived) and the registry entry is
     *    committed (if that fails, the turn ends; after a restart it resumes from CREATED).
     * A repeated call for the same turn returns the same conversation. If an earlier attempt may or
     * may not have created a session, it fails closed as `create_ambiguous` rather than create a
     * second one. The journal records the intent before the RPC and only registers a confirmed
     * create result. The alias is the router's suggestion, or that plus a suffix derived from the turn id when it is
     * already in use; an existing conversation is never reused in its place.
     */
    suspend fun createForTurn(turnId: String, intent: CreateIntent, request: String = ""): OwnedSession = lock.withLock {
        journal.find(turnId)?.let { record ->
            if (record.state == TurnCreateState.PENDING) {
                throw RecipientCreateException("create_ambiguous",
                    "create_ambiguous: a new conversation may already have been created for this request; not creating another")
            }
            return@withLock registerCreated(record)
        }
        val current = active()
        if (current.size >= DestinationAllowlist.MAX_ENTRIES) {
            throw RecipientCreateException("create_limit", "create_limit: there are already ${DestinationAllowlist.MAX_ENTRIES} conversations")
        }
        val alias = uniqueAlias(intent.alias, turnId, current.map { it.alias }.toSet())
        val title = TextSanitizer.clean(intent.title).take(MAX_TITLE_CHARS)
        val pending = TurnCreateRecord(turnId, TurnCreateState.PENDING, title, alias, DestinationAllowlist.cleanDescription(intent.description), request = request)
        withContext(io) { journal.put(pending) }
        val created = try {
            conversations.create(AppSources.CONVERSATION, title, "", hidden = false)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Only an answer from the server (an RPC error) or a failure before anything was sent
            // (no sign-in) proves nothing was created; otherwise the journal entry stays PENDING.
            if (error is HermesRpcException || error is HermesAuthRequiredException) {
                withContext(io) { journal.remove(turnId) }
                if (error is HermesAuthRequiredException) throw error
                throw RecipientCreateException("create_failed", "create_failed: the dashboard refused to create a conversation")
            }
            throw RecipientCreateException("create_ambiguous", "create_ambiguous: creating a conversation did not finish; not retrying")
        }
        val record = pending.copy(state = TurnCreateState.CREATED, storedSessionId = created.storedSessionId, createdAtMs = clock())
        withContext(io) { journal.put(record) }
        registerCreated(record).also { onConversationCreated(it.storedSessionId) }
    }

    /** The [RecipientCreator] the voice orchestrator uses: creation only ever goes through this repository. */
    fun recipientCreator(): RecipientCreator = object : RecipientCreator {
        override fun previous(turnId: String): PriorCreate? = journal.find(turnId)?.let {
            PriorCreate(CreateIntent(it.title, it.alias, it.description), it.state == TurnCreateState.SUBMITTED, it.request)
        }

        override suspend fun create(turnId: String, intent: CreateIntent, request: String): CreatedRecipient = createForTurn(turnId, intent, request).let {
            CreatedRecipient(DestinationEntry(it.alias, it.storedSessionId, it.description.ifBlank { it.title }), it.title)
        }

        override suspend fun requireDeliverable(storedSessionId: String) = this@AppSessionRepository.requireDeliverable(storedSessionId)

        override suspend fun markSubmitted(turnId: String): Boolean = markTurnSubmitted(turnId)
    }

    /**
     * Must be called right before the turn's transcript is submitted; false if it already was.
     * SUBMITTED is committed to storage first: if that fails it throws and nothing may be submitted.
     */
    suspend fun markTurnSubmitted(turnId: String): Boolean = lock.withLock {
        val record = journal.find(turnId) ?: return@withLock true
        if (record.state != TurnCreateState.CREATED) return@withLock false
        withContext(io) { journal.put(record.copy(state = TurnCreateState.SUBMITTED)) }
        true
    }

    /**
     * Checked right before a voice transcript is submitted, after the acknowledgement played: the
     * destination must still be this app's conversation, not archived here or on the dashboard.
     */
    suspend fun requireDeliverable(storedSessionId: String) {
        deliverableConversation(storedSessionId, exact = false)
    }

    /** Local custody at the gateway send boundary, after the fresh dashboard check. */
    fun stillOwnsLiveSelection(storedSessionId: String): Boolean =
        currentLiveSelection(storedSessionId) != null

    private fun currentLiveSelection(storedSessionId: String) = registry.find(storedSessionId)?.takeIf {
        it.role == OwnedRole.CONVERSATION && !it.archived && !it.retired
    }

    /** Exact selected chat and its current display metadata, verified without a catalogue scan. */
    suspend fun deliverableConversation(storedSessionId: String, exact: Boolean = true, cancellableRead: Boolean = false): AppConversation {
        val owned = registry.find(storedSessionId)
        if (owned == null || owned.role != OwnedRole.CONVERSATION) throw SessionNotOwnedException("session was not created by this app")
        if (owned.archived) throw SessionNotOwnedException("the conversation '${owned.alias}' was archived; nothing was sent")
        val verdict = judge(storedSessionId, cancellableRead)
        val row = verdict.row ?: throw SessionNotOwnedException("session no longer exists on the dashboard")
        markEligibility(storedSessionId, verdict.eligible)
        if (!verdict.eligible) throw SessionNotOwnedException(NOT_MARKED)
        if (!exact) onConversationVerified(storedSessionId, row.lastActive)
        if (row.archived) throw SessionNotOwnedException("the conversation '${owned.alias}' was archived; nothing was sent")
        if (!exact) return AppConversation(owned, row)
        if (row.endReason == COMPRESSION)
            throw SessionNotOwnedException("the selected conversation moved; nothing was sent")
        val current = currentLiveSelection(storedSessionId)
            ?: throw SessionNotOwnedException("the selected conversation changed; nothing was sent")
        onConversationVerified(storedSessionId, row.lastActive)
        return AppConversation(current, row)
    }

    /**
     * Registers a journalled created session once the server row proves it is ours, visible and
     * active; the alias is checked again at this point. Called with [lock] held.
     */
    private suspend fun registerCreated(record: TurnCreateRecord): OwnedSession {
        val all = registry.all()
        all.firstOrNull { it.storedSessionId == record.storedSessionId }?.let { existing ->
            if (existing.role != OwnedRole.CONVERSATION || existing.archived) {
                throw RecipientCreateException("create_unavailable", "create_unavailable: the conversation created for this request is no longer available")
            }
            return existing
        }
        if (!DestinationAllowlist.isValidSessionId(record.storedSessionId)) {
            throw RecipientCreateException("create_unverified", "create_unverified: the dashboard returned an unusable session id")
        }
        val row = api.getSession(record.storedSessionId)
        if (row == null || row.id != record.storedSessionId || row.archived || !AppSources.accepts(row.createdSource, OwnedRole.CONVERSATION, locallyCreated = true)) {
            throw RecipientCreateException("create_unverified", "create_unverified: the new conversation could not be verified on the dashboard")
        }
        val current = active(all)
        if (current.size >= DestinationAllowlist.MAX_ENTRIES) {
            throw RecipientCreateException("create_limit", "create_limit: there are already ${DestinationAllowlist.MAX_ENTRIES} conversations")
        }
        // After a restart the journalled alias may have been taken meanwhile: never register a duplicate.
        val alias = uniqueAlias(record.alias, record.turnId, current.map { it.alias }.toSet())
        val session = OwnedSession(row.id, OwnedRole.CONVERSATION, record.title, alias, record.description,
            archived = false, createdAtMs = record.createdAtMs, locallyCreated = true)
        withContext(io) { registry.put(session) }
        return session
    }

    private fun uniqueAlias(suggested: String, turnId: String, taken: Set<String>): String {
        if (suggested !in taken) return suggested
        val digest = MessageDigest.getInstance("SHA-256").digest(turnId.toByteArray()).joinToString("") { "%02x".format(it) }
        for (length in listOf(4, 8, 16)) {
            val suffix = "-" + digest.take(length)
            val candidate = suggested.take(32 - suffix.length) + suffix
            if (candidate !in taken) return candidate
        }
        throw RecipientCreateException("create_alias", "create_alias: no free alias for the new conversation")
    }

    /**
     * A conversation made by hand. Its alias must be free: a clash is refused (a conversation the
     * router asks for gets a suffix instead). Titles need not be unique; the alias tells two
     * conversations with the same title apart.
     */
    suspend fun createConversation(title: String, alias: String, description: String): OwnedSession = lock.withLock {
        val cleanTitle = TextSanitizer.clean(title).ifEmpty { "Hermes Voice" }.take(MAX_TITLE_CHARS)
        val cleanAlias = requireNotNull(DestinationAllowlist.normalizeAlias(alias)) {
            "alias must be 1-32 characters: lowercase letters, digits, '-' or '_'"
        }
        val cleanDescription = DestinationAllowlist.cleanDescription(description)
        require(cleanDescription.length <= DestinationAllowlist.MAX_DESCRIPTION_CHARS) { "description is too long" }
        requireAliasFree(cleanAlias, exceptSessionId = null)
        requireRoom()
        val created = conversations.create(AppSources.CONVERSATION, cleanTitle, "", hidden = false)
        if (registry.find(created.storedSessionId)?.role == OwnedRole.ROUTER)
            throw SessionNotOwnedException("a routing session cannot be a conversation")
        val session = OwnedSession(created.storedSessionId, OwnedRole.CONVERSATION, cleanTitle, cleanAlias, cleanDescription,
            archived = false, createdAtMs = clock(), locallyCreated = true)
        withContext(io) { registry.put(session) }
        onConversationCreated(session.storedSessionId)
        session
    }

    /** Ensure the active router and prove its pinned runtime before use. */
    suspend fun ensureRoutingSession(): OwnedSession = lock.withLock {
        val router = routingSessionLocked()
        val spec = routerRuntime ?: return@withLock router
        if (router.modelSpec == spec.key) return@withLock router
        // Made by an earlier build, or created here without a provable model: switch THIS session only, read back.
        val switched = try {
            conversations.ensureRuntime(router.storedSessionId, spec)
        } catch (error: SessionRuntimeException) {
            // The detail says whether a switch was sent (then its effect may exist); the request itself never was.
            diagnostic("router_model=failed reason=${error.reason} stage=${error.stage} write=${error.write}")
            throw RouterModelException(error.reason, "router model ${spec.model} (${spec.reasoningEffort} reasoning) could not be set on the " +
                "routing session (${error.reason}): ${error.message}; your request was not sent")
        } catch (error: HermesRpcException) {
            diagnostic("router_model=failed reason=rpc_${error.code} write=none")
            throw RouterModelException("rpc_${error.code}", "router model ${spec.model} could not be set on the routing session " +
                "(code ${error.code}); your request was not sent")
        } catch (error: HermesAuthRequiredException) {
            throw error
        } catch (error: HermesException) {
            // A connection that failed some other way: the same visible error, tried again on the next request.
            diagnostic("router_model=failed reason=${error.javaClass.simpleName}")
            throw RouterModelException("transport", "router model ${spec.model} could not be set on the routing session " +
                "(${error.javaClass.simpleName}); your request was not sent")
        }
        diagnostic("router_model=${if (switched.switched) "switched" else "already"} spec=${spec.key} build_polls=${switched.polls} setup_ms=${switched.waitedMs}")
        withContext(io) { registry.update(router.storedSessionId) { it.copy(modelSpec = spec.key) } }
    }

    /** The routing session to use (made or replaced here when needed), before its model is checked. Called with [lock] held. */
    private suspend fun routingSessionLocked(): OwnedSession {
        val current = registry.router()
        if (current == null) return firstRouter()
        val legacy = current.routerKind == RouterKind.TOOL
        if (!legacy && (current.contract >= RoutingContract.VERSION || routerMigrationPending())) return current
        val key = kindKey(current.storedSessionId)
        if (registry.store.getString(key) == STOPPED) return current
        if (current.contract < RoutingContract.VERSION && !routerMigrationPending()) {
            if (!saveMarker(KEY_ROUTER_MIGRATION, RoutingContract.VERSION.toString())) {
                if (legacy) return current
                throw markerFailure()
            }
        }

        // A pending kind migration survives a lost ACK, failed read-back or process death. The
        // predecessor ID scopes it independently of the older one-shot contract migration.
        val request = registry.store.getString(key) ?: newRequest()
        // A failed SharedPreferences commit may still be visible in memory. Prove durability again.
        if (!saveMarker(key, request)) return current
        val registeredIds = registry.all().mapTo(HashSet()) { it.storedSessionId }
        val started = System.nanoTime()
        val created = try {
            withTimeoutOrNull(5_000) {
                val result = try {
                    conversations.createRouter(request, routerRuntime, fallback = false, registeredIds = registeredIds)
                } catch (refused: HermesRpcException) {
                    if (!refused.isPreCommitCreateRefusal()) throw refused
                    saveMarker(key, STOPPED)
                    diagnostic("router_kind=${current.routerKind.name.lowercase()} action=kept reason=refused")
                    return@withTimeoutOrNull null
                }
                if (registry.find(result.storedSessionId) != null) return@withTimeoutOrNull null
                val row = api.getSession(result.storedSessionId) ?: return@withTimeoutOrNull null
                if (row.id != result.storedSessionId || !AppSources.accepts(row.createdSource, OwnedRole.ROUTER, true, RouterKind.GUI))
                    return@withTimeoutOrNull null
                val spec = routerRuntime
                if (spec != null && !result.matchesRouter(spec)) {
                    conversations.ensureRuntime(result.storedSessionId, spec)
                }
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: run {
            if (registry.store.getString(key) != STOPPED)
                diagnostic("router_kind=${current.routerKind.name.lowercase()} action=kept reason=unverified")
            return current
        }
        val replacement = registerRouter(created, RouterKind.GUI, current)
        val remainingMs = 5_000 - (System.nanoTime() - started) / 1_000_000
        if (replacement != current && nameRegisteredRouter(created, remainingMs))
            synchronized(verifiedSources) { verifiedSources += "${AppSources.ROUTER}|${replacement.storedSessionId}" }
        return replacement
    }

    private fun kindKey(id: String) = "router_gui_v1_$id"
    private fun newRequest() = java.util.UUID.randomUUID().toString().replace("-", "")
    private suspend fun saveMarker(key: String, value: String) = withContext(io) { registry.store.commitString(key, value) }
    private fun markerFailure() = LocalStoreException("store_write_failed",
        "store_write_failed: the routing session update couldn't be saved on this phone; nothing was sent")

    // Other RPC errors can arrive after commit. Keep the receipt for an idempotent retry.
    private fun HermesRpcException.isPreCommitCreateRefusal() = when (reason) {
        "permission_denied", "profile_mismatch", "invalid_params", "unknown_method" -> true
        else -> false
    }

    private suspend fun firstRouter(): OwnedSession {
        // A refused GUI launch and its tool fallback have distinct, stable creation receipts.
        val all = registry.all()
        val registeredIds = all.mapTo(HashSet()) { it.storedSessionId }
        val firstKey = FIRST_ROUTER + all.lastOrNull { it.role == OwnedRole.ROUTER }?.storedSessionId.orEmpty()
        val intent = registry.store.getString(firstKey) ?: newRequest()
        if (!saveMarker(firstKey, intent)) throw markerFailure()
        var fallback = intent.startsWith("tool:")
        val created = try {
            try {
                conversations.createRouter(intent.removePrefix("tool:"), routerRuntime, fallback, registeredIds)
            } catch (refused: HermesRpcException) {
                if (fallback || !refused.isPreCommitCreateRefusal()) throw refused
                val request = newRequest()
                if (!saveMarker(firstKey, "tool:$request")) throw markerFailure()
                fallback = true
                diagnostic("router_kind=tool action=fallback reason=refused")
                conversations.createRouter(request, routerRuntime, fallback = true, registeredIds = registeredIds)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error is HermesAuthRequiredException || error is LocalStoreException) throw error
            throw routerCreateFailure(error)
        }
        if (registry.find(created.storedSessionId) != null) throw routerCreateFailure(IllegalStateException())
        if (fallback && !saveMarker(kindKey(created.storedSessionId), STOPPED)) throw markerFailure()
        val router = registerRouter(created, if (fallback) RouterKind.TOOL else RouterKind.GUI, null)
        if (!fallback) nameRegisteredRouter(created, 3_000)
        return router
    }

    private suspend fun nameRegisteredRouter(created: CreatedSession, remainingMs: Long): Boolean =
        bestEffortTitle(minOf(remainingMs, 3_000)) { conversations.nameInteractiveRouter(created) }

    private suspend fun bestEffortTitle(ms: Long, block: suspend () -> Boolean): Boolean = try {
        withTimeoutOrNull(ms) { block() } == true
    } catch (cancelled: CancellationException) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        false
    } catch (_: Exception) {
        false
    }

    private fun CreatedSession.matchesRouter(spec: SessionRuntimeSpec) =
        model == spec.model && provider == spec.provider && reasoningEffort == spec.reasoningEffort

    private suspend fun registerRouter(created: CreatedSession, kind: RouterKind, current: OwnedSession?): OwnedSession {
        val spec = routerRuntime
        // Replacements have also passed the bounded runtime check above.
        val pinned = spec != null && (current != null || created.matchesRouter(spec))
        val router = OwnedSession(created.storedSessionId, OwnedRole.ROUTER, LEGACY_ROUTER_TITLE, "", "",
            archived = false, createdAtMs = clock(), contract = RoutingContract.VERSION, modelSpec = if (pinned) spec!!.key else "", locallyCreated = true, routerKind = kind)
        if (current != null && current.routerKind == RouterKind.TOOL) {
            if (!withContext(io) { registry.replaceLegacyRouter(current, router) }) {
                diagnostic("router_kind=tool action=kept reason=storage")
                return current
            }
        } else withContext(io) {
            registry.replaceAll { all ->
                all.map { if (it.role == OwnedRole.ROUTER && !it.retired) it.copy(retired = true) else it } + router
            }
        }
        if (pinned) diagnostic("router_model=created spec=${spec!!.key}")
        diagnostic("router_kind=${kind.name.lowercase()} action=${if (current == null) "created" else "replaced"} reason=verified")
        return router
    }

    /**
     * The first routing session's create failed: named by the error's code or class only (the gateway's text can carry
     * paths or details that must not be shown). An unanswered create may still have happened on the server; nothing is
     * registered or retried here either way.
     */
    private fun routerCreateFailure(error: Exception): RouterCreateException {
        val (reason, detail) = when (error) {
            is HermesRpcException -> "router_create_refused" to "the gateway refused creating it (code ${error.code})"
            is HermesException, is java.io.IOException -> "router_create_unknown" to
                "no answer came (${error.javaClass.simpleName}), so whether the gateway created it is unknown; nothing was registered"
            else -> "router_create_failed" to "creating it failed (${error.javaClass.simpleName}); nothing was registered"
        }
        diagnostic("router_create=failed reason=$reason")
        return RouterCreateException(reason, "the routing session could not be created ($reason): $detail; your request was not sent")
    }

    /** A replacement of the routing session was started for this contract version and never recorded as done. */
    private fun routerMigrationPending(): Boolean = registry.store.getString(KEY_ROUTER_MIGRATION) == RoutingContract.VERSION.toString()

    /**
     * The conversations this app shows: its registered ones that are still marked, plus (when [adoptMarked]) newly marked ones.
     * Eligibility is the server's `sessions.created_source`; the mutable `source` is not consulted for it (see [judge]).
     * - The scan is `GET /api/sessions` (no created_source filter exists), pages of [PAGE_SIZE] in recent order, followed until the
     *   server has no more rows. There is no page or row ceiling. Each page is processed (judged, adopted, registered) as soon as it
     *   arrives, and [onProgress] then receives everything found so far with [ConversationListing.inProgress] set; no lock is held
     *   while a page is being fetched, so what was found is usable (voice destinations, sends, new conversations) while later pages
     *   are still being read. Offset pages of a changing list are not a snapshot: a row can move between pages, so a row seen twice
     *   is used once, and a full page that brings no new row ends the scan as a failure rather than looping. The list appends every
     *   pinned row a page missed, archived or not, to that page: the next page starts after the ordered window ([PAGE_SIZE] rows on),
     *   a row of the other archive view is ignored, and pinned rows do not count as progress.
     * - A scan that cannot add anything (the Watch reader, a revoke-only synchronization, the archived view) ends once every
     *   registered conversation of its scope was seen. A scan that ended early, or failed, checks the registered conversations it did
     *   not see one by one (at most [MAX_INDIVIDUAL]); those never seen are left as they are, never revoked for being unseen.
     * - A previously unregistered session is adopted only when its created_source is the marker (never on `source` alone, never
     *   when the field is absent), it is not the routing session, and an alias and one of the [DestinationAllowlist.MAX_ENTRIES]
     *   places are free. The adoptions and compression re-keys of one page are ONE durable write; if it fails nothing of that page is
     *   adopted. What earlier pages registered stays registered when a later page fails or the scan is cancelled.
     * - Archived rows, pinned ones included, are not adopted, and the Watch reader never adopts.
     * - While a Live call's catalogue is being read ([listOrJoinConversations]), this scan waits before each next page.
     */
    suspend fun listConversations(
        archived: Boolean,
        adoptMarked: Boolean = true,
        onProgress: (suspend (ConversationListing) -> Unit)? = null,
    ): ConversationListing {
        if (archived || !adoptMarked) return scanConversations(archived, adoptMarked, onProgress, null)
        return inFlightScan { scanConversations(false, true, onProgress, it) }
    }

    /** Runs one active adopting scan as the one being read now ([InFlightScan]). */
    private suspend fun inFlightScan(catalogue: Boolean = false, scan: suspend (InFlightScan) -> ConversationListing): ConversationListing {
        val shared = InFlightScan(registry.writes, catalogue)
        synchronized(inFlightLock) { inFlight = shared }
        var listing: ConversationListing? = null
        try {
            return scan(shared).also { listing = it }
        } finally {
            synchronized(inFlightLock) { if (inFlight === shared) inFlight = null }
            shared.listing.complete(listing)
        }
    }

    /**
     * The active list for a caller that needs it complete and current within a deadline (a Live call). It is read in the dashboard's
     * cheaper creation order ([HermesSessionsApi.listSessionsByCreation]) to the end, the same rows and checks as [listConversations],
     * and newly marked sessions are taken in only after the last page, in one write, when the outcome cannot depend on the order: all of
     * them fit the free places and none of their aliases depends on another's. A conversation the dashboard unarchived would take a place
     * and an alias in page order, so that read writes no such unarchive. Otherwise the default order's scan decides which are taken in and
     * unarchived, as it always has, within this same read. Nothing found is presented in the order pages were read.
     *
     * A default-order scan already being read (the Phone list's own) is not waited for: on the owner's dashboard it costs about three
     * times as much per page. While this read runs, that scan and every other complete scan or reconciliation read wait before their
     * next request ([yieldToCatalogue]). Only another Live catalogue read still being read is joined, never a finished one, and not one
     * that started before this app changed its registry (a rename, archive, creation) other than by that read itself. A joined read that
     * ends without a listing is not used: a newer one is joined, or this call reads the list itself. Cancelling this call stops only this
     * wait. [pages] counts the list pages this call's own read received (a fixed-number diagnostic).
     */
    suspend fun listOrJoinConversations(pages: AtomicInteger? = null): ConversationListing {
        catalogueReads.update { it + 1 }
        try {
            return withContext(CatalogueRead()) { readOrJoinCatalogue(pages) }
        } finally {
            catalogueReads.update { it - 1 }
        }
    }

    private suspend fun readOrJoinCatalogue(pages: AtomicInteger?): ConversationListing {
        while (true) {
            val running = synchronized(inFlightLock) { inFlight }
                ?.takeIf { it.catalogue && !it.listing.isCompleted && registry.writes == it.startWrites + it.ownWrites }
                ?: return inFlightScan(catalogue = true) { shared ->
                    try {
                        scanConversations(false, true, null, shared, byCreation = true, pageCount = pages)
                    } catch (_: OrderDependentAdoption) {
                        scanConversations(false, true, null, shared, pageCount = pages)
                    }
                }
            running.listing.await()?.let { return it }
        }
    }

    /** Taking in this scan's newly marked sessions would depend on the order they were read in; nothing of them was written. */
    private class OrderDependentAdoption : Exception()

    private suspend fun scanConversations(
        archived: Boolean,
        adoptMarked: Boolean,
        onProgress: (suspend (ConversationListing) -> Unit)?,
        shared: InFlightScan?,
        byCreation: Boolean = false,
        pageCount: AtomicInteger? = null,
    ): ConversationListing {
        val adopting = adoptMarked && !archived
        val registered = registry.all()
        if (!adopting && registered.none { it.role == OwnedRole.CONVERSATION }) return ConversationListing(emptyList())
        val filter = if (archived) ArchivedFilter.ONLY else ArchivedFilter.EXCLUDE
        val scan = ListScan(archived, adopting, shared, deferAdoption = byCreation && adopting)
        var offset = 0
        var total = 0
        var pages = 0
        var complete = false
        var error: String? = null
        while (true) {
            yieldToCatalogue()
            val result = try {
                readWithRetries(ReadOp.LIST) {
                    if (byCreation) api.listSessionsByCreation(filter, limit = PAGE_SIZE, offset = offset)
                    else api.listSessions(null, filter, limit = PAGE_SIZE, offset = offset)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: HermesAuthRequiredException) {
                throw auth
            } catch (failure: Exception) {
                if (pages == 0) throw failure
                error = "the list stopped after ${scan.rowCount} of $total sessions (${failure.javaClass.simpleName})"
                break
            }
            pages++
            pageCount?.incrementAndGet()
            // Every pinned row a window missed, of either archive state, is appended after that window (hermes_state_sessions.py
            // list_sessions_rich include_pinned), so offset addresses the ordered window only and a row of the other view is no part of
            // this scan. Pinned rows recur on every page by design: only unpinned ones show whether the window moved.
            val inView = result.sessions.filter { it.archived == archived }
            val fresh = scan.fresh(inView)
            offset += PAGE_SIZE
            total = maxOf(result.total, scan.rowCount)
            val full = result.sessions.size >= PAGE_SIZE
            val freshIds = fresh.mapTo(HashSet()) { it.id }
            val unpinned = inView.filter { !it.pinned }
            if (full && unpinned.isNotEmpty() && unpinned.none { it.id in freshIds }) {
                error = "the list made no progress after ${scan.rowCount} of $total sessions (a full page held only rows already read)"
                break
            }
            scan.absorb(fresh)
            if (!full || offset >= result.total || scan.nothingLeftToFind()) {
                complete = true
                break
            }
            if (onProgress != null) {
                try {
                    onProgress(scan.listing(total, complete = false, error = null, inProgress = true))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
        scan.adoptDeferred(complete)
        // The default dashboard list may filter out a registered id (for example by delegate
        // classification) even when pagination is complete. Only exact authenticated metadata,
        // not absence from that list, can decide its marker eligibility.
        scan.verifyUnseen()
        return scan.listing(total, complete, error, inProgress = false)
    }

    /** The state of one [listConversations] scan: what was read, judged, registered and shown so far. */
    private inner class ListScan(private val archived: Boolean, private val adopting: Boolean, private val shared: InFlightScan?,
                                 private val deferAdoption: Boolean = false) {
        /** [lock] for this scan's own registry changes, counted for whoever waits for it ([InFlightScan.ownWrites]). */
        private suspend fun locked(block: suspend () -> Unit) = lock.withLock {
            val before = registry.writes
            try {
                block()
            } finally {
                shared?.let { it.ownWrites += registry.writes - before }
            }
        }

        private val rows = HashSet<String>()
        private val seen = HashSet<String>()
        private val rekeyed = HashSet<String>()
        private val shown = LinkedHashMap<String, AppConversation>()
        private val removed = HashSet<String>()
        private val prejudged = HashMap<String, Verdict?>()
        private var notAdopted = 0
        private var degraded = false
        private var judgeFailures = 0
        /** Newly marked sessions a [deferAdoption] scan holds back until after its last page ([adoptDeferred]). */
        private val deferred = ArrayList<StoredSession>()
        /** While a [deferAdoption] scan reads its pages, an unarchive it meets is held, not written ([sync]); [heldUnarchive] records one. */
        private var holdingUnarchives = deferAdoption
        private var heldUnarchive = false

        val rowCount: Int get() = rows.size

        fun fresh(page: List<StoredSession>): List<StoredSession> = page.filter { rows.add(it.id) }

        fun nothingLeftToFind(): Boolean = !adopting &&
            registry.all().filter { it.role == OwnedRole.CONVERSATION && it.archived == archived }.all { it.storedSessionId in seen }

        fun listing(total: Int, complete: Boolean, error: String?, inProgress: Boolean) = ConversationListing(
            shown.values.toList(), complete && !degraded, rows.size, total, notAdopted,
            error ?: if (degraded) "some sessions could not be checked" else null, inProgress, removed.toSet())

        private fun isProjected(row: StoredSession) = row.lineageIds.size > 1 && row.lineageIds.last() == row.id

        private suspend fun prejudge(page: List<StoredSession>) {
            val owned = registry.all().filter { it.role == OwnedRole.CONVERSATION }.map { it.storedSessionId }.toSet()
            for (row in page) {
                if (!isProjected(row) || !directlyEligible(row) || prejudged.containsKey(row.id)) continue
                if (!adopting && row.id !in owned && row.lineageIds.dropLast(1).none { it in owned }) continue
                prejudged[row.id] = try {
                    judge(row.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (auth: HermesAuthRequiredException) {
                    throw auth
                } catch (_: Exception) {
                    null
                }
            }
        }

        private suspend fun judged(id: String): Verdict? {
            if (prejudged.containsKey(id)) {
                return prejudged.remove(id).also { if (it == null) { degraded = true; judgeFailures++ } }
            }
            return try {
                judge(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: HermesAuthRequiredException) {
                throw auth
            } catch (_: Exception) {
                degraded = true
                judgeFailures++
                null
            }
        }

        private suspend fun sync(pair: Pair<OwnedSession, StoredSession>) {
            val (mine, row) = pair
            // The dashboard's archived flag wins, except that a conversation unarchived elsewhere whose
            // alias is now used by another one stays archived here until it is renamed.
            val synced = when {
                mine.archived == row.archived -> mine
                !row.archived && (aliasTaken(mine.alias, mine.storedSessionId) || active().size >= DestinationAllowlist.MAX_ENTRIES) -> mine
                // In page order it would take a place and an alias ahead of newly marked sessions: the default order decides it.
                holdingUnarchives && !row.archived -> mine.also { heldUnarchive = true }
                else -> withContext(io) { registry.update(row.id) { it.copy(archived = row.archived) } }
            }
            shown[row.id] = AppConversation(synced, row)
        }

        /**
         * Takes in what a [deferAdoption] scan held back, as one page, once every page was read. A held unarchive, or a [batch] outcome
         * that would depend on the order the sessions were read in, ends this scan ([OrderDependentAdoption]) before anything of them is
         * written. An unfinished scan has not seen every candidate, so it takes in none of them (counted as not taken in).
         */
        suspend fun adoptDeferred(complete: Boolean) {
            if (!deferAdoption) return
            holdingUnarchives = false
            val held = deferred.toList()
            deferred.clear()
            if (!complete) { notAdopted += held.size; return }
            if (heldUnarchive) throw OrderDependentAdoption()
            if (held.isNotEmpty()) absorb(held, batch = true)
        }

        suspend fun absorb(page: List<StoredSession>, batch: Boolean = false) {
            if (page.isEmpty()) return
            prejudge(page)
            locked {
                val all = registry.all()
                val ownedById = all.filter { it.role == OwnedRole.CONVERSATION }.associateBy { it.storedSessionId }
                val routerIds = all.filter { it.role == OwnedRole.ROUTER }.mapTo(HashSet()) { it.storedSessionId }
                val registeredIds = all.map { it.storedSessionId }.toSet()
                val revoked = HashSet<String>()
                val confirmed = LinkedHashMap<String, Pair<OwnedSession, StoredSession>>()
                val rekeys = LinkedHashMap<String, String>()
                val candidates = ArrayList<StoredSession>()
                for (row in page) {
                    if (row.id in rekeyed || row.id in routerIds || row.lineageIds.any { it in routerIds }) continue
                    val projected = isProjected(row)
                    val entry = ownedById[row.id] ?: if (projected) row.lineageIds.dropLast(1).firstNotNullOfOrNull { ownedById[it] } else null
                    if (entry == null) {
                        val inRegisteredLineage = projected && row.lineageIds.any { it in registeredIds }
                        if (adopting && !inRegisteredLineage && row.id !in registeredIds && !row.archived &&
                            row.createdSource == AppSources.CONVERSATION) candidates += row
                        continue
                    }
                    if (entry.storedSessionId in seen) continue
                    seen += entry.storedSessionId
                    val failuresBefore = judgeFailures
                    val ok = if (projected) {
                        directlyEligible(row) && judged(row.id)?.let { it.eligible && entry.storedSessionId in it.chain } == true
                    } else {
                        directlyEligible(row)
                    }
                    if (ok) {
                        confirmed[row.id] = (if (row.id == entry.storedSessionId) entry else entry.continuedAs(row.id)) to row
                        if (row.id != entry.storedSessionId) rekeys[entry.storedSessionId] = row.id
                    } else if (judgeFailures == failuresBefore) {
                        revoked += entry.storedSessionId
                    }
                }
                if (deferAdoption && !batch) {
                    deferred += candidates
                    candidates.clear()
                }
                val slots = (DestinationAllowlist.MAX_ENTRIES - active(all).size).coerceAtLeast(0)
                val chosen = ArrayList<StoredSession>()
                for (row in candidates) {
                    if (!DestinationAllowlist.isValidSessionId(row.id) || chosen.size >= slots) {
                        // Which ones get the free places depends on the order: the default order decides that. With no free place
                        // none is taken in, in any order.
                        if (batch && slots > 0 && DestinationAllowlist.isValidSessionId(row.id)) throw OrderDependentAdoption()
                        notAdopted++
                        continue
                    }
                    val projected = isProjected(row)
                    val ok = !projected || judged(row.id)?.let { it.eligible && (row.lineageRootId == null || it.chain.last() == row.lineageRootId) } == true
                    if (ok) chosen += row else notAdopted++
                }
                val taken = active(all).map { it.alias }.toMutableSet()
                val registeredAliases = taken.toSet()
                fun alone(row: StoredSession) = runCatching { uniqueAlias(aliasFromTitle(row.title), row.id, registeredAliases) }.getOrNull()
                val adopted = LinkedHashMap<String, OwnedSession>()
                for (row in chosen.sortedBy { it.id }) {
                    val alias = try {
                        uniqueAlias(aliasFromTitle(row.title), row.id, taken)
                    } catch (_: RecipientCreateException) {
                        if (batch && alone(row) != null) throw OrderDependentAdoption()
                        notAdopted++
                        continue
                    }
                    // An alias that another newly marked session's alias changed would depend on the order: the default order decides.
                    if (batch && alias != alone(row)) throw OrderDependentAdoption()
                    taken += alias
                    adopted[row.id] = OwnedSession(row.id, OwnedRole.CONVERSATION, TextSanitizer.clean(row.title).take(MAX_TITLE_CHARS).ifEmpty { alias },
                        alias, "", archived = false, createdAtMs = clock())
                }
                if (rekeys.isNotEmpty() || adopted.isNotEmpty()) {
                    withContext(io) {
                        registry.replaceAll { current ->
                            current.map { entry -> rekeys[entry.storedSessionId]?.let { entry.continuedAs(it) } ?: entry } + adopted.values
                        }
                    }
                    for ((old, continuation) in rekeys) onConversationRekeyed(old, continuation)
                }
                removed += revoked
                removed += rekeys.keys
                rekeyed += rekeys.keys
                seen += rekeys.values
                synchronized(ineligible) {
                    ineligible -= confirmed.keys
                    ineligible -= rekeys.keys
                    ineligible -= adopted.keys
                    ineligible += revoked
                }
                for (row in page) {
                    val pair = confirmed[row.id]
                    if (pair != null) sync(pair) else adopted[row.id]?.let { shown[row.id] = AppConversation(it, row) }
                }
            }
        }

        suspend fun verifyUnseen() {
            val targets = registry.all()
                .filter { it.role == OwnedRole.CONVERSATION && it.archived == archived && it.storedSessionId !in seen && it.storedSessionId !in rekeyed }
                .take(MAX_INDIVIDUAL)
            val verdicts = ArrayList<Pair<OwnedSession, Verdict>>()
            for (entry in targets) {
                yieldToCatalogue()
                val verdict = try {
                    judge(entry.storedSessionId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (auth: HermesAuthRequiredException) {
                    throw auth
                } catch (_: Exception) {
                    degraded = true
                    judgeFailures++
                    null
                } ?: continue
                verdicts += entry to verdict
            }
            if (verdicts.isEmpty()) return
            locked {
                val revoked = HashSet<String>()
                val individual = LinkedHashMap<String, Pair<OwnedSession, StoredSession>>()
                for ((entry, verdict) in verdicts) {
                    val current = registry.all().firstOrNull { it.role == OwnedRole.CONVERSATION && it.storedSessionId == entry.storedSessionId } ?: continue
                    val row = verdict.row
                    if (row == null || !verdict.eligible || row.archived != archived) removed += entry.storedSessionId
                    if (row == null) continue
                    if (!verdict.eligible) revoked += entry.storedSessionId
                    if (verdict.eligible && row.archived == archived && row.endReason != COMPRESSION) individual[row.id] = current to row
                }
                synchronized(ineligible) {
                    ineligible -= individual.keys
                    ineligible += revoked
                }
                for (pair in individual.values) sync(pair)
            }
        }
    }

    /** The stored rows of one of our conversations exactly as the server holds them (a voice request's row starts with its marker). */
    suspend fun history(storedSessionId: String, limit: Int = 50, offset: Int = 0): HistoryPage {
        verifyConversation(storedSessionId)
        return readWithRetries(ReadOp.HISTORY) { api.getMessages(storedSessionId, limit, offset) }
    }
    suspend fun reconciliationHistory(storedSessionId:String,limit:Int=50,offset:Int=0):HistoryPage {
        yieldToCatalogue()
        verifyConversation(storedSessionId)
        return readWithRetries(ReadOp.RECONCILIATION) { api.getReconciliationMessages(storedSessionId,limit,offset) }
    }

    /** See [HermesConversationPort.followSessionReplies]; only one of our own conversations can be followed. */
    suspend fun followSessionReplies(storedSessionId: String, onReply: suspend () -> Unit) {
        verifyConversation(storedSessionId)
        conversations.followSessionReplies(storedSessionId, onReply)
    }

    /**
     * The routing session this app registered for this account and profile, read as a conversation; null when none is registered (nothing is ensured or created to open it). The marker is
     * read fresh on every call: a registered id whose row is gone or no longer marked as this app's router is refused before its messages are asked for. Read only: no retag, no session
     * list change, and the ordinary [history] still refuses this id.
     */
    /** Registered active ID only. Does not create or migrate a router. */
    fun activeRoutingSessionId(): String? = registry.router()?.storedSessionId

    /** Raw routing frames, with the same source fence as the read-only conversation view. */
    suspend fun requireRoutingAlertSource(id: String) {
        val router = registry.router()?.takeIf { it.storedSessionId == id }
            ?: throw SessionNotOwnedException("routing session changed")
        val row = readWithRetries(ReadOp.DETAIL) { api.getSession(id) }
        if (row == null || row.id != id || !AppSources.accepts(row.createdSource, OwnedRole.ROUTER, router.locallyCreated, router.routerKind))
            throw SessionNotOwnedException("routing session ownership changed")
    }

    suspend fun routingAlertHistory(id: String, limit: Int, offset: Int, beforeCursor: String? = null): HistoryPage {
        requireRoutingAlertSource(id)
        val page = readWithRetries(ReadOp.HISTORY) {
            if (activeRoutingSessionId() != id) throw SessionNotOwnedException("routing session changed")
            api.getRoutingMessages(id, limit, offset, beforeCursor)
        }
        if (page.sessionId != id || activeRoutingSessionId() != id)
            throw SessionNotOwnedException("routing session changed")
        requireRoutingAlertSource(id)
        return page
    }

    suspend fun routerHistory(limit: Int = 50, offset: Int = 0): HistoryPage? {
        val router = registry.router() ?: return null
        val row = readWithRetries(ReadOp.DETAIL) { api.getSession(router.storedSessionId) }
        if (row == null || row.id != router.storedSessionId || !AppSources.accepts(row.createdSource, OwnedRole.ROUTER, router.locallyCreated, router.routerKind)) {
            throw SessionNotOwnedException("session is not the app's routing session (created_source)")
        }
        val page = readWithRetries(ReadOp.HISTORY) { api.getMessages(router.storedSessionId, limit, offset) }
        if (page.sessionId != router.storedSessionId) throw SessionNotOwnedException("session is not the app's routing session")
        return page.copy(messages = page.messages.map { it.copy(text = RoutingContract.displayText(it.role, it.text)) })
    }

    /** Archives, or unarchives when the alias is still free and there is room; a clash is refused. */
    suspend fun setArchived(storedSessionId: String, archived: Boolean): OwnedSession = lock.withLock {
        verifyConversation(storedSessionId)
        if (!archived) {
            requireAliasFree(registry.find(storedSessionId)!!.alias, exceptSessionId = storedSessionId)
            if (registry.find(storedSessionId)!!.archived) requireRoom()
        }
        api.setArchived(storedSessionId, archived)
        withContext(io) { registry.update(storedSessionId) { it.copy(archived = archived) } }
    }

    suspend fun updateDestination(storedSessionId: String, alias: String, description: String): OwnedSession = lock.withLock {
        val owned = registry.find(storedSessionId)?.takeIf { it.role == OwnedRole.CONVERSATION }
            ?: throw SessionNotOwnedException("session was not created by this app")
        val cleanAlias = requireNotNull(DestinationAllowlist.normalizeAlias(alias)) { "invalid alias" }
        requireAliasFree(cleanAlias, exceptSessionId = storedSessionId)
        val cleanDescription = DestinationAllowlist.cleanDescription(description)
        require(cleanDescription.length <= DestinationAllowlist.MAX_DESCRIPTION_CHARS) { "description is too long" }
        withContext(io) { registry.update(owned.storedSessionId) { it.copy(alias = cleanAlias, description = cleanDescription) } }
    }

    /** Text chat (optionally with attachments) into one of our conversations. */
    suspend fun sendMessage(storedSessionId: String, text: String, attachments: List<OutgoingAttachment> = emptyList()): SubmittedTurn {
        require(text.isNotBlank() || attachments.isNotEmpty()) { "message is empty" }
        com.rumi.hermesvoice.core.diag.diagMark(com.rumi.hermesvoice.core.diag.DiagStage.VERIFY)
        verifyConversation(storedSessionId)
        return conversations.submit(storedSessionId, text.trim(), attachments)
    }

    /** A Live delegation uses the same destination checks as other voice work. */
    suspend fun sendLive(storedSessionId: String, text: String, context: String): SubmittedTurn {
        require(text.isNotBlank())
        val selected = coroutineContext[LiveSubmitAuthority]?.exactStoredSessionId
        if (selected != null && selected != storedSessionId)
            throw SessionNotOwnedException("the selected conversation changed; nothing was sent")
        deliverableConversation(storedSessionId, exact = selected != null)
        val message = if (selected != null) text else com.rumi.hermesvoice.core.voice.VoiceTurnPrompt.compose(text)
        return conversations.submitLive(storedSessionId, message, context.takeLast(6000))
    }

    /** The voice router's allowlist: our unarchived conversations (possibly none: the router may then ask for one); no router for a routing-off turn. */
    fun allowlist(routingStoredSessionId: String?): DestinationAllowlist = DestinationAllowlist.create(
        active().filter { synchronized(ineligible) { it.storedSessionId !in ineligible } }.map { DestinationEntry(it.alias, it.storedSessionId, it.description.ifBlank { TextSanitizer.clean(it.title) }) },
        routingStoredSessionId,
    )

    /**
     * [allowlist] after a look at the server's markers: a marker taken off drops the destination, so a voice turn never routes by a
     * stale local registration. Nothing is adopted here (that is the refresh's job, so a session created for a pending voice turn is
     * never claimed early). If the look fails the last known classification is used, and every submission is still checked against
     * the server.
     */
    suspend fun synchronizedAllowlist(routingStoredSessionId: String?): DestinationAllowlist {
        try {
            listConversations(archived = false, adoptMarked = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        return allowlist(routingStoredSessionId)
    }

    /**
     * A conversation port that only ever submits to sessions this app owns (the router included),
     * verified the same way as text chat, and never to an archived conversation or a retired
     * routing session. The voice orchestrator uses this, never the raw port.
     */
    fun guardedPort(): HermesConversationPort = object : HermesConversationPort {
        override suspend fun create(source: String, title: String, seedInstruction: String, hidden: Boolean) =
            throw UnsupportedOperationException("create sessions through AppSessionRepository")

        override suspend fun submit(storedSessionId: String, text: String, attachments: List<OutgoingAttachment>): SubmittedTurn {
            com.rumi.hermesvoice.core.diag.diagMark(com.rumi.hermesvoice.core.diag.DiagStage.VERIFY)
            val owned = registry.find(storedSessionId) ?: throw SessionNotOwnedException("session was not created by this app")
            if (owned.role == OwnedRole.ROUTER) {
                if (owned.retired) throw SessionNotOwnedException("that routing session is no longer used")
                val repair = verifyRouterSource(owned)
                val proof = com.rumi.hermesvoice.core.net.LegacyRoutingProof(
                    verify = { complete -> legacyRoutingReply(storedSessionId, text, complete) })
                val turn = withContext(if (repair == null) proof else proof + repair) { conversations.submit(storedSessionId, text, attachments) }
                turn.acceptance?.admissionId?.takeIf(String::isNotEmpty)?.let { admission ->
                    rememberRoutingAdmission(storedSessionId, admission)
                }
                return object : SubmittedTurn by turn {
                    override suspend fun collect(timeoutMs: Long, onEvent: suspend (com.rumi.hermesvoice.core.voice.RecipientEvent) -> Unit) {
                        turn.collect(timeoutMs) { event ->
                            if (event is com.rumi.hermesvoice.core.voice.RecipientEvent.Complete)
                                rememberRoutingCompletion(storedSessionId, turn.acceptance?.admissionId.orEmpty(), event)
                            onEvent(event)
                        }
                    }
                }
            } else {
                if (owned.archived) throw SessionNotOwnedException("the conversation '${owned.alias}' was archived; nothing was sent")
                verifyConversation(storedSessionId)
            }
            return conversations.submit(storedSessionId, text, attachments)
        }

        override suspend fun reattach(storedSessionId: String, acceptance: com.rumi.hermesvoice.core.net.TurnAcceptance): SubmittedTurn {
            val owned = registry.find(storedSessionId) ?: throw SessionNotOwnedException("session was not created by this app")
            if (owned.role != OwnedRole.CONVERSATION || owned.retired || owned.archived) {
                throw SessionNotOwnedException("the conversation '${owned.alias}' is archived or no longer used by this app")
            }
            // Acceptance is not permanent eligibility: use the same created_source/lineage check as a new conversation send.
            verifyConversation(storedSessionId)
            return conversations.reattach(storedSessionId, acceptance)
        }
    }

    // The canonical collector filters the admission before emitting Complete. Legacy
    // collectors keep their original streaming behavior unless a durable row identifies
    // a foreign terminal preceding our actual prompt.
    private suspend fun legacyRoutingReply(id: String, prompt: String,
                                           complete: com.rumi.hermesvoice.core.voice.RecipientEvent.Complete): Boolean {
        if (complete.finalRowId == null && complete.messageUid.isBlank()) return true
        return try {
            kotlinx.coroutines.withTimeoutOrNull(2_000) {
                val rows = routingAlertHistory(id, 100, 0).messages.sortedBy { it.rowId }
                val candidate = rows.singleOrNull { row ->
                    row.final && row.rawKnown && (complete.finalRowId == null || row.rowId == complete.finalRowId) &&
                        (complete.messageUid.isBlank() || row.messageUid == complete.messageUid)
                } ?: return@withTimeoutOrNull true
                val boundary = rows.lastOrNull { it.rowId < candidate.rowId && it.role == "user" && !it.queuedPrompt }
                val subsequentOwn = rows.any { it.rowId > candidate.rowId && it.role == "user" &&
                    it.rawKnown && !it.queuedPrompt && it.text == prompt.trim() }
                !(subsequentOwn && boundary != null && boundary.rawKnown && !boundary.hidden &&
                    !boundary.routingOwnPrompt)
            } ?: true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { true }
    }

    private val routingReceiptLock = Any()
    // Load once when constructing the repository. The routing collector publishes purely
    // in memory; a single IO writer coalesces changes and retries the latest snapshot.
    private var routingReceiptCache: List<JSONObject> = runCatching {
        val array = JSONArray(registry.store.getString("routing_receipts_v1") ?: "[]")
        (0 until array.length()).mapNotNull(array::optJSONObject)
    }.getOrDefault(emptyList())
    private var routingReceiptWriterRunning = false

    private fun saveRoutingReceipts(records: List<JSONObject>) {
        routingReceiptCache = records.takeLast(256)
        if (routingReceiptWriterRunning) return
        routingReceiptWriterRunning = true
        CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                val snapshot = synchronized(routingReceiptLock) { routingReceiptCache }
                val ok = runCatching {
                    registry.store.commitString("routing_receipts_v1", JSONArray(snapshot).toString())
                }.getOrDefault(false)
                synchronized(routingReceiptLock) {
                    if (ok && snapshot === routingReceiptCache) {
                        routingReceiptWriterRunning = false
                        return@launch
                    }
                }
                if (!ok) delay(2_000)
            }
        }
    }

    private fun rememberRoutingAdmission(id: String, admission: String) {
        synchronized(routingReceiptLock) {
            val records = routingReceiptCache
            if (records.none { it.optString("router") == id && it.optString("admission") == admission }) {
                saveRoutingReceipts(records + JSONObject().put("router", id).put("admission", admission).put("row", -1))
            }
        }
    }

    private fun rememberRoutingCompletion(id: String, admission: String, event: com.rumi.hermesvoice.core.voice.RecipientEvent.Complete) {
        // A rowless legacy terminal cannot establish persisted ownership by body equality.
        if (admission.isBlank() || (event.finalRowId == null && event.messageUid.isBlank())) return
        synchronized(routingReceiptLock) {
            val record = JSONObject().put("router", id).put("admission", admission)
                .put("row", event.finalRowId ?: -1).put("uid", event.messageUid).put("exact", true)
                .put("successful", event.status == "complete" && event.finalRowId != null)
            val records = routingReceiptCache.filterNot {
                admission.isNotEmpty() && it.optString("router") == id && it.optString("admission") == admission
            }
            saveRoutingReceipts(records + record)
        }
    }

    suspend fun routingFinality(id: String, rows: List<com.rumi.hermesvoice.core.net.HistoryMessage>, resolveAttribution: Boolean = false): List<com.rumi.hermesvoice.core.net.HistoryMessage> {
        if (!resolveAttribution && rows.none { it.role == "assistant" && !it.hasToolCalls && it.finishReason != "stop" && !it.terminalStep && it.text.isNotBlank() }) return rows
        requireRoutingAlertSource(id)
        val receipts = try {
            kotlinx.coroutines.withTimeoutOrNull(5_000) { conversations.routingFinalReceipts(id) }.orEmpty()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { emptyMap() }
        requireRoutingAlertSource(id)
        val own = synchronized(routingReceiptLock) {
            routingReceiptCache.filter { it.optString("router") == id && it.optBoolean("successful") }
                .map { it.optLong("row", -1) }.toSet()
        }
        return rows.map { row ->
            if (row.rowId in receipts || row.rowId in own) row.copy(persistedFinal = true, completedUserRowId = receipts[row.rowId]) else row
        }
    }

    fun ownRoutingRows(id: String, rows: List<com.rumi.hermesvoice.core.net.HistoryMessage>): Set<Long> =
        synchronized(routingReceiptLock) {
            // The old cache could promote a body digest into a row address. Only
            // a canonical terminal receipt recorded with exact provenance (or a
            // canonical UID from the old format) authorizes suppression.
            val receipts = routingReceiptCache.filter {
                it.optString("router") == id && it.optString("admission").isNotBlank() &&
                    (it.optBoolean("exact") || it.optString("uid").isNotBlank())
            }
            rows.filter { row ->
                row.role == "assistant" && receipts.any { receipt ->
                    receipt.optLong("row", -1) == row.rowId ||
                        (row.messageUid.isNotBlank() && receipt.optString("uid") == row.messageUid)
                }
            }.mapTo(HashSet()) { it.rowId }
        }

    private suspend fun verifyConversation(storedSessionId: String) {
        val owned = registry.find(storedSessionId)
        if (owned == null || owned.role != OwnedRole.CONVERSATION) {
            throw SessionNotOwnedException("session was not created by this app")
        }
        val verdict = judge(storedSessionId)
        if (verdict.row == null) throw SessionNotOwnedException("session no longer exists on the dashboard")
        markEligibility(storedSessionId, verdict.eligible)
        if (!verdict.eligible) throw SessionNotOwnedException(NOT_MARKED)
        verdict.row?.let { onConversationVerified(storedSessionId,it.lastActive) }
    }

    private fun markEligibility(storedSessionId: String, eligible: Boolean) {
        synchronized(ineligible) { if (eligible) ineligible -= storedSessionId else ineligible += storedSessionId }
    }

    private suspend fun verifyRouterSource(router: OwnedSession): RouterTitleRepair? {
        val storedSessionId = router.storedSessionId
        val key = "${AppSources.ROUTER}|$storedSessionId"
        if (synchronized(verifiedSources) { key in verifiedSources }) return null
        val row = api.getSession(storedSessionId) ?: throw SessionNotOwnedException("session no longer exists on the dashboard")
        if (row.id != storedSessionId || !AppSources.accepts(row.createdSource, OwnedRole.ROUTER, router.locallyCreated, router.routerKind)) {
            throw SessionNotOwnedException("session is not the app's routing session (created_source)")
        }
        synchronized(verifiedSources) { verifiedSources += key }
        if (router.routerKind != RouterKind.GUI || routerTitleNumber(row.title) != null) return null
        return RouterTitleRepair { runtimeId, rename ->
            bestEffortTitle(750) {
                lock.withLock {
                    // Serialize with replacement and recheck after the read and resume.
                    if (runtimeId != storedSessionId && registry.find(runtimeId) != null) return@withLock false
                    if (registry.router() != router || !titleRepairs.add(storedSessionId)) return@withLock false
                    rename()
                    true
                }
            }
        }
    }

    private class Verdict(val row: StoredSession?, val chain: List<String>, val eligible: Boolean)

    /**
     * Reads the session and decides whether it is marked for this app. The authority is `created_source` of the session itself, or,
     * when it is the tip of a compression, of the root of its compression lineage, walked through the server's own compression
     * edge (parent ended with end_reason compression and the child started at or after it). A parent that is not such an edge,
     * a missing parent, a cycle or too long a chain is never followed. A missing, blank or different created_source (the routing
     * marker included) is never eligible. A shared canonical label requires locally created custody for the row or its verified lineage.
     */
    private suspend fun judge(storedSessionId: String, cancellableRead: Boolean = false): Verdict {
        suspend fun detail(id: String) = readWithRetries(ReadOp.DETAIL) {
            if (cancellableRead) api.getSessionCancellable(id) else api.getSession(id)
        }
        val row = detail(storedSessionId) ?: return Verdict(null, emptyList(), false)
        if (row.id != storedSessionId) return Verdict(row, emptyList(), false)
        val chain = arrayListOf(storedSessionId)
        var root = row
        while (true) {
            val parentId = root.parentSessionId ?: break
            if (parentId in chain || chain.size > MAX_LINEAGE_HOPS) return Verdict(row, chain, false)
            val parent = detail(parentId)
            if (parent == null || parent.id != parentId || !isCompressionEdge(parent, root)) break
            chain += parentId
            root = parent
        }
        return Verdict(row, chain, directlyEligible(root, chain))
    }

    private fun isCompressionEdge(parent: StoredSession, child: StoredSession): Boolean {
        val ended = parent.endedAt ?: return false
        return parent.endReason == COMPRESSION && child.startedAt >= ended
    }

    private fun directlyEligible(row: StoredSession, lineage: List<String> = row.lineageIds): Boolean =
        AppSources.accepts(row.createdSource, OwnedRole.CONVERSATION,
            locallyCreated = row.createdSource == AppSources.CANONICAL_CONVERSATION &&
                registry.all().any { entry ->
                    entry.role == OwnedRole.CONVERSATION && entry.locallyCreated &&
                        (entry.storedSessionId == row.id || entry.storedSessionId in lineage || row.id in entry.formerIds)
                })

    private fun aliasFromTitle(title: String): String =
        TextSanitizer.clean(title).lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_-]+"), "-").trim('-', '_').take(32).trim('-', '_').ifEmpty { "session" }

    private fun aliasTaken(alias: String, exceptSessionId: String?): Boolean =
        active().any { it.alias == alias && it.storedSessionId != exceptSessionId }

    private fun requireAliasFree(alias: String, exceptSessionId: String?) =
        require(!aliasTaken(alias, exceptSessionId)) { "alias '$alias' is already used by another conversation" }

    private fun requireRoom() = require(active().size < DestinationAllowlist.MAX_ENTRIES) {
        "there are already ${DestinationAllowlist.MAX_ENTRIES} conversations; archive one first"
    }

    companion object {
        const val PAGE_SIZE = 100
        const val MAX_TITLE_CHARS = 80
        const val MAX_LINEAGE_HOPS = 64
        const val MAX_INDIVIDUAL = 200
        private const val COMPRESSION = "compression"
        const val NOT_MARKED = "session is not marked as this app's (created_source); nothing was sent"

        private val titleRepairs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private const val FIRST_ROUTER = "router_first_v1"
        private const val STOPPED = "refused"
        /** Set (to the contract version) before an old routing session is replaced; see [ensureRoutingSession]. */
        const val KEY_ROUTER_MIGRATION = "router_migration_started"
    }
}
