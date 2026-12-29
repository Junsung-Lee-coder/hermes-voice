package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.auth.*
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.sessions.*
import com.rumi.hermesvoice.core.settings.*
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.*

import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject

/**
 * Test double of the Hermes dashboard surfaces this package uses, shaped after the installed
 * Hermes source: hermes_cli/dashboard_auth/routes.py (native token/refresh, ws-ticket),
 * hermes_cli/web_routers/audio.py (transcribe/speak), web_server_chat._ws_auth_reason (ticket
 * subprotocol) and tui_gateway (JSON-RPC frames, `event` notifications, session.resume,
 * prompt.submit → message.start / message.delta / message.interim / message.complete).
 * It is not Hermes; it proves this client's side of those contracts.
 */
class FakeHermesDashboard : AutoCloseable {
    val server = MockWebServer()
    // Request logs are read by tests while HTTP and gateway callbacks append.
    // Copy-on-write lists give those readers stable snapshot iterators.
    val timeline: MutableList<String> = CopyOnWriteArrayList()
    val prompts: MutableList<Pair<String, String>> = CopyOnWriteArrayList()

    /**
     * Every prompt exactly as the model would see it (stored id → text). [prompts] holds the same turns with a leading
     * voice marker ([VOICE_MARK]) taken off, so inherited assertions on the user's words stay exact; the marker itself
     * is asserted through this list.
     */
    val rawPrompts: MutableList<Pair<String, String>> = CopyOnWriteArrayList()
    /** Optional sender label on the stored user row only, as in a shared thread. */
    @Volatile var storedPromptPrefix = ""
    val wsProtocolHeaders: MutableList<String> = CopyOnWriteArrayList()
    val wsPaths: MutableList<String> = CopyOnWriteArrayList()

    @Volatile var accessToken = "AT-1"
    @Volatile var refreshToken = "RT-1"
    @Volatile var transcript = "move my 2pm meeting to 3"

    /** How long transcription takes (a slow speech-to-text: the gap before a request's acknowledgement). */
    /** How long `/api/audio/speak` takes to answer (a long synthesis). */
    @Volatile var speakDelayMs = 0L

    /** Every `/api/audio/speak` request received so far, counted on arrival (before its [speakDelayMs]). */
    val speakRequests = java.util.concurrent.atomic.AtomicInteger()

    /** `/api/audio/speak` body progress: each [speakThrottleBytes] bytes of the response body arrive [speakThrottleMs] apart (0: all at once). */
    @Volatile var speakThrottleBytes = 0L
    @Volatile var speakThrottleMs = 0L

    /** `/api/audio/speak` cuts the connection after a part of its body (a true disconnect). */
    @Volatile var speakDisconnectMidBody = false
    @Volatile var speakPadding = 0
    @Volatile var transcribeDelayMs = 0L

    /** HTTP status and `detail` `/api/audio/transcribe` answers with, one per request, before it answers normally again (an empty queue: normal). */
    val transcribeStatuses = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, String>>()

    /** The WAV bytes of the latest /api/audio/transcribe request (what the Phone really uploaded). */
    @Volatile var lastTranscribedWav: ByteArray? = null
    @Volatile var rejectAccessTokens: Set<String> = emptySet()
    @Volatile var refreshAccepted = true
    @Volatile var beforeAsyncReply: (() -> Unit)? = null
    /** Synthetic wire fault after the fixture has recorded a prompt effect. Null preserves all legacy behavior. */
    @Volatile var submitReplyFault: ((JSONObject) -> Unit)? = null
    @Volatile var submitStatus: (String) -> String = { "streaming" }
    @Volatile var resumeQueued = false
    /** Test-only barrier before the session.resume response, with no production-side admission replacement. */
    @Volatile var beforeResumeReply: ((JSONObject) -> Unit)? = null
    /** Test-only barrier after the real replay/ordinal snapshot is built, before its response. */
    @Volatile var beforeEventsReply: ((String) -> Unit)? = null

    /** Legacy row markers exercise earlier installs in most tests. */
    var canonicalCreatedSources = false

    /** How `session.create` behaves for given params: "ok", "rpc_error", "wrong_source" or "drop_after_create". */
    @Volatile var createBehavior: (JSONObject) -> String = { "ok" }

    /**
     * How the turn of a `prompt.submit` to stored session [String] runs, after tui_gateway's real
     * orderings (methods_prompt / prompt_turn / session_auto_continue):
     * - "start_first": message.start before the submit reply (the run thread wins the race);
     * - "start_after_reply": the reply first, then message.start (the agent was still building);
     * - "double_start": a queued follow-up's two message.start frames (_dispatch_followup_turn);
     * - "error_before_start": a bare `error` and no message.start (_admit_prompt_turn refusal,
     *   or "Turn cancelled before the agent was ready");
     * - "init_failed": message.complete status=error and no message.start (_emit_terminal_turn_error);
     * - "session_limit": prompt.submit answers JSON-RPC error 4090 (the active session cap);
     * - "not_owned": prompt.submit answers 4090 with data.reason SESSION_NOT_OWNED (another process holds the session).
     * - "hold": message.start, then nothing until [finishHeldTurn] (the server keeps running the turn; its events are stamped and ringed).
     */
    @Volatile var turnBehavior: (String) -> String = { "start_first" }

    /** Close the socket right after answering `session.create` (the next call reconnects). */
    @Volatile var dropAfterCreateReply = false

    /** tui_gateway event_replay: `replay_epoch` (gateway.ready and session.events.since) changes when the server process restarts. */
    @Volatile var replayEpoch = "e1"
    /** The gateway refuses every new connection: a reader cannot recover until this is cleared. */
    @Volatile var refuseGatewayUpgrades = false

    /** Events one runtime session keeps for `session.events.since`; older ones are evicted (and `truncated` is then reported). */
    @Volatile var ringCapacity = 512

    private val ringLock = Any()
    private val seqs = HashMap<String, Long>()
    private val rings = HashMap<String, ArrayList<JSONObject>>()
    private val evictedThrough = HashMap<String, Long>()
    private val gatewaySockets: MutableSet<WebSocket> = Collections.synchronizedSet(LinkedHashSet())

    /** A turn the server has started but not finished ("hold" behavior): [finishHeldTurn] runs its scripted events later. */
    class HeldTurn(val runtime: String, val events: List<Pair<String, JSONObject?>>)

    val heldTurns: MutableMap<String, HeldTurn> = Collections.synchronizedMap(HashMap())
    /** A further turn on a session whose turn is held runs after it, in order, as the gateway's FIFO does. */
    private val heldNext: MutableMap<String, ArrayDeque<HeldTurn>> = Collections.synchronizedMap(HashMap())

    /** The server drops every open gateway connection (the sessions and their ring stay). */
    fun dropGateway() {
        val open = synchronized(gatewaySockets) { gatewaySockets.toList().also { gatewaySockets.clear() } }
        open.forEach { it.close(1011, "dropped by fixture") }
    }

    /** Waits for the held turn: a submit is answered just before its turn is registered here, so a test can ask first. */
    private fun takeHeldTurn(stored: String): HeldTurn {
        val end = System.nanoTime() + 10_000_000_000L
        while (!heldTurns.containsKey(stored) && System.nanoTime() < end) Thread.sleep(5)
        return heldTurns.remove(stored) ?: error("no held turn for $stored")
    }

    /** The held turn of [stored] finishes: its events are stamped and ringed, and sent to the socket the session last used (a dead one loses them). */
    fun finishHeldTurn(stored: String, finalUid: String? = null, finalTimestamp: Double? = null) {
        val held = takeHeldTurn(stored)
        val next = synchronized(heldNext) { heldNext[stored]?.removeFirstOrNull()?.also { heldTurns[stored] = it } }
        held.events.forEach { (type, payload) ->
            if (type == "message.complete") addMessage(stored, "assistant", payload!!.optString("text"), finalUid = finalUid, timestamp = finalTimestamp)
            val frame = event(type, held.runtime, payload)
            sessionSockets[stored]?.first?.send(frame)
        }
        // The queued turn begins only now, as the gateway's FIFO has it.
        if (next != null) sessionSockets[stored]?.first?.send(event("message.start", next.runtime, null))
    }

    /** The canonical row has already been committed independently; emit only this held turn's wire events. */
    fun finishHeldTurnWithoutCommit(stored: String) {
        val held = takeHeldTurn(stored)
        held.events.forEach { (type, payload) -> sessionSockets[stored]?.first?.send(event(type, held.runtime, payload)) }
    }

    /** The ring of [runtime] no longer holds its older events (eviction): every watermark below the latest is now truncated. */
    fun evictRing(runtime: String) = synchronized(ringLock) {
        evictedThrough[runtime] = seqs[runtime] ?: 0L
        rings[runtime]?.clear()
    }

    private fun stamp(sid: String, params: JSONObject) = synchronized(ringLock) {
        val seq = (seqs[sid] ?: 0L) + 1
        seqs[sid] = seq
        params.put("seq", seq)
        val ring = rings.getOrPut(sid) { ArrayList() }
        ring += JSONObject(params.toString())
        while (ring.size > ringCapacity) evictedThrough[sid] = ring.removeAt(0).getLong("seq")
    }

    /**
     * A session's runtime model/provider/reasoning (tui_gateway session record + model_config). A
     * create's `model`/`provider`/`reasoning_effort` are per-session overrides; otherwise the profile default.
     */
    data class Runtime(val model: String, val provider: String, val effort: String)

    val profileDefault = Runtime("profile-default-model", "profile-default-provider", "")
    val runtimes: MutableMap<String, Runtime> = Collections.synchronizedMap(HashMap())

    /**
     * The real cold/lazy states of tui_gateway for a stored session (null: the legacy fixture, always built).
     * N >= 0: the first `session.resume` is a cold resume (_resume_cold: build scheduled, `_lazy_resume_info`
     * = {model: stored, provider: stored, lazy: true}); the next N resumes still find no agent
     * (`_fallback_session_info` = {model: the profile default, lazy: true}, no provider); then the agent is
     * built FROM THE STORED RUNTIME (_deferred_build_agent_kwargs prefers resume_runtime_overrides) and resume
     * reports `_session_info` (model, provider, reasoning_effort, running). N < 0: the build never finishes.
     * A `config.set` with an explicit provider while there is no agent only pins the override in memory
     * (methods_config_set._set_model does not wait), and the build that follows ignores it.
     */
    @Volatile var coldResumesBeforeBuild: (String) -> Int? = { null }
    private val coldLive: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val coldPolls: MutableMap<String, Int> = Collections.synchronizedMap(HashMap())
    private val builtAgents: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** Model switches that arrived while the session had no agent (pinned in memory only, as in the source). */
    val switchesWithoutAgent: MutableList<String> = CopyOnWriteArrayList()

    /**
     * B35-R1, a FAILED build (SOURCE-MODELLED, not observed live): how many deferred builds of a stored session fail.
     * server._start_agent_build's `_build` except-branch sets agent_error, `finally` sets agent_ready, and the agent
     * stays None, so every later live resume reports the lazy `_fallback_session_info` with status "idle"
     * (_session_live_status: ready is set), never "starting" again, and nothing rebuilds it except config.set's
     * failed-init path (methods_config_set._set_model:119-141 -> model_switch._restart_completed_failed_agent_build):
     * the switch's model and provider are merged into the stored runtime overrides while the effort stays the STORED
     * one (only model_override and provider_override are merged; the deferred build prefers resume_runtime_overrides),
     * the rebuild is awaited (_cfgset_await_agent, <= 30 s, here [rebuildDelayMs]) and the answer is the switch
     * envelope, or JSON-RPC 5032 with the build error when it fails again. Used with [coldResumesBeforeBuild] >= 0.
     */
    @Volatile var buildFailures: (String) -> Int = { 0 }
    @Volatile var rebuildDelayMs = 0L
    private val failedAgents: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val buildsFailed: MutableMap<String, Int> = Collections.synchronizedMap(HashMap())

    /** Stored sessions whose failed build config.set restarted (each entry is one restart). */
    val rebuilds: MutableList<String> = CopyOnWriteArrayList()

    /** The live resume's `status` for a stored session (null: omitted), from what the source would report. */
    @Volatile var resumeStatus: (String, String) -> String? = { _, status -> status }

    /**
     * The failed record's agent gets built by something outside this app (another client's prompt.submit rebuilds a failed
     * build, methods_prompt.py:652, or the gateway reloads it): from now on a resume reports it built from the stored runtime.
     */
    fun builtElsewhere(stored: String) {
        failedAgents -= stored
        builtAgents += stored
    }

    /** A record already live in the gateway whose earlier build failed (another request or client resumed it before). */
    fun failedLiveBuild(stored: String) {
        coldLive += stored
        failedAgents += stored
        buildsFailed.merge(stored, 1, Int::plus)
    }

    /** The session's agent is built (or the session follows the legacy always-built fixture). */
    fun agentBuilt(stored: String): Boolean = stored !in failedAgents && (coldResumesBeforeBuild(stored) == null || stored in builtAgents)

    /** A create's per-session model override is ignored and not reported back (an older gateway). */
    @Volatile var ignoreCreateOverrides = false

    /**
     * What `config.set` with key "model" does: "ok", "error" (switch failed), "confirm" (selection guard),
     * "deferred", "wrong_model" / "wrong_effort" (applied something else), or "drop": the fixture closes the
     * WebSocket with a close frame (1011) instead of answering: a graceful close the client sees at once, not a
     * TCP reset or a silent half-open connection.
     */
    @Volatile var modelSwitchBehavior: (String) -> String = { "ok" }

    /** The error text of a refused switch ("error"); the app must never show or log it. */
    @Volatile var modelSwitchErrorText: (String) -> String = { model -> "Model switch to $model failed (provider not authenticated)" }

    /** Anything that would have written the profile's config.yaml (a global switch, a sessionless reasoning set). */
    val globalConfigWrites: MutableList<String> = CopyOnWriteArrayList()

    /** The runtime each submitted turn ran on (stored id → model/provider/effort at that moment). */
    val turnModels: MutableList<Pair<String, Runtime>> = CopyOnWriteArrayList()

    /** Stored sessions (the dashboard's state.db rows): id → row fields, plus their transcript. */
    class Row(val id: String, var source: String, var title: String, var archived: Boolean, val hidden: Boolean) {
        var revision = 0L
        val messages: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())

        /** sessions.created_source: stamped with the source when the row is created and kept when `source` changes; null is an unstamped row. */
        var createdSource: String? = source
        var toolsets: List<String>? = null
        var parentId: String? = null
        var endReason: String? = null
        var endedAt: Double? = null
        var startedAt: Double = 1_700_000_000.0
        /** sessions.pinned: the list back-fills every pinned row a page window missed (see the list route). */
        var pinned: Boolean = false
    }
    // Fixture scripts use app role names. Server provenance is stored separately in createdSource.
    /** Live routing prompts go to the routing agent's stand-in: they are not work, so [prompts] and [rawPrompts] do not hold them, and per-session turn behaviors do not apply. */
    val liveRouterPrompts: MutableList<Pair<String, String>> = CopyOnWriteArrayList()
    @Volatile var liveRouter: (String) -> String = SyntheticRouter::live
    @Volatile var liveRouterStatus: String = "complete"
    /** "hold": the routing turn starts and waits for [finishHeldTurn]; "session_limit": refused. */
    @Volatile var liveRouterBehavior: String = "start_first"
    /** An old fixture's routing decision without a request carries the transcript. Off: the reply is sent exactly as scripted. */
    @Volatile var routerRepliesFillRequest = true
    private fun isLiveRouting(prompt: String) = prompt.startsWith("[Hermes Voice live routing request")
    private fun turnEvents(stored: String, rawPrompt: String, prompt: String): List<Pair<String, JSONObject?>> {
        if (isLiveRouting(rawPrompt)) return listOf(complete(liveRouter(rawPrompt), liveRouterStatus))
        val events = scripts.getValue(stored)(prompt)
        if (!routerRepliesFillRequest || rows[stored]?.hidden != true) return events
        return events.map { (type, payload) ->
            if (type == "message.complete" && payload != null) type to JSONObject(payload.toString()).put("text", SyntheticRouter.routedReply(payload.optString("text"), rawPrompt)) else type to payload
        }
    }

    val sourceScripts = HashMap<String, (String) -> List<Pair<String, JSONObject?>>>()
    val rows: MutableMap<String, Row> = Collections.synchronizedMap(LinkedHashMap())
    val rpcLog: MutableList<JSONObject> = CopyOnWriteArrayList()
    val restLog: MutableList<String> = CopyOnWriteArrayList()
    private val createCounter = AtomicInteger()
    private val receipts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Per runtime id: images queued by image.attach_bytes, consumed by the next prompt.submit. */
    val queuedImages = HashMap<String, MutableList<String>>()
    val notOwnedRefusals: MutableList<String> = CopyOnWriteArrayList()
    val consumedImages: MutableList<Pair<String, List<String>>> = CopyOnWriteArrayList()
    val stagedFiles: MutableList<Pair<String, ByteArray>> = CopyOnWriteArrayList()
    @Volatile var failFileAttach = false

    /**
     * A session that already exists on the dashboard (made by an earlier app build, e.g. a routing
     * session from before the router-only model): its row, its script and the profile-default runtime.
     */
    fun addStoredSession(source: String, title: String, hidden: Boolean, script: (String) -> List<Pair<String, JSONObject?>>): String {
        val stored = "s${createCounter.incrementAndGet()}"
        rows[stored] = Row(stored, source, title, false, hidden)
        scripts[stored] = script
        runtimes[stored] = profileDefault
        return stored
    }

    /** Adds a row created elsewhere (another client or source) that the app must never touch. */
    fun addForeignRow(id: String, source: String, archived: Boolean = false, title: String = "foreign $id") {
        rows[id] = Row(id, source, title, archived, hidden = false)
        scripts[id] = { listOf(complete("foreign reply")) }
    }

    /** Someone (an operator, or the server stamping a row) set `sessions.created_source`; null leaves it unstamped. */
    fun setCreatedSource(id: String, value: String?) { rows.getValue(id).createdSource = value }

    /** An older server without the created_source column: list and detail rows do not carry the field at all. */
    @Volatile var omitCreatedSource = false

    /** `GET /api/sessions` takes this long to answer (0: at once). */
    @Volatile var listDelayMs = 0L

    /** `GET /api/sessions` answers 503 from this offset on (-1: never). */
    @Volatile var failListFromOffset = -1

    /** Called with the offset and the archived filter of every `GET /api/sessions`, before the page is built (a test latches the page or changes the rows here). */
    @Volatile var listPageHook: ((Int, String) -> Unit)? = null

    /** Called first for every sessions read with a fixed label: "list:" plus its order ("recent" when none is asked), "detail",
     * "messages" or "reconciliation". A test can serve them one at a time here, as a dashboard that answers one read at a time does. */
    @Volatile var sessionsReadHook: ((String) -> Unit)? = null

    /** Called with the session id and the requested archived flag of every `PATCH /api/sessions/{id}`, before it is answered (a test latches the request here). */
    @Volatile var archiveHook: ((String, Boolean) -> Unit)? = null

    /** UI reader faults. Independent reconciliation has its own hook so it cannot consume a UI-only latch. */
    @Volatile var messagesHook: ((String, Int, Int) -> Int)? = null
    @Volatile var reconciliationMessagesHook: ((String, Int, Int) -> Int)? = null
    /** Exact metadata request boundary, before taking the session row snapshot. */
    @Volatile var sessionDetailHook: ((String) -> Unit)? = null

    /** Maps the requested history offset to the offset that is actually served (a mis-serving server); null serves what was asked. */
    @Volatile var messagesOffsetOverride: ((String, Int) -> Int)? = null

    /** Called with the session id and requested offset of every `GET /api/sessions/{id}/messages` AFTER its page was read, before the answer is sent (a test latches a stale answer here). */
    @Volatile var messagesServedHook: ((String, Int) -> Unit)? = null

    /** `PATCH /api/sessions/{id}` answers with this status instead of applying the flag (0: applies it). */
    @Volatile var failArchiveStatus = 0

    /** Scripted answer for a `GET /api/sessions...` read: called with "list", "detail", "messages" or "reconciliation" and the offset; a non-null answer replaces the normal one. */
    @Volatile var readFault: ((String, Int) -> MockResponse?)? = null

    /** Every `GET /api/sessions...` read on arrival: its kind ("list", "detail", "messages", "reconciliation"), its offset and a monotonic millisecond clock. */
    val readArrivals: MutableList<Triple<String, Int, Long>> = CopyOnWriteArrayList()

    /**
     * Automatic compression: [id] ends with end_reason compression and its continuation starts under a new id. The continuation's
     * created_source is the source at that moment (the server stamps it at insert; it is not inherited), so it can differ from the root's.
     */
    fun compress(id: String): String {
        val root = rows.getValue(id)
        val tip = "c${createCounter.incrementAndGet()}"
        root.endReason = "compression"
        root.endedAt = root.startedAt + 100.0
        val child = Row(tip, root.source, root.title, false, root.hidden)
        child.parentId = id
        child.startedAt = root.endedAt!! + 1.0
        synchronized(root.messages) { root.messages.forEach { child.messages += JSONObject(it.toString()) } }
        rows[tip] = child
        scripts[tip] = scripts[id] ?: { listOf(complete("reply from $tip")) }
        runtimes[tip] = runtimes[id] ?: profileDefault
        return tip
    }

    /** A branch (not a compression continuation) of [id]: it has the parent link only. */
    fun branch(id: String, branchId: String) {
        val root = rows.getValue(id)
        val child = Row(branchId, root.source, "branch of $id", false, false)
        child.parentId = id
        child.startedAt = root.startedAt + 500.0
        rows[branchId] = child
        scripts[branchId] = { listOf(complete("branch reply")) }
    }

    private fun isCompressionChild(row: Row): Boolean {
        val parent = row.parentId?.let { rows[it] } ?: return false
        val ended = parent.endedAt ?: return false
        return parent.endReason == "compression" && row.startedAt >= ended
    }

    private fun lineage(root: Row): List<String> {
        val chain = mutableListOf(root.id)
        var cur = root
        while (cur.endReason == "compression") {
            val next = synchronized(rows) { rows.values.toList() }.firstOrNull { it.parentId == cur.id && isCompressionChild(it) } ?: break
            chain += next.id
            cur = next
        }
        return chain
    }

    /** One `GET /api/sessions` row: a compression root is projected onto its tip (root source and created_source kept), as the server does. */
    private fun listRowJson(row: Row): JSONObject {
        val chain = lineage(row)
        if (chain.size == 1) return rowJson(row)
        val tip = rows.getValue(chain.last())
        return rowJson(row).put("id", tip.id).put("title", tip.title).put("message_count", tip.messages.size)
            .put("preview", tip.messages.lastOrNull()?.optString("content").orEmpty()).put("end_reason", JSONObject.NULL)
            .put("_lineage_root_id", row.id).put("_lineage_ids", org.json.JSONArray().apply { chain.forEach { put(it) } })
            .put("continuation_kind", "compression")
    }

    /** Another client (TUI, Desktop, Discord) rewrote the mutable `sessions.source` of a stored row. */
    fun changeSource(id: String, source: String) { rows.getValue(id).source = source }

    /** `GET /api/sessions/{id}` takes this long to answer (0: at once). */
    @Volatile var sessionDetailDelayMs = 0L

    /** Stored session id → scripted events (type to payload) emitted for each prompt on it. */
    val scripts = HashMap<String, (String) -> List<Pair<String, JSONObject?>>>()

    private val tickets = Collections.synchronizedSet(HashSet<String>())
    private val ticketCounter = AtomicInteger()
    private val refreshCount = AtomicInteger()
    val refreshes: Int get() = refreshCount.get()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handle(request)
        }
        server.start()
    }

    val baseUrl: String get() = server.url("/").toString()

    /** Server-side path → (mime type, bytes) served by the stored-file routes; `/api/media` serves images only. */
    val storedFiles = HashMap<String, Pair<String, ByteArray>>()

    /** Each stored-file request as `route?path=…`, and the Authorization header it carried. */
    val storedFileRequests: MutableList<Pair<String, String?>> = CopyOnWriteArrayList()

    /** When set, a stored-file request is answered with this status instead (no body). */
    @Volatile var storedFileStatus: Int? = null

    /** When set, `/api/files/read` redirects to this absolute URL. */
    @Volatile var storedFileRedirect: String? = null

    private fun storedFileRoute(request: RecordedRequest, path: String): MockResponse {
        val wanted = request.requestUrl!!.queryParameter("path").orEmpty()
        storedFileRequests += "$path?path=$wanted" to request.getHeader("Authorization")
        storedFileStatus?.let { return json(it, JSONObject().put("detail", "refused")) }
        if (path == "/api/files/read") storedFileRedirect?.let { return MockResponse().setResponseCode(302).setHeader("Location", it) }
        if (path == "/api/files/download") return downloadRoute(wanted)
        val (mime, bytes) = storedFiles[wanted] ?: return json(404, JSONObject().put("detail", "not found"))
        if (path == "/api/media" && !mime.startsWith("image/")) return json(415, JSONObject().put("detail", "not an image"))
        if (path == "/api/media" && bytes.size > MEDIA_LIMIT) return json(413, JSONObject().put("detail", "Image too large"))
        if (path == "/api/files/read" && bytes.size > MANAGED_LIMIT) return json(413, JSONObject().put("detail", "File is too large"))
        if (bytes.size > 1024 * 1024) {
            // Large documents are assembled without extra whole-file string copies: only the base64 text itself is held.
            val prefix = "{\"name\":" + JSONObject.quote(wanted.substringAfterLast('/')) + ",\"size\":" + bytes.size +
                ",\"mime_type\":" + JSONObject.quote(mime) + ",\"data_url\":\"data:$mime;base64,"
            val buffer = okio.Buffer().writeUtf8(prefix)
            Base64.getEncoder().wrap(buffer.outputStream()).use { it.write(bytes) }
            buffer.writeUtf8("\"}")
            return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(buffer)
        }
        val dataUrl = "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)
        return json(200, JSONObject().put("name", wanted.substringAfterLast('/')).put("size", bytes.size).put("mime_type", mime).put("data_url", dataUrl))
    }

    /** When true, `/api/files/download` answers like a server that does not have the route (FastAPI's own `Not Found`). */
    @Volatile var downloadRouteAbsent = false

    /** When above zero, a download body is sent at most this many bytes per 100 ms (a test reaches the middle of a transfer). */
    @Volatile var downloadThrottleBytes = 0L

    /** Called with the request just before a download is answered (a test latches the transfer here). */
    @Volatile var downloadHook: (() -> Unit)? = null

    /** `GET /api/files/download`: the managed file as a plain attachment, streamed, with its own Content-Length; the managed 404/413 bodies. */
    private fun downloadRoute(wanted: String): MockResponse {
        if (downloadRouteAbsent) return json(404, JSONObject().put("detail", "Not Found"))
        downloadHook?.invoke()
        val (mime, bytes) = storedFiles[wanted] ?: return json(404, JSONObject().put("detail", "File not found"))
        if (bytes.size.toLong() > MANAGED_LIMIT) return json(413, JSONObject().put("detail", "File is too large"))
        val response = MockResponse().setResponseCode(200).setHeader("Content-Type", mime)
            .setHeader("Content-Disposition", "attachment; filename=\"" + wanted.substringAfterLast('/') + "\"")
            .setBody(okio.Buffer().write(bytes))
        if (downloadThrottleBytes > 0) response.throttleBody(downloadThrottleBytes, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
        return response
    }

    fun decodeSpoken(audio: SpokenAudio): String = String(audio.bytes).removePrefix("AUDIO:")

    private fun json(code: Int, body: JSONObject) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString())

    private fun authorized(request: RecordedRequest): Boolean {
        val header = request.getHeader("Authorization") ?: return false
        val token = header.removePrefix("Bearer ")
        return header.startsWith("Bearer ") && token == accessToken && token !in rejectAccessTokens
    }

    private fun unauthorized() = json(401, JSONObject().put("error", "session_expired").put("detail", "Unauthorized"))

    private fun bearerPayload() = JSONObject().put("access_token", accessToken).put("refresh_token", refreshToken)
        .put("token_type", "Bearer").put("expires_at", 1_900_000_000L).put("provider", "basic").put("user_id", "jun")

    private fun handle(request: RecordedRequest): MockResponse {
        val path = request.requestUrl!!.encodedPath
        val body = request.body.readUtf8().let { if (it.isBlank()) JSONObject() else JSONObject(it) }
        if (path.startsWith("/api/sessions")) return if (!authorized(request)) unauthorized() else sessionsRoute(request, path, body)
        if (path == "/api/media" || path == "/api/files/read" || path == "/api/files/download") return if (!authorized(request)) unauthorized() else storedFileRoute(request, path)
        return when (path) {
            "/auth/native/token" ->
                if (body.optString("code") == "gw-code" && PkcePair.challengeFor(body.optString("code_verifier")) == expectedChallenge) {
                    json(200, bearerPayload())
                } else {
                    json(400, JSONObject().put("detail", "Invalid or expired authorization code."))
                }
            "/auth/native/refresh" -> {
                refreshCount.incrementAndGet()
                if (refreshAccepted && body.optString("refresh_token") == refreshToken) {
                    accessToken = "AT-${refreshCount.get() + 1}"
                    refreshToken = "RT-${refreshCount.get() + 1}"
                    json(200, bearerPayload())
                } else {
                    json(401, JSONObject().put("error", "session_expired"))
                }
            }
            "/api/auth/ws-ticket" -> if (!authorized(request)) unauthorized() else {
                val ticket = "ticket-${ticketCounter.incrementAndGet()}"
                tickets += ticket
                json(200, JSONObject().put("ticket", ticket).put("ttl_seconds", 30))
            }
            "/api/audio/transcribe" -> if (!authorized(request)) unauthorized() else {
                val dataUrl = body.optString("data_url")
                require(dataUrl.startsWith("data:audio/wav;base64,")) { "bad data_url" }
                val wav = Base64.getDecoder().decode(dataUrl.substringAfter(","))
                lastTranscribedWav = wav
                timeline += "transcribe:${wav.size}"
                if (transcribeDelayMs > 0) Thread.sleep(transcribeDelayMs)
                val scripted = transcribeStatuses.poll()
                if (scripted != null) json(scripted.first, JSONObject().put("detail", scripted.second))
                else json(200, JSONObject().put("ok", true).put("transcript", transcript).put("provider", "fake"))
            }
            "/api/audio/speak" -> if (!authorized(request)) unauthorized() else {
                val text = body.optString("text")
                speakRequests.incrementAndGet()
                if (speakDelayMs > 0) Thread.sleep(speakDelayMs)
                timeline += "speak:$text"
                val audio = Base64.getEncoder().encodeToString("AUDIO:$text".toByteArray())
                val response = json(200, JSONObject().put("ok", true).put("data_url", "data:audio/mpeg;base64,$audio")
                    .put("mime_type", "audio/mpeg").put("provider", "fake").put("pad", "x".repeat(speakPadding)))
                if (speakThrottleBytes > 0) response.throttleBody(speakThrottleBytes, speakThrottleMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (speakDisconnectMidBody) response.setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                response
            }
            "/api/ws" -> {
                wsPaths += request.requestUrl.toString()
                val header = request.getHeader("Sec-WebSocket-Protocol").orEmpty()
                wsProtocolHeaders += header
                val protocols = header.split(",").map { it.trim() }
                val ticket = protocols.singleOrNull { it.startsWith("hermes-gateway-ticket.") }
                    ?.removePrefix("hermes-gateway-ticket.")
                if (refuseGatewayUpgrades) MockResponse().setResponseCode(503)
                else if ("hermes-gateway-v1" !in protocols || ticket == null || !tickets.remove(ticket)) {
                    MockResponse().setResponseCode(403)
                } else {
                    MockResponse().withWebSocketUpgrade(GatewayListener())
                }
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    @Volatile var expectedChallenge: String = ""

    /** hermes_cli/web_routers/sessions.py: list (source/archived/limit/offset), detail, messages, PATCH flags. */
    private fun sessionsRoute(request: RecordedRequest, path: String, body: JSONObject): MockResponse {
        val url = request.requestUrl!!
        // Keep every request, but distinguish the independent reconciliation actor from UI reader traffic.
        restLog += (if (url.queryParameter("hv_read")=="reconciliation") "RECONCILE " else "") + "${request.method} ${url.encodedPath}?${url.encodedQuery.orEmpty()}"
        val segments = url.pathSegments.drop(2)
        if (request.method == "GET") {
            val kind = when {
                segments.isEmpty() -> "list"
                segments.size == 1 && segments[0] != "search" -> "detail"
                segments.size == 2 && segments[1] == "messages" -> if (url.queryParameter("hv_read") == "reconciliation") "reconciliation" else "messages"
                else -> null
            }
            if (kind != null) {
                val at = url.queryParameter("offset")?.toIntOrNull() ?: 0
                readArrivals += Triple(kind, at, System.nanoTime() / 1_000_000)
                sessionsReadHook?.invoke(if (kind == "list") "list:" + (url.queryParameter("order") ?: "recent") else kind)
                readFault?.invoke(kind, at)?.let { return it }
            }
        }
        if (segments.isEmpty() && request.method == "GET") {
            val archived = url.queryParameter("archived") ?: "exclude"
            listPageHook?.invoke(url.queryParameter("offset")?.toInt() ?: 0, archived)
            val source = url.queryParameter("source")
            val sources = csv(url, "sources")
            val excluded = csv(url, "exclude_sources")
            val admitted = synchronized(rows) { rows.values.toList() }.filter { row ->
                !isCompressionChild(row) && !row.hidden && (source == null || row.source == source) && (sources.isEmpty() || row.source in sources) &&
                    row.source !in excluded && when (archived) {
                    "only" -> row.archived
                    "include" -> true
                    else -> !row.archived
                }
            }.reversed()
            // order=created is `ORDER BY s.started_at DESC` (same rows); rows sharing a start keep the default order here.
            val matching = if (url.queryParameter("order") == "created") admitted.sortedByDescending { it.startedAt } else admitted
            val limit = url.queryParameter("limit")?.toInt() ?: 20
            val offset = url.queryParameter("offset")?.toInt() ?: 0
            if (listDelayMs > 0) Thread.sleep(listDelayMs)
            if (failListFromOffset in 0..offset) return json(503, JSONObject().put("detail", "database is busy"))
            val page = matching.drop(offset).take(limit)
            // hermes_state_sessions.list_sessions_rich include_pinned (both orders): every pinned row of the other filters that this window
            // missed, archived or not (hidden only in the archived view), is appended after the window, newest started first. total counts
            // the listed view only.
            val inPage = page.map { it.id }.toSet()
            val pins = synchronized(rows) { rows.values.toList() }.filter { row ->
                row.pinned && row.id !in inPage && !isCompressionChild(row) && (archived == "only" || !row.hidden) &&
                    (source == null || row.source == source) && (sources.isEmpty() || row.source in sources) && row.source !in excluded
            }.reversed().sortedByDescending { it.startedAt }
            return json(200, JSONObject().put("sessions", org.json.JSONArray().apply { (page + pins).forEach { put(listRowJson(it)) } })
                .put("total", matching.size).put("limit", limit).put("offset", offset))
        }
        if (segments == listOf("search") && request.method == "GET") {
            val q = url.queryParameter("q").orEmpty().lowercase()
            val source = url.queryParameter("source")
            val sources = csv(url, "sources")
            val excluded = csv(url, "exclude_sources")
            val limit = url.queryParameter("limit")?.toInt() ?: 20
            val found = synchronized(rows) { rows.values.toList() }.filter { row ->
                !row.hidden && (source == null || row.source == source) && (sources.isEmpty() || row.source in sources) &&
                    row.source !in excluded && (row.title.lowercase().contains(q) || row.id.lowercase().contains(q) ||
                    row.messages.any { it.optString("content").lowercase().contains(q) })
            }.reversed().take(limit)
            return json(200, JSONObject().put("results", org.json.JSONArray().apply { found.forEach { put(rowJson(it)) } }))
        }
        if(segments.size==1 && request.method=="GET") sessionDetailHook?.invoke(segments.first())
        val row = rows[segments.first()] ?: return json(404, JSONObject().put("detail", "Session not found"))
        return when {
            segments.size == 1 && request.method == "GET" -> {
                if (sessionDetailDelayMs > 0) Thread.sleep(sessionDetailDelayMs)
                json(200, rowJson(row))
            }
            segments.size == 2 && segments[1] == "mutation-snapshot" && request.method == "GET" ->
                json(200, JSONObject().put("session_id", row.id).put("exists", true)
                    .put("runtime_revision", row.revision).put("runtime_generation", 0))
            segments.size == 1 && request.method == "PATCH" -> {
                archiveHook?.invoke(row.id, body.optBoolean("archived"))
                if (failArchiveStatus != 0) return json(failArchiveStatus, JSONObject().put("detail", "synthetic archive failure"))
                if (body.optString("request_id").isBlank() || body.optLong("expected_revision", -1) != row.revision ||
                    body.optLong("expected_generation", -1) != 0L)
                    return json(409, JSONObject().put("detail", "revision_conflict"))
                if (body.has("archived")) row.archived = body.getBoolean("archived")
                row.revision++
                json(200, JSONObject().put("ok", true).put("session_id", row.id).put("operation", "sidebar")
                    .put("revision", row.revision).put("execution_generation", 0).put("archived", row.archived))
            }
            segments.size == 2 && segments[1] == "messages" -> {
                val limit = url.queryParameter("limit")?.toInt() ?: 500
                val requested = url.queryParameter("offset")?.toInt() ?: 0
                val recovery=url.queryParameter("hv_read")=="reconciliation"
                (if(recovery) reconciliationMessagesHook else messagesHook)?.invoke(row.id, requested, limit)?.takeIf { it != 0 }?.let { return json(it, JSONObject().put("detail", "synthetic history failure")) }
                val offset = (if(recovery) null else messagesOffsetOverride)?.invoke(row.id, requested) ?: requested
                val all = synchronized(row.messages) { row.messages.map { JSONObject(it.toString()) } }
                val end = (all.size - offset).coerceAtLeast(0)
                val page = all.subList((end - limit).coerceAtLeast(0), end)
                val answer = json(200, JSONObject().put("session_id", row.id).put("messages", org.json.JSONArray().apply { page.forEach { put(it) } })
                    .put("pagination", JSONObject().put("limit", limit).put("offset", offset).put("order", "latest")
                        .put("returned", page.size)))
                if(!recovery) messagesServedHook?.invoke(row.id, requested)
                answer
            }
            else -> json(404, JSONObject().put("detail", "Not found"))
        }
    }

    private fun csv(url: okhttp3.HttpUrl, name: String): Set<String> =
        url.queryParameter(name)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    private fun rowJson(row: Row) = JSONObject().put("id", row.id).put("source", row.source).put("title", row.title)
        .put("archived", row.archived).put("pinned", row.pinned).put("started_at", row.startedAt).put("last_active", 1_700_000_100.0)
        .put("message_count", row.messages.size).put("preview", row.messages.lastOrNull()?.optString("content").orEmpty())
        .put("parent_session_id", row.parentId ?: JSONObject.NULL).put("end_reason", row.endReason ?: JSONObject.NULL)
        .put("ended_at", row.endedAt ?: JSONObject.NULL)
        .apply { if (!omitCreatedSource) put("created_source", row.createdSource ?: JSONObject.NULL) }

    /** A transcript row written by something other than this app (another client, the dashboard): stored verbatim like any row. */
    fun injectRow(stored: String, role: String, content: Any, hiddenKind: Boolean = false, id: Long? = null, displayContent: String? = null) =
        addMessage(stored, role, content, hiddenKind, id, displayContent)

    /** Complete before publication; REST cannot observe a half-mutated JSONObject. */
    fun injectFinalRow(stored: String, text: String, timestamp: Double, uid: String, reason: String = "stop") {
        val row = rows.getValue(stored)
        synchronized(row.messages) {
            row.messages += JSONObject().put("id", row.messages.size + 1).put("session_id", stored)
                .put("role", "assistant").put("content", text).put("timestamp", timestamp)
                .put("finish_reason", reason).put("message_uid", uid)
        }
    }

    private fun addMessage(stored: String, role: String, content: Any, hiddenKind: Boolean = false, id: Long? = null, displayContent: String? = null, finalUid: String? = null, timestamp: Double? = null) {
        val row = rows[stored] ?: return
        synchronized(row.messages) {
        val message = JSONObject().put("id", id ?: (row.messages.size + 1).toLong()).put("session_id", stored).put("role", role)
            .put("content", content).put("timestamp", timestamp ?: (1_700_000_000.0 + row.messages.size))
        if (hiddenKind) message.put("display_kind", "hidden")
        if (displayContent != null) message.put("display_content", displayContent)
        if (finalUid != null) message.put("finish_reason", "stop").put("message_uid", finalUid)
        row.messages += message
        }
    }

    /** The gateway socket each stored session was last used on, and its runtime id (for [pushLaterTurn]). */
    private val sessionSockets: MutableMap<String, Pair<WebSocket, String>> = Collections.synchronizedMap(HashMap())

    /**
     * Hermes delivering a LATER turn into a live session, as tui_gateway's session_notifications
     * poller does for a background process / async delegation completion (and prompt_turn for a goal
     * follow-up): `message.start`, then [events] (typically a `message.complete`), on the session's
     * runtime id, to the socket the session lives on. [withStart] false models a replayed frame.
     */
    fun pushLaterTurn(stored: String, vararg events: Pair<String, JSONObject?>, withStart: Boolean = true) {
        val (socket, runtime) = sessionSockets.getValue(stored)
        if (withStart) socket.send(event("message.start", runtime, null))
        events.forEach { (type, payload) ->
            if (type == "message.complete") addMessage(stored, "assistant", payload!!.optString("text"), finalUid = payload.optString("message_uid").takeIf { it.isNotBlank() })
            socket.send(event(type, runtime, payload))
        }
    }

    private inner class GatewayListener : WebSocketListener() {
        private val runtimeIds = HashMap<String, String>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            gatewaySockets += webSocket
            webSocket.send(event("gateway.ready", "", JSONObject().put("skin", JSONObject())
                .put("change_events", true).put("replay_epoch", replayEpoch).put("heartbeat", true)))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            gatewaySockets -= webSocket
            webSocket.close(1000, null)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = JSONObject(text)
            val id = frame.get("id")
            val params = frame.optJSONObject("params") ?: JSONObject()
            rpcLog += JSONObject().put("method", frame.optString("method")).put("params", params)
            fun reply(result: JSONObject) = webSocket.send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
            fun fail(code: Int, message: String, data: JSONObject? = null) = webSocket.send(JSONObject().put("jsonrpc", "2.0").put("id", id)
                .put("error", JSONObject().put("code", code).put("message", message).apply { if (data != null) put("data", data) }).toString())
            when (frame.optString("method")) {
                "session.create" -> {
                    val behavior = createBehavior(params)
                    if (behavior == "rpc_error") { fail(5001, "create refused"); return }
                    val stored = receipts.computeIfAbsent(params.getString("request_id")) { "s${createCounter.incrementAndGet()}" }
                    val runtime = "rt-$stored"
                    runtimeIds[stored] = runtime
                    val source = when (params.optString("source")) {
                        "gui" -> if (params.optBoolean("hidden")) "recorder-phone-router" else "recorder-phone"
                        "tool" -> "recorder-phone-router"
                        else -> { fail(4001, "invalid_params"); return }
                    }
                    val row = Row(stored, if (behavior == "wrong_source") "someone-else" else source,
                        "", false, params.optBoolean("hidden"))
                    if (behavior != "wrong_source") {
                        val gui = params.getString("source") == "gui"
                        if (canonicalCreatedSources || (gui && row.hidden))
                            row.createdSource = if (gui) "desktop" else "tool"
                    }
                    row.toolsets = params.optJSONArray("toolsets")?.let { a -> List(a.length()) { a.getString(it) } }
                    rows.putIfAbsent(stored, row)
                    scripts.putIfAbsent(stored, sourceScripts[source] ?: { listOf(complete("reply from $stored")) })
                    val override = params.optString("model").takeIf { it.isNotBlank() && !ignoreCreateOverrides }
                    runtimes[stored] = if (override == null) profileDefault
                        else Runtime(override, params.optString("provider"), params.optString("reasoning"))
                    // The server created the session but the answer never arrives (connection lost).
                    // A graceful close frame (1011) instead of the answer (not a TCP reset, not a half-open connection).
                    if (behavior == "drop_after_create") { webSocket.close(1011, "dropped by fixture"); return }
                    sessionSockets[stored] = webSocket to runtime
                    val info = JSONObject().put("model", runtimes.getValue(stored).model)
                    if (override != null) info.put("provider", params.optString("provider"))
                        .put("reasoning_effort", params.optString("reasoning"))
                    reply(JSONObject().put("session_id", runtime).put("stored_session_id", stored).put("message_count", 0)
                        .put("messages", org.json.JSONArray()).put("info", info).put("revision", 0))
                    if (dropAfterCreateReply) webSocket.close(1001, "going away")
                }
                "session.mutate" -> {
                    val stored = runtimeIds.entries.firstOrNull { it.value == params.optString("session_id") }?.key
                    val title = params.optJSONObject("payload")?.opt("title") as? String
                    if (stored == null || title == null || params.optString("operation") != "rename")
                        fail(4001, "invalid_params")
                    else {
                        rows.getValue(stored).title = title
                        reply(JSONObject().put("revision", 1))
                    }
                }
                "config.set" -> {
                    val key = params.optString("key")
                    val runtime = params.optString("session_id")
                    val stored = runtimeIds.entries.firstOrNull { it.value == runtime && runtime.isNotBlank() }?.key
                    // methods_config_set: a sessionless "reasoning" set writes agent.reasoning_effort to config.yaml.
                    if (key == "reasoning" && stored == null) {
                        globalConfigWrites += "agent.reasoning_effort"
                        reply(JSONObject().put("key", key).put("value", params.optString("value")))
                        return
                    }
                    if (key != "model") { fail(4002, "unknown config key: $key"); return }
                    if (stored == null) { fail(4001, "config.set model requires a live session; use Settings -> Models to change the profile default"); return }
                    // hermes_cli.model_switch.parse_model_switch_args: "<model> --provider P --reasoning R --session|--global".
                    var model = ""
                    var provider = ""
                    var effort = ""
                    var global = false
                    val words = params.optString("value").split(" ").filter { it.isNotBlank() }.iterator()
                    while (words.hasNext()) {
                        when (val w = words.next()) {
                            "--provider" -> provider = if (words.hasNext()) words.next() else ""
                            "--reasoning" -> effort = if (words.hasNext()) words.next() else ""
                            "--global" -> global = true
                            else -> if (!w.startsWith("--") && model.isEmpty()) model = w
                        }
                    }
                    when (modelSwitchBehavior(params.optString("value"))) {
                        "error" -> { fail(5001, modelSwitchErrorText(model)); return }
                        "drop" -> { webSocket.close(1011, "dropped by fixture"); return }
                        "confirm" -> {
                            reply(JSONObject().put("key", key).put("value", model).put("warning", "large context")
                                .put("confirm_required", true).put("confirm_message", "large context").put("scope", "session"))
                            return
                        }
                        "deferred" -> {
                            reply(JSONObject().put("key", key).put("value", model).put("warning", "").put("confirm_required", false)
                                .put("confirm_message", "").put("scope", "session").put("deferred", true))
                            return
                        }
                    }
                    if (global) globalConfigWrites += "model.default"
                    if (stored in failedAgents) {
                        // failed_agent_init: restart the completed failed build with the override merged, await it.
                        rebuilds += stored
                        val stale = runtimes[stored] ?: profileDefault
                        val merged = Runtime(model, provider.ifBlank { stale.provider }, stale.effort)
                        val failsAgain = (buildsFailed[stored] ?: 0) < buildFailures(stored)
                        Thread {
                            if (rebuildDelayMs > 0) Thread.sleep(rebuildDelayMs)
                            if (failsAgain) {
                                buildsFailed.merge(stored, 1, Int::plus)
                                fail(5032, "agent init failed: state.db could not be opened")
                            } else {
                                failedAgents -= stored
                                builtAgents += stored
                                runtimes[stored] = merged  // _persist_live_session_runtime after the awaited rebuild
                                reply(JSONObject().put("key", key).put("value", model).put("warning", "").put("confirm_required", false)
                                    .put("confirm_message", "").put("scope", "session"))
                            }
                        }.apply { isDaemon = true }.start()
                        return
                    }
                    if (!agentBuilt(stored)) {
                        // _set_model with an explicit provider and agent None: the override is pinned in memory only.
                        switchesWithoutAgent += stored
                        reply(JSONObject().put("key", key).put("value", model).put("warning", "").put("confirm_required", false)
                            .put("confirm_message", "").put("scope", if (global) "global" else "session"))
                        return
                    }
                    val before = runtimes[stored] ?: profileDefault
                    // The answer echoes the request; what the agent really runs on can differ (caught only by the readback).
                    val applied = when (modelSwitchBehavior(params.optString("value"))) {
                        "wrong_model" -> Runtime("some-other-model", provider.ifBlank { before.provider }, effort.ifBlank { before.effort })
                        "wrong_effort" -> Runtime(model, provider.ifBlank { before.provider }, "high")
                        else -> Runtime(model, provider.ifBlank { before.provider }, effort.ifBlank { before.effort })
                    }
                    runtimes[stored] = applied
                    reply(JSONObject().put("key", key).put("value", model).put("warning", "").put("confirm_required", false)
                        .put("confirm_message", "").put("scope", if (global) "global" else "session"))
                }
                "image.attach_bytes" -> {
                    val runtime = params.getString("session_id")
                    val bytes = Base64.getDecoder().decode(params.getString("content_base64"))
                    val path = "/home/h/images/upload_${queuedImages.values.sumOf { it.size } + 1}_${params.optString("filename")}"
                    queuedImages.getOrPut(runtime) { mutableListOf() } += path
                    reply(JSONObject().put("attached", true).put("path", path).put("count", queuedImages.getValue(runtime).size)
                        .put("bytes", bytes.size).put("text", "[User attached image]"))
                }
                "file.attach" -> {
                    if (failFileAttach) { fail(5028, "disk full"); return }
                    val dataUrl = params.getString("data_url")
                    require(!params.has("path")) { "remote client must never send a gateway path" }
                    val bytes = Base64.getDecoder().decode(dataUrl.substringAfter(";base64,"))
                    val name = params.getString("name")
                    stagedFiles += name to bytes
                    reply(JSONObject().put("attached", true).put("name", name).put("path", "/ws/attachments/$name")
                        .put("ref_path", "attachments/$name").put("ref_text", "@file:attachments/$name").put("uploaded", true))
                }
                "image.detach" -> {
                    val runtime = params.getString("session_id")
                    val removed = queuedImages[runtime]?.remove(params.getString("path")) ?: false
                    reply(JSONObject().put("detached", removed).put("count", queuedImages[runtime]?.size ?: 0))
                }
                "session.resume" -> {
                    val stored = params.getString("session_id")
                    if (stored !in scripts) {
                        webSocket.send(JSONObject().put("jsonrpc", "2.0").put("id", id)
                            .put("error", JSONObject().put("code", 4007).put("message", "session not found")).toString())
                        return
                    }
                    val runtime = runtimeIds.getOrPut(stored) { "rt-$stored" }
                    sessionSockets[stored] = webSocket to runtime
                    // server._stored_session_runtime_overrides / _session_info: resume reports the session's own runtime.
                    val rt = runtimes.getOrPut(stored) { profileDefault }
                    val plan = coldResumesBeforeBuild(stored)
                    fun built() = JSONObject().put("model", rt.model).put("provider", rt.provider).put("reasoning_effort", rt.effort).put("running", false)
                    fun fallback() = JSONObject().put("model", profileDefault.model).put("lazy", true).put("tools", JSONObject()).put("skills", JSONObject())
                    // `status`: _resume_response's default "idle" for the cold resume; _session_live_status for a live record
                    // ("starting" while the build runs, "idle" once agent_ready is set, built or failed).
                    var status = "idle"
                    val info = when {
                        stored in failedAgents -> fallback()
                        plan == null || stored in builtAgents -> built()
                        stored !in coldLive -> {
                            coldLive += stored
                            JSONObject().put("model", rt.model).put("lazy", true).put("tools", JSONObject()).put("skills", JSONObject())
                                .apply { if (rt.provider.isNotEmpty()) put("provider", rt.provider) }
                        }
                        plan >= 0 && (coldPolls.merge(stored, 1, Int::plus) ?: 0) > plan -> {
                            if ((buildsFailed[stored] ?: 0) < buildFailures(stored)) {
                                buildsFailed.merge(stored, 1, Int::plus)
                                failedAgents += stored
                                fallback()
                            } else {
                                builtAgents += stored
                                built()
                            }
                        }
                        else -> fallback().also { status = "starting" }
                    }
                    val result = JSONObject().put("session_id", runtime).put("stored_session_id", stored).put("session_key", stored)
                        .put("message_count", 0).put("messages", org.json.JSONArray())
                        .put("info", info).put("running", false)
                        .put("queued", if (resumeQueued) JSONObject().put("user", "earlier") else JSONObject.NULL)
                    resumeStatus(stored, status)?.let { result.put("status", it) }
                    beforeResumeReply?.invoke(result)
                    webSocket.send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
                }
                "prompt.submit" -> {
                    val runtime = params.getString("session_id")
                    val stored = runtimeIds.entries.first { it.value == runtime }.key
                    if (turnBehavior(stored) == "not_owned") {
                        // tui_gateway's cross-process lease: refused before the prompt is accepted, queued images stay queued.
                        notOwnedRefusals += stored
                        fail(4090, "This chat is open in another Hermes window/terminal. Use it there, or start a new chat here.",
                            JSONObject().put("reason", "SESSION_NOT_OWNED"))
                        return
                    }
                    val rawPrompt = params.getString("text")
                    val prompt = voiceWords(rawPrompt)
                    val liveRouting = isLiveRouting(rawPrompt)
                    if (liveRouting) liveRouterPrompts += stored to rawPrompt else { rawPrompts += stored to rawPrompt; prompts += stored to prompt }
                    consumedImages += stored to (queuedImages.remove(runtime) ?: mutableListOf())
                    addMessage(stored, "user", storedPromptPrefix + rawPrompt)
                    timeline += "submit:$stored"
                    turnModels += stored to (runtimes[stored] ?: profileDefault)
                    val behavior = if (liveRouting) liveRouterBehavior else turnBehavior(stored)
                    if (behavior == "session_limit") {
                        fail(4090, "Hermes is at the active session limit (4/4).")
                        return
                    }
                    val status = submitStatus(stored)
                    if (behavior == "async_hold") beforeAsyncReply?.invoke()
                    val queuedBehindHeld = behavior == "hold" && heldTurns.containsKey(stored)
                    if (status == "streaming" && !queuedBehindHeld && behavior in setOf("start_first", "double_start", "hold")) webSocket.send(event("message.start", runtime, null))
                    val submitReply = JSONObject().put("jsonrpc", "2.0").put("id", id)
                        .put("result", JSONObject().put("status", status))
                    if (!liveRouting) submitReplyFault?.invoke(submitReply)
                    webSocket.send(submitReply.toString())
                    when (behavior) {
                        "error_before_start" -> { webSocket.send(event("error", runtime, JSONObject().put("message", "Turn cancelled before the agent was ready"))); return }
                        "init_failed" -> {
                            webSocket.send(event("message.complete", runtime, JSONObject().put("text", "Error: agent init failed").put("status", "error")
                                .put("error", "agent init failed").put("recoverable", true)))
                            return
                        }
                        "start_after_reply" -> { Thread.sleep(200); webSocket.send(event("message.start", runtime, null)) }
                        "double_start" -> webSocket.send(event("message.start", runtime, null))
                    }
                    if (behavior == "async_hold") return
                    if (behavior == "hold") {
                        val turn = HeldTurn(runtime, turnEvents(stored, rawPrompt, prompt))
                        synchronized(heldNext) { if (heldTurns.containsKey(stored)) heldNext.getOrPut(stored) { ArrayDeque() }.addLast(turn) else heldTurns[stored] = turn }
                        return
                    }
                    turnEvents(stored, rawPrompt, prompt).forEach { (type, payload) ->
                        if (type == "message.complete") addMessage(stored, "assistant", payload!!.optString("text"), finalUid = payload.optString("message_uid").takeIf { it.isNotBlank() })
                        webSocket.send(event(type, runtime, payload))
                    }
                }
                "session.events.since" -> {
                    val runtime = params.optString("session_id")
                    val last = params.optLong("last_seen", 0L)
                    val (frames, latest, truncated) = synchronized(ringLock) {
                        Triple(rings[runtime].orEmpty().filter { it.getLong("seq") > last }, seqs[runtime] ?: 0L, last < (evictedThrough[runtime] ?: 0L))
                    }
                    beforeEventsReply?.invoke(runtime)
                    reply(JSONObject().put("events", org.json.JSONArray().apply { frames.forEach { put(it) } })
                        .put("latest_seq", latest).put("truncated", truncated)
                        .put("count", frames.size).put("epoch", replayEpoch).put("open_requests", org.json.JSONArray()))
                }
                else -> webSocket.send(JSONObject().put("jsonrpc", "2.0").put("id", id)
                    .put("error", JSONObject().put("code", -32601).put("message", "unknown method")).toString())
            }
        }
    }

    fun event(type: String, sid: String, payload: JSONObject?): String {
        val params = JSONObject().put("type", type).put("session_id", sid)
        if (payload != null) params.put("payload", payload)
        if (sid.isNotBlank()) stamp(sid, params)
        return JSONObject().put("jsonrpc", "2.0").put("method", "event").put("params", params).toString()
    }

    override fun close() = server.shutdown()

    companion object {
        /** The dashboard's own caps: `/api/media` 25 MiB, the managed file routes 100 MiB. */
        const val MEDIA_LIMIT = 25 * 1024 * 1024
        const val MANAGED_LIMIT = 100 * 1024 * 1024

        fun complete(text: String, status: String = "complete"): Pair<String, JSONObject> =
            "message.complete" to JSONObject().put("text", text).put("status", status)
        fun interim(text: String): Pair<String, JSONObject> =
            "message.interim" to JSONObject().put("text", text).put("already_streamed", true)
        fun delta(text: String): Pair<String, JSONObject> = "message.delta" to JSONObject().put("text", text)
    }
}

/**
 * Test stand-ins for the routing agent's model. They exercise the app's contract, not reasoning quality: [SyntheticLiveRouter] names the listed alias the last user line contains,
 * else the conversation the call follows, else asks; [routedReply] gives an old fixture's decision the transcript as its request.
 */
object SyntheticRouter {
    private const val OPEN = "<<<TRANSCRIPT\n"
    private const val CLOSE = "\nTRANSCRIPT>>>"
    fun transcript(prompt: String): String? {
        val from = prompt.indexOf(OPEN); val to = prompt.lastIndexOf(CLOSE)
        return if (from < 0 || to < from) null else prompt.substring(from + OPEN.length, to)
    }
    fun routedReply(reply: String, prompt: String): String {
        val json = try {
            val tokener = org.json.JSONTokener(reply.trim())
            val value = tokener.nextValue() as? JSONObject ?: return reply
            if (tokener.nextClean() != 0.toChar()) return reply
            value
        } catch (_: Exception) { return reply }
        if (json.has("request") || !(json.has("destination") || json.optString("action") == "create")) return reply
        return json.put("request", transcript(prompt) ?: return reply).toString()
    }
    fun live(prompt: String): String {
        val ref = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
        val lines = prompt.lines()
        val from = lines.indexOf("<<<CONVERSATION"); val to = lines.indexOf("CONVERSATION>>>")
        val said = if (from < 0 || to < from) emptyList() else lines.subList(from + 1, to).map { JSONObject(it) }.filter { it.getString("role") == "user" && it.getString("phase") != "earlier" }
        val last = said.lastOrNull()?.getString("text").orEmpty()
        val aliases = lines.filter { it.startsWith("{\"alias\":") }.map { JSONObject(it).getString("alias") }
        val heard = last.lowercase().replace('-', ' ').replace('_', ' ')
        val named = aliases.filter { heard.contains(it.replace('-', ' ').replace('_', ' ')) }.maxByOrNull { it.length }
        val alias = named ?: aliases.singleOrNull()?.takeIf { prompt.contains("This call already follows") }
        val decision = JSONObject().put("ref", ref)
        return (if (alias == null || last.isBlank()) decision.put("action", "clarify").put("question", "어느 대화로 보낼까요?")
            else decision.put("action", "route").put("destination", alias).put("request", last.trim())).toString()
    }
}
