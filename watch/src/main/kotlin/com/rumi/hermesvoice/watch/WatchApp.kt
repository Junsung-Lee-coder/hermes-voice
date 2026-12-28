package com.rumi.hermesvoice.watch

import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.diag.DiagSource
import com.rumi.hermesvoice.field.AndroidFieldTrace
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.background.DeviceLocalFlags
import com.rumi.hermesvoice.core.background.HoldReason
import com.rumi.hermesvoice.core.background.WakeHolds
import com.rumi.hermesvoice.core.background.WakeLockPort
import com.rumi.hermesvoice.core.settings.ReplicaUpdate
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeClaimMessage
import com.rumi.hermesvoice.core.wake.WakeClaimSender
import com.rumi.hermesvoice.core.wake.WakeClaimTransit
import com.rumi.hermesvoice.core.wake.WakeContract
import com.rumi.hermesvoice.core.wake.WakeEpochItem
import com.rumi.hermesvoice.core.wake.WakeVerdictMessage
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.settings.WatchSettingsReplica
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ConversationPresence
import com.rumi.hermesvoice.core.notify.ReplyAlertLedger
import com.rumi.hermesvoice.core.notify.ReplyAlertOrder
import com.rumi.hermesvoice.core.notify.ReplyAlertResult
import com.rumi.hermesvoice.core.watchlink.HapticEvent
import com.rumi.hermesvoice.core.watchlink.ReplyAlertMessage
import com.rumi.hermesvoice.core.watchlink.ReplayRequest
import com.rumi.hermesvoice.core.watchlink.HapticUsage
import com.rumi.hermesvoice.core.watchlink.LaterPlaybackGuard
import com.rumi.hermesvoice.core.watchlink.PlayProgress
import com.rumi.hermesvoice.core.watchlink.PlayRequest
import com.rumi.hermesvoice.core.watchlink.PlayedAck
import com.rumi.hermesvoice.core.watchlink.PrivateAudioReceipt
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.live.WatchLiveSelection
import com.rumi.hermesvoice.core.watchlink.ReaderAccepted
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.diag.ApkIdentity
import com.rumi.hermesvoice.core.diag.DiagApp
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.diag.DiagClassify
import com.rumi.hermesvoice.core.diag.DiagCode
import com.rumi.hermesvoice.core.diag.DiagFail
import com.rumi.hermesvoice.core.diag.DiagJournal
import com.rumi.hermesvoice.core.diag.DiagLog
import com.rumi.hermesvoice.core.diag.DiagModality
import com.rumi.hermesvoice.core.diag.DiagOrigin
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.diag.DiagWatchResponder
import com.rumi.hermesvoice.core.diag.DiagWatchTransfer
import com.rumi.hermesvoice.core.diag.DiagWireV2
import com.rumi.hermesvoice.core.diag.DiagWire
import com.rumi.hermesvoice.core.diag.FileDiagJournalStorage
import com.rumi.hermesvoice.core.diag.PhoneUnreachableException
import com.rumi.hermesvoice.core.watchlink.TurnStateMessage
import com.rumi.hermesvoice.core.watchlink.TurnTrigger
import com.rumi.hermesvoice.core.watchlink.WatchHapticPolicy
import com.rumi.hermesvoice.core.sessions.ReadRetryBudget
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchNavigation
import com.rumi.hermesvoice.core.watchlink.WatchNavigationGuard
import com.rumi.hermesvoice.core.watchlink.WatchReaderLimits
import com.rumi.hermesvoice.core.watchlink.WatchReaderState
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import com.rumi.hermesvoice.core.watchlink.WatchTalkState
import com.rumi.hermesvoice.core.watchlink.WatchTurnUpload
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import com.rumi.hermesvoice.core.watchlink.ReaderSessionsState
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderError

/**
 * Watch process state. The Watch never talks to Hermes: it uploads captured WAVs to the Phone,
 * shows the Phone's stage updates, plays whatever the Phone sends (acknowledging each playback so
 * the Phone can keep its ordering: ack → delivery → replies), and reads the app's conversations
 * through the Phone ([reader]). Listening and recording belong to [voice]. Everything here is
 * owned by the application, not by an activity, so it goes on with the app hidden for as long as
 * the process runs; [WatchVoiceService] keeps it running for a background session.
 */
class WatchApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Typed diagnostic events (bounded ring buffer, last 24 h also kept in private storage): sent to the Phone only inside one user-started export. */
    val diag = DiagLog(clock = SystemClock::elapsedRealtime, connectivity = { AndroidFieldTrace.connectivity(this) })

    private val diagExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "hv-diag-journal").apply { isDaemon = true }
    }
    val diagJournal: DiagJournal by lazy {
        DiagJournal(diag, FileDiagJournalStorage(File(noBackupFilesDir, "diag-journal")), diagExecutor)
    }

    private val diagResponder: DiagWatchResponder by lazy {
        DiagWatchResponder(diag, persistence = diagJournal::status, app = {
            val info = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
            DiagApp(DiagApp.safeName(info?.versionName), info?.longVersionCode?.toInt() ?: 0,
                ApkIdentity.of(runCatching { File(applicationInfo.sourceDir) }.getOrNull()))
        })
    }

    /** Clears this watch's saved and in-memory diagnostics only; no conversation, setting, media or Phone data. False if the file could not be removed. */
    suspend fun clearLocalLog(): Boolean = withContext(Dispatchers.IO) { diagJournal.clearNow() }

    /**
     * R99/R111 (Owner94/95, Watch104) "Delete saved chats" for this Watch, asked for on the Phone ([onStorageDelete]): every ordinary chat message this Watch stored leaves its disk (the
     * recent pages and the durable reader store, of every Phone and account) and the reader's memory of conversation histories. Live
     * sessions, transcripts, context and restoration, the conversation list, settings and the Phone's and server's chats are untouched;
     * nothing is sent to the Phone and no recording, provider or media starts. A read asked for before this cannot store its page; reads
     * after it store again. False when the disk refused (nothing is then claimed deleted).
     *
     * R124 (R121 F06/F17): a history read asked for before this is not shown after it either ([onReaderResponse]), and the Live transcript
     * this Watch keeps ([liveMirror]) stays.
     */
    suspend fun deleteStoredChats(): Boolean {
        val deleted = recentBodies.clearAll()
        if (deleted) {
            olderOnDisk.clear()
            _storageFailed.value = false
            _reader.update { state -> state.copy(histories = state.histories.map { it.copy(messages = emptyList(), nextOlderOffset = 0, hasOlder = false) }) }
        }
        return deleted
    }

    private val storageResponder = com.rumi.hermesvoice.core.watchlink.WatchStorageResponder(::deleteStoredChats)

    /**
     * The Phone's confirmed "delete the Watch's saved chats", accepted only from the paired Phone and answered with what this Watch's disk
     * did. A conversation on screen is read again at once, so that it is not drawn as if it had no messages.
     */
    internal suspend fun onStorageDelete(sourceNodeId: String, bytes: ByteArray) {
        val request = com.rumi.hermesvoice.core.watchlink.StorageDeleteRequest.decode(bytes)
        if (request == null || phoneNode() != sourceNodeId) {
            Log.w(TAG, "storage delete ignored reason=${if (request == null) "unreadable" else "node"}")
            return
        }
        val result = storageResponder.answer(request)
        Log.i(TAG, "storage delete id=${request.id.take(8)} deleted=${result.deleted}")
        val reader = _reader.value
        if (result.deleted && reader.surface == ReaderSurface.CHAT && reader.selectedSessionId?.let { presence.isVisible(it) } == true) refreshSelected()
        runCatching {
            withTimeoutOrNull(PROGRESS_SEND_MS) {
                Wearable.getMessageClient(this@WatchApp).sendMessage(sourceNodeId, WatchLinkPaths.STORAGE_RESULT, result.encode()).await()
            }
        }
    }

    private val _talk = MutableStateFlow(WatchTalkState())
    val talk: StateFlow<WatchTalkState> = _talk
    private val _settings = MutableStateFlow(WatchSettings())
    val settings: StateFlow<WatchSettings> = _settings
    val live: WatchLiveVoiceRuntime by lazy { WatchLiveVoiceRuntime(this, ::phoneNode) }
    private val _reader = MutableStateFlow(WatchReaderState(surface = ReaderSurface.SESSIONS))

    /** Conversation reader: session browser and the selected conversation's cached history. The Watch starts on the browser (no home screen). */
    val reader: StateFlow<WatchReaderState> = _reader

    /** The Phone node each pending reader request went to; a response from any other node is ignored. */
    private val readerTargets = ConcurrentHashMap<String, String>()

    /** R111: the stored-chat delete fence each history read was asked under: its page is not stored when a delete came since. */
    private val readerStoreEpochs = ConcurrentHashMap<String, Long>()

    /** How long one request ([dispatch]) waits for its answer: the first window, or the accepted one once [node] itself accepted it inside it. */
    private class ReaderWindow(val request: ReaderRequest, val startedAt: Long) {
        @Volatile var acceptedBy: String? = null
        fun endsAt(node: String): Long = startedAt +
            if (acceptedBy == node) WatchReaderLimits.ACCEPTED_REQUEST_TIMEOUT_MS else WatchReaderLimits.REQUEST_TIMEOUT_MS
    }

    /** The window of each request being sent or waited for; [onReaderAccepted] can change only one it finds here. */
    private val readerWindows = ConcurrentHashMap<String, ReaderWindow>()

    private val readerTitleWrites = Mutex()
    private val readerTitleEpoch = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var readerTitlePhone: String? = null
    @Volatile private var readerTitleScope: String? = null
    @Volatile private var readerBodyScope: String? = null
    private val bodyGeneration = java.util.concurrent.atomic.AtomicLong()
    /** The order of this Watch's one alert slot per conversation, shared by [receivedFinals] and [onReplyAlert]; one Phone and account at a time. */
    internal val alertOrder by lazy {
        com.rumi.hermesvoice.core.notify.ReplyAlertOrder(localStore) {
            val phone = readerTitlePhone; val account = readerBodyScope
            if (phone == null || account == null) null else "$phone|$account"
        }
    }
    private val receivedFinals by lazy {
        WatchFinalIntake(this, {
            val phone = readerTitlePhone; val account = readerBodyScope
            if (phone == null || account == null) null else phone to account
        }, { presence.isVisible(it) }, { note -> _reader.update { it.copy(sessions = it.sessions.copy(alertNotice = note)) } }, { ids ->
            _reader.update { state -> state.copy(sessions = state.sessions.copy(rows = state.sessions.rows.map { if(it.id in ids) it.copy(unread = true) else it })) }
            saveReaderTitles()
            loadSessions() // Retire older list requests before reading the Phone's receive/read knowledge.
        }, { replyLedger.isHandled(it) })
    }
    private val READER_TITLES_KEY = "reader_session_titles_v1"
    /** R99 (Owner94): every message this Watch showed, under the Phone and its stable account (see [WatchMessageArchive]). */
    private val messageArchive by lazy { WatchMessageArchive(java.io.File(noBackupFilesDir, "messages_v1")) }
    private val recentBodies by lazy {
        com.rumi.hermesvoice.core.sessions.RecentBodies(localStore, "reader_bodies_v1", {
            val phone = readerTitlePhone
            val account = readerBodyScope
            if (phone == null || account == null) null else "$phone|$account"
        }, scope, messageArchive, {
            val phone = readerTitlePhone
            val account = readerTitleScope
            if (phone == null || account == null) null else "$phone|$account"
        }) {
            // R124 (R121 F03): the Watch's auxiliary status says a refused write ([storageFailed]); nothing is hidden or resent.
            _storageFailed.value = true
            _reader.update { it.copy(sessions = it.sessions.copy(notice = SAVE_FAILURE)) }
        }
    }

    private val _storageFailed = MutableStateFlow(false)

    /** R124 (R121 F03): this Watch's disk refused to keep something it showed: said at the end of the conversation list ([SAVE_FAILURE]) until
     *  a delete of the saved chats succeeds. */
    val storageFailed: StateFlow<Boolean> = _storageFailed

    /** R124 (R121 F17): the Live transcript this Watch showed, per Phone and stable account, apart from [messageArchive] (see [WatchLiveMirror]). */
    private val liveMirror by lazy { WatchLiveMirror(java.io.File(noBackupFilesDir, "live_mirror_v1")) }
    private val liveMirrorWrites = Mutex()

    /**
     * R124 (R121 F10): conversations whose shown history is one run down to what this Watch stored (restored from its own disk, and every
     * newest page since met it): their older rows come from this Watch's disk before the Phone is asked, also without the Phone.
     */
    private val olderOnDisk = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** Only last-known display metadata; no prompts, aliases, previews, history or auth material. */
    private fun hydrateReaderTitles() {
        runCatching {
            val saved = JSONObject(localStore.getString(READER_TITLES_KEY) ?: return)
            if (saved.optInt("v") != 1) return
            val phone = saved.getString("phone").takeIf { it.isNotBlank() && it.length <= 256 } ?: return
            val scope = saved.getString("scope").takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return
            val data = saved.getJSONArray("rows")
            if (data.length() > WatchReaderLimits.MAX_SESSIONS) return
            val rows = (0 until data.length()).map { i ->
                val row = data.getJSONObject(i)
                val id = row.getString("id")
                require(com.rumi.hermesvoice.core.voice.DestinationAllowlist.isValidSessionId(id))
                ReaderSessionRow(id, row.getString("title").take(WatchReaderLimits.MAX_TITLE_CHARS), "", "",
                    row.optDouble("last_active", 0.0).takeIf { it.isFinite() } ?: 0.0, row.optBoolean("unread"))
            }.distinctBy { it.id }
            readerTitlePhone = phone
            readerTitleScope = scope
            readerBodyScope = saved.optString("body_scope").takeIf { it.matches(Regex("[a-f0-9]{64}")) }?:scope
            _reader.value = _reader.value.copy(sessions = ReaderSessionsState(rows, LoadStatus.READY,
                notice = if (rows.isEmpty()) null else "Saved conversations"))
        }
    }

    /** Immediate state/request fence; the small disk clear is serialized off the main thread. */
    private fun invalidateReaderTitles(phone: String? = readerTitlePhone, scope: String? = null, clearState: Boolean = true) {
        bodyGeneration.incrementAndGet()
        receivedFinals.invalidate()
        recentBodies.invalidate()
        olderOnDisk.clear()
        readerTitlePhone = phone
        readerTitleScope = scope
        readerBodyScope = scope
        val epoch = readerTitleEpoch.incrementAndGet()
        if (clearState) {
            readerTargets.clear()
            readerWindows.clear()
            updateReader { WatchReaderState(surface = ReaderSurface.SESSIONS) }
        }
        this.scope.launch(Dispatchers.IO) {
            readerTitleWrites.withLock {
                if (readerTitleEpoch.get() != epoch) return@withLock
                val ok = try { localStore.commitString(READER_TITLES_KEY, "{}") }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                if (!ok) Log.w(TAG, "Reader title invalidation was not saved")
            }
        }
    }

    /** A capability/query result is an observed Phone node, not proof of its Hermes account. */
    private fun observeReaderPhone(node: String) {
        if (readerTitlePhone != null && readerTitlePhone != node) invalidateReaderTitles(phone = node)
        else readerTitlePhone = node
    }

    private fun saveReaderTitles() {
        val phone = readerTitlePhone ?: return
        val namespace = readerTitleScope ?: return // old peer: no invented endpoint/account binding
        val bodyNamespace = readerBodyScope
        val epoch = readerTitleEpoch.incrementAndGet()
        val rows = _reader.value.sessions.rows.take(WatchReaderLimits.MAX_SESSIONS)
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                readerTitleWrites.withLock {
                    if (readerTitleEpoch.get() != epoch) return@withLock null
                    val saved = JSONObject().put("v", 1).put("phone", phone).put("scope", namespace)
                        .put("body_scope",bodyNamespace?:JSONObject.NULL)
                        .put("rows", JSONArray().apply { rows.forEach {
                            put(JSONObject().put("id", it.id).put("title", it.title.take(WatchReaderLimits.MAX_TITLE_CHARS))
                                .put("last_active", it.lastActive).put("unread", it.unread))
                        } })
                    try { localStore.commitString(READER_TITLES_KEY, saved.toString()) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                }
            }
            if (ok == false && readerTitleEpoch.get() == epoch) updateReader {
                it.copy(sessions = it.sessions.copy(error = "cache_not_saved", notice = "List not saved for next start"))
            }
        }
    }

    /**
     * Phone-told conversation moves ([onNavigation]) are applied only for a request this Watch started and only while the user has
     * not navigated since. In memory only, like the selection itself.
     */
    internal val navigationGuard = WatchNavigationGuard()

    @Volatile private var player: MediaPlayer? = null
    private var playing: PlayRequest? = null
    private var playingNode: String? = null
    private var playerStartAttempted = false
    private var progressJob: Job? = null

    // ACK transport owns separate, bounded CPU holds, never the current speaker's hold.
    // Tokens (not turn IDs) keep concurrent/duplicate acknowledgements independently owned.
    private val playedAckHolds by lazy { WakeHolds(AndroidWakeLocks(this, "HermesVoice:ack"), SystemClock::elapsedRealtime) }
    private val pendingPlayedAcks = mutableSetOf<Any>()

    /** A channel already admitted before local Stop loses receive authority, even for Phone turns. */
    @Volatile internal var playbackStopGeneration: Long = 0L
        private set

    /** Elapsed-realtime millis when Watch playback last ended (wake-phrase cooldown). */
    @Volatile var lastPlaybackEndedAtMs: Long = 0L
        private set

    private lateinit var replica: WatchSettingsReplica

    /** Device-local choices of this Watch (not the Phone-owned voice settings): the background opt-in. */
    val localStore: KeyValueStore by lazy { PrefsStore(getSharedPreferences(DeviceLocalFlags.WATCH_PREFERENCES, Context.MODE_PRIVATE)) }

    /** CPU wake locks, one per reason and each with a timeout (see [WakeHolds]). */
    val holds: WakeHolds by lazy { WakeHolds(AndroidWakeLocks(this), SystemClock::elapsedRealtime) }

    /** The one voice runtime (wake phrase, recorder, background session); created with the process, on the main thread. */
    lateinit var voice: WatchVoiceRuntime
        private set

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) FieldTrace.current?.background()
    }

    /** Creating a channel again renames it: this is how a language change reaches the system's notification settings. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        WatchVoiceService.createChannel(this)
        WatchReplyAlertNotifier.createChannel(this)
    }

    override fun onCreate() {
        super.onCreate()
        AndroidFieldTrace.install(this, DiagSource.WATCH)
        diagJournal.attach()
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_SETTINGS, null)
        replica = WatchSettingsReplica(stored)
        // Durable migration: a copy from before the wake-location selector (or an unreadable one) is rewritten once.
        if (stored != null && stored != replica.current.toJson()) prefs.edit().putString(KEY_SETTINGS, replica.current.toJson()).apply()
        _settings.value = replica.current
        FieldTrace.current?.event("private_applied", "value" to replica.current.privateAudio, "revision" to replica.current.revision)
        hydrateReaderTitles()
        // A final intake can commit before an unrelated title writer. Recover its own binding,
        // but never cross an explicit title-clear tombstone or replace a known newer scope.
        if (readerTitlePhone == null && localStore.getString(READER_TITLES_KEY) == null) runCatching {
            val saved = JSONObject(localStore.getString(WatchFinalIntake.KEY) ?: "{}")
            val phone = saved.optString("phone").takeIf { it.isNotBlank() && it.length <= 256 }
            val account = saved.optString("scope").takeIf { it.matches(Regex("[a-f0-9]{64}")) }
            if (phone != null && account != null) { readerTitlePhone = phone; readerBodyScope = account }
        }
        WatchVoiceService.createChannel(this)
        WatchReplyAlertNotifier.createChannel(this)
        hydrateOwedFailure()
        voice = WatchVoiceRuntime(this)
        if (account()?.purgePending == true) retryAccountWork()
        // The Phone's reachability is kept current by the platform's own capability events (no polling before a window).
        runCatching {
            Wearable.getCapabilityClient(this).addListener(
                CapabilityClient.OnCapabilityChangedListener { info -> setPhoneReachable(info.nodes.firstOrNull { it.isNearby }?.id) },
                WatchLinkPaths.CAPABILITY_PHONE,
            )
        }.onFailure { Log.w(TAG, "capability listener unavailable: ${it.javaClass.simpleName}") }
        // Live ON is this process's normal condition: a process Android created asks for its resident, with no microphone type while hidden and no media. A refusal is said.
        if (_settings.value.watchLiveEnabled) live.syncResident()
        scope.launch {
            withTimeoutOrNull(3_000) {
                phoneNode()?.let { refreshProactiveAccount(it, exact = false) }
            }
        }
    }

    /** The Phone's retained word on its account for Live. Saved, so a new process knows it; an older item changes nothing. */
    private data class RetainedAccount(val item: com.rumi.hermesvoice.core.watchlink.LiveAccountItem,
                                       val node: String?, val purgePending: Boolean,
                                       val verifiedScope: String?, val verifiedBody: String?)
    @Volatile private var retainedAccount: RetainedAccount? = null
    private var accountLoaded = false
    private var accountWriteFailed = false
    private var accountRetry: Job? = null

    @Synchronized private fun account(): RetainedAccount? {
        if (!accountLoaded) {
            accountLoaded = true
            val raw = localStore.getString(LIVE_ACCOUNT_KEY)
            val item = raw?.let { com.rumi.hermesvoice.core.watchlink.LiveAccountItem.parse(it) }
            if (raw != null && item != null) {
                val json = JSONObject(raw)
                retainedAccount = RetainedAccount(item, (json.opt("node") as? String)?.takeIf(String::isNotBlank),
                    json.optBoolean("purge_pending"), (json.opt("verified_scope") as? String) ?: item.scope,
                    (json.opt("verified_body") as? String) ?: item.bodyScope)
            }
        }
        return retainedAccount
    }

    private fun saveAccount(): Boolean {
        val current = account() ?: return false
        val encoded = JSONObject(current.item.toJson()).put("node", current.node).put("purge_pending", current.purgePending)
            .put("verified_scope", current.verifiedScope).put("verified_body", current.verifiedBody)
        accountWriteFailed = !runCatching { localStore.commitString(LIVE_ACCOUNT_KEY, encoded.toString()) }.getOrDefault(false)
        return !accountWriteFailed
    }

    private fun retryAccountWork() {
        if (accountRetry?.isActive == true) return
        accountRetry = scope.launch {
            while (accountWriteFailed || account()?.purgePending == true) {
                delay(500)
                reconcileAccount()
            }
        }
    }

    private fun reconcileAccount(): Boolean {
        val current = account() ?: return false
        if (current.purgePending) {
            // Keep a durable posting fence while older private notification content remains.
            saveAccount()
            if (!replyNotifier.dismissProactive()) { retryAccountWork(); return false }
            retainedAccount = current.copy(purgePending = false)
        }
        val ok = saveAccount()
        if (!ok) retryAccountWork()
        return ok
    }

    fun applyLiveAccount(json: String) {
        val item = com.rumi.hermesvoice.core.watchlink.LiveAccountItem.parse(json) ?: return
        acceptLiveAccount(item, null)
    }

    private fun acceptLiveAccount(item: com.rumi.hermesvoice.core.watchlink.LiveAccountItem, node: String?): Boolean {
        val previous = account()
        if (previous != null && (item.seq < previous.item.seq ||
                (item.seq == previous.item.seq && item != previous.item))) return false
        val source = node ?: previous?.node
        val scoped = item.signedIn && item.scope != null && item.bodyScope != null
        val changed = previous != null && scoped && previous.verifiedBody != null &&
            (item.scope != previous.verifiedScope || item.bodyScope != previous.verifiedBody ||
                (previous.node != null && source != previous.node))
        val next = RetainedAccount(item, source, previous?.purgePending == true || changed || !item.signedIn,
            if (scoped) item.scope else previous?.verifiedScope, if (scoped) item.bodyScope else previous?.verifiedBody)
        if (next == previous && !accountWriteFailed && !next.purgePending) return true
        retainedAccount = next
        val request = playing
        if (request?.proactiveBodyScope != null && !playbackAccountCurrent(request, playingNode))
            stopPlayback("proactive account revoked")
        // Retained account authority applies to ordinary Live even with no capability
        // discovery or durable write. The newest in-memory sequence authorizes no old call.
        live.accountChanged()
        return reconcileAccount()
    }
    /** The latest accepted retained word, including one whose durable write needs retry. */
    internal val phoneSignedIn: Boolean get() = account()?.item?.signedIn ?: true

    /**
     * Offers a Phone-owned settings snapshot to the replica: an invalid one (bad type, NaN, out of
     * range, unknown mode) is rejected whole, a stale or equal-revision one is ignored.
     */
    fun applySettings(json: String) {
        val result = replica.offer(json)
        val current = replica.current
        if (result == ReplicaUpdate.APPLIED) {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SETTINGS, current.toJson()).apply()
            val liveRevoked = _settings.value.watchLiveEnabled && !current.watchLiveEnabled
            _settings.value = current
            FieldTrace.current?.event("private_applied", "value" to current.privateAudio, "revision" to current.revision)
            Log.i(TAG, "voice settings applied revision=${current.revision} wake_location=${current.wakeLocation} watch_live=${current.watchLiveEnabled}")
            if (liveRevoked && ::voice.isInitialized) voice.onLiveModeRevoked()
            live.settingsChanged()
            // The Phone's headset is the only output now: what plays here stops (the Phone is told it was not played).
            if (current.privateAudio) stopPlayback(PRIVATE_HEADSET)
        }
        // Whatever was offered (applied, stale or invalid), the Phone is told what this Watch really holds: the revision and whether it
        // refuses to play. A send is best effort and bounded; without a receipt the Phone claims nothing about the Watch.
        val receipt = PrivateAudioReceipt(current.revision, current.privateAudio)
        scope.launch {
            val node = phoneNode() ?: return@launch
            try {
                withTimeoutOrNull(PROGRESS_SEND_MS) {
                    Wearable.getMessageClient(this@WatchApp).sendMessage(node, WatchLinkPaths.PRIVATE_AUDIO, receipt.toJson().toByteArray(Charsets.UTF_8)).await()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        Log.i(TAG, "settings $result revision=${current.revision} wake_location=${current.wakeLocation} " +
            "watch_listens=${current.watchWakeEnabled} phone_standby=${current.phoneBackgroundWakeEnabled} " +
            "watch_standby=${current.watchBackgroundWakeEnabled} phone_screen_off=${current.phoneBackgroundWakeScreenOffEnabled} " +
            "watch_screen_off=${current.watchBackgroundWakeScreenOffEnabled} watch_auto_navigate=${current.watchAutoNavigateToRouted} vad_silence_s=${current.vadSilenceSeconds} haptics=${current.hapticsEnabled}")
    }

    private val _phoneReachable = MutableStateFlow<Boolean?>(null)

    /** Whether a nearby Phone advertising the app capability is reachable; null until first checked. */
    val phoneReachable: StateFlow<Boolean?> = _phoneReachable

    suspend fun refreshPhoneReachable() {
        setPhoneReachable(phoneNode())
    }

    /** Whether the Phone is reachable now; each time it becomes reachable, the "not sent" states it owes this Watch are asked for. */
    private fun setPhoneReachable(node: String?) {
        if (node != null) observeReaderPhone(node)
        val before = _phoneReachable.value
        _phoneReachable.value = node != null
        if (node != null && before != true) {
            scope.launch {
                refreshProactiveAccount(node, exact = false)
                receivedFinals.recover()
                if (_reader.value.sessions.pendingReqId == null) loadSessions()
            }
            // Owed failure states are node-bound. Their sync must not wait for retained account data.
            scope.launch {
                runCatching {
                    withTimeoutOrNull(PROGRESS_SEND_MS) {
                        Wearable.getMessageClient(this@WatchApp).sendMessage(node, WatchLinkPaths.STATE_SYNC, ByteArray(0)).await()
                    }
                }
            }
        }
    }

    /** The Phone's "not sent" states this Watch owes the person a look at, and those already shown (durable, checked commits). */
    private val failureInbox by lazy { com.rumi.hermesvoice.core.watchlink.WatchFailureInbox(localStore) }

    private val _owedFailure = MutableStateFlow<com.rumi.hermesvoice.core.watchlink.WatchFailureInbox.Owed?>(null)

    /** The oldest "not sent" state not yet shown on screen, with its exact request id; null when nothing is owed. */
    val owedFailure: StateFlow<com.rumi.hermesvoice.core.watchlink.WatchFailureInbox.Owed?> = _owedFailure.asStateFlow()

    /** Reads what the durable inbox still owes the screen (also after the app was recreated). */
    fun hydrateOwedFailure() {
        _owedFailure.value = failureInbox.pending().firstOrNull()
    }

    /**
     * The screen showed the owed failure [turnId] (resumed activity, status text composed). Only now is it settled, durably, and only
     * when that is saved is the Phone acknowledged, to the Phone node it came from.
     */
    fun onFailureDisplayed(turnId: String) {
        val entry = failureInbox.pending().firstOrNull { it.turnId == turnId } ?: return hydrateOwedFailure()
        val saved = failureInbox.displayed(turnId)
        hydrateOwedFailure()
        if (saved) acknowledgeFailure(turnId, entry.source)
    }

    private fun acknowledgeFailure(turnId: String, sourceNodeId: String?) {
        scope.launch {
            val node = sourceNodeId ?: phoneNode() ?: return@launch
            runCatching {
                withTimeoutOrNull(PROGRESS_SEND_MS) {
                    Wearable.getMessageClient(this@WatchApp).sendMessage(node, WatchLinkPaths.STATE_ACK, TurnStateMessage(turnId, "ack", "", true).encode()).await()
                }
            }
        }
    }

    private suspend fun lookUpPhone(): String? =
        Wearable.getCapabilityClient(this).getCapability(WatchLinkPaths.CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE)
            .await().nodes.firstOrNull { it.isNearby }?.id

    private suspend fun phoneNode(): String? = runCatching { lookUpPhone() }.getOrNull()

    /**
     * One Data Layer call as a value. A Task that was itself cancelled throws a CancellationException although this coroutine is still
     * active (a transport failure, not ours to propagate); but when THIS coroutine was cancelled that is thrown at once, even if the Task
     * had already failed, so a cancelled refresh never goes on to publish a failure or send again.
     */
    private suspend fun <T> dataLayerCall(call: suspend () -> T): Result<T> = try {
        Result.success(call()).also { currentCoroutineContext().ensureActive() }
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(error)
    }

    /**
     * One reader Data Layer call ([dataLayerCall]) whose LOCAL wait ends with what is left of the request's first window ([leftMs]); null
     * when it ended unresolved. That is neither a failure nor a success of the call: the handed-off Task is not cancelled and may still
     * complete, unobserved.
     */
    private suspend fun <T> readerCall(leftMs: Long, call: suspend () -> T): Result<T>? =
        if (leftMs <= 0) null else withTimeoutOrNull(leftMs) { dataLayerCall(call) }

    private data class VoiceSelection(val target: String?, val revision: Long, val account: String?, val phone: String?)
    private val voiceSelections = LinkedHashMap<String, VoiceSelection>()
    private var voiceSelectionRevision = 0L
    private val VOICE_SELECTION_CHANGED = "Not sent: the Watch conversation selection or sign-in changed. Try again"

    private fun voiceSelection() = VoiceSelection(_reader.value.selectedSessionId, voiceSelectionRevision, readerBodyScope, readerTitlePhone)

    internal fun liveSelection(phone: String): WatchLiveSelection {
        val selection = voiceSelection()
        val account = selection.account.takeIf { selection.phone == phone }
        return WatchLiveSelection(selection.target.takeIf { account != null }, selection.revision, account)
    }

    fun newTurn(trigger: TurnTrigger): String? {
        val turnId = UUID.randomUUID().toString()
        val started = runCatching { _talk.update { it.startRecording(turnId, trigger) } }.map { turnId }.getOrNull()
        if (started == null && _talk.value.phase == WatchPhase.WAITING && _talk.value.earlier.size >= WatchTalkState.MAX_EARLIER) {
            // The bound is reached: said on screen, not dropped silently. Nothing already waiting is touched.
            _talk.update { it.copy(line = WatchTalkState.TOO_MANY) }
        }
        return started
            ?.also {
                diag.record(DiagCode.WATCH_RECORDING, DiagOrigin.WATCH, it, n = _talk.value.waitingCount)
                unstoppedLocalTurns += it
                voiceSelections[it] = voiceSelection()
                while (voiceSelections.size > WatchTalkState.MAX_EARLIER + 2) voiceSelections.remove(voiceSelections.keys.first())
                navigationGuard.onTurnStarted(it)
                // A later reply playing now stops ("busy", not played): the Phone plays it again after the recording.
                LaterPlaybackGuard.onRecordingStarted(playing)?.let { busy -> finishPlayback(ok = false, error = busy) }
            }
    }

    /**
     * This Watch is recording a request (push-to-talk or after the wake phrase), about to (a wake
     * phrase was heard: its claim or recorder handoff is pending, and playback would cancel it), or
     * sending one the Phone has not taken yet: a later reply is refused as busy (once the Phone has
     * the request, its orchestrator holds later replies until that request is answered).
     */
    private fun recordingNow(): Boolean = _talk.value.phase == WatchPhase.RECORDING || _talk.value.phase == WatchPhase.SENDING ||
        (::voice.isInitialized && (voice.capturing || voice.wakeEpisodePending))

    fun discard(reason: String) {
        _talk.value.turnId?.let(voiceSelections::remove)
        _talk.update { it.recordingDiscarded(reason) }
    }

    /** Updates the prompt of the capture in progress. */
    fun cue(line: String) = _talk.update { it.recordingCue(line) }

    /** Uploads the finished recording to the reachable Phone node that advertises the app capability. */
    fun upload(turnId: String, trigger: TurnTrigger, wav: ByteArray, wakeClaimId: String? = null) {
        val claimId = wakeClaimId?.takeIf { trigger == TurnTrigger.WAKE_PHRASE }
        // Recording ended, but the claim is this Watch's until the Phone has answered the turn.
        claimId?.let { keepClaimInTransit(it, turnId, wav.size) }
        send(turnId, WatchTurnUpload(turnId, trigger, WatchTurnUpload.MIME_WAV, wav, claimId, target = voiceSelections[turnId]?.target,
            selectionGeneration = navigationGuard.generationFor(turnId), captureAccount = voiceSelections[turnId]?.account))
    }

    /** Confirms an in-flight selected turn only to the Phone and account it was captured for. */
    internal fun confirmVoiceSelection(node: String, bytes: ByteArray) {
        val query = runCatching { JSONObject(bytes.decodeToString()) }.getOrNull() ?: return
        if (query.has(WatchLiveSelection.CHECK_CONTROL)) {
            if (!live.confirmsSelection(node, query)) return
        } else {
            val captured = voiceSelections[query.optString("turn")] ?: return
            if (captured.target == null || captured != voiceSelection() || captured.phone != node ||
                captured.account != query.optString("account") || captured.target != query.optString("target")) return
        }
        val nonce = query.optString("nonce")
        if (nonce.length != 36) return
        scope.launch {
            runCatching {
                Wearable.getMessageClient(this@WatchApp).sendMessage(node, WatchLinkPaths.VOICE_SELECTION_CONFIRMED, nonce.encodeToByteArray()).await()
            }
        }
    }

    /** Sends a wake-phrase request the recognizer already heard (no second utterance was recorded). */
    fun uploadRecognized(turnId: String, request: String, wakeClaimId: String? = null) {
        wakeClaimId?.let { keepClaimInTransit(it, turnId, request.length) }
        send(turnId, WatchTurnUpload.recognized(turnId, request, wakeClaimId, target = voiceSelections[turnId]?.target,
            selectionGeneration = navigationGuard.generationFor(turnId), captureAccount = voiceSelections[turnId]?.account))
    }

    // ── wake arbitration ("Both") ────────────────────────────────────────────────────────────

    /** Receives the Phone's verdicts (claim id, verdict); set by the visible activity. */
    @Volatile var wakeVerdictListener: ((String, ClaimVerdict) -> Unit)? = null

    /** Told when the Phone admitted a wake request (its count, that request's claim); set by the visible activity. */
    @Volatile var wakeEpochListener: ((Long, String) -> Unit)? = null

    /** How many wake requests the Phone has answered, as far as this Watch knows; a window carries the value it opened with. */
    @Volatile var wakeEpoch: Long = 0L
        private set

    /** The epoch each granted claim was granted at, until its request is answered. */
    private val grantedEpochs = ConcurrentHashMap<String, Long>()

    /** One ordered sender: a claim's release can never overtake the claim (see [WakeClaimSender]). */
    private val claimSender by lazy {
        WakeClaimSender(scope, ::phoneNode,
            send = { node, bytes -> Wearable.getMessageClient(this@WatchApp).sendMessage(node, WatchLinkPaths.WAKE_CLAIM, bytes).await() },
            log = { Log.i(TAG, it) })
    }

    /**
     * Asks the Phone for, renews or releases the wake claim. The Phone is the only coordinator; if
     * it cannot be reached nothing comes back and the wake flow fails closed on its timer.
     */
    fun sendWakeClaim(message: WakeClaimMessage) = claimSender.offer(message)

    /** Keeps the claim of a request that is on its way to the Phone until the Phone answers that turn. */
    private val transit = WakeClaimTransit(SystemClock::elapsedRealtime,
        renew = { sendWakeClaim(WakeClaimMessage(WakeClaimMessage.Op.RENEW, it)) },
        release = { sendWakeClaim(WakeClaimMessage(WakeClaimMessage.Op.RELEASE, it)) },
        onLost = { turnId, reason ->
            Log.w(TAG, "wake claim lost in transit turn=${turnId.take(12)} reason=$reason")
            _talk.update { if (it.turnId == turnId) it.sendFailed("Couldn't confirm with the phone. Say it again") else it }
        })
    private var transitJob: Job? = null

    private fun keepClaimInTransit(claimId: String, turnId: String, bytes: Int) {
        transit.begin(claimId, turnId, WakeContract.transitLimitMs(bytes))
        Log.i(TAG, "wake claim ${claimId.take(10)} kept for turn=${turnId.take(12)} until the phone answers")
        if (transitJob?.isActive == true) return
        transitJob = scope.launch {
            while (transit.active) {
                delay(WakeContract.CLAIM_RENEW_MS)
                transit.tick()
            }
        }
    }

    fun onWakeVerdict(sourceNodeId: String, bytes: ByteArray) {
        val verdict = WakeVerdictMessage.decode(bytes) ?: return
        if (!claimSender.accepts(verdict.claimId, sourceNodeId)) {
            Log.w(TAG, "wake verdict ignored ${verdict.claimId.take(10)} (not pending from this node)")
            return
        }
        if (verdict.epoch >= 0) {
            wakeEpoch = verdict.epoch
            if (verdict.verdict == ClaimVerdict.GRANTED) {
                if (grantedEpochs.size >= 8) grantedEpochs.clear()
                grantedEpochs[verdict.claimId] = verdict.epoch
            }
        }
        if (verdict.verdict != ClaimVerdict.GRANTED) {
            claimSender.forget(verdict.claimId)
            grantedEpochs.remove(verdict.claimId)
        }
        Log.i(TAG, "wake verdict ${verdict.claimId.take(10)} ${verdict.verdict} epoch=${verdict.epoch}")
        transit.onVerdict(verdict.claimId, verdict.verdict)
        wakeVerdictListener?.invoke(verdict.claimId, verdict.verdict)
    }

    /** The Phone's count of answered wake requests (data item, read on resume and when it changes). */
    fun applyWakeEpoch(json: String) {
        val item = WakeEpochItem.parse(json) ?: return
        wakeEpoch = item.epoch
        Log.i(TAG, "wake epoch ${item.epoch}")
        wakeEpochListener?.invoke(item.epoch, item.claimId)
    }

    /** Debug QA only (set from WatchActivity in debuggable builds): how long every upload waits first, to model a slow link. */
    @Volatile var qaUploadDelayMs = 0L

    /** Uploads that have not reached the link yet, and why one of them was stopped. */
    private val uploads = ConcurrentHashMap<String, Job>()
    private val uploadStops = ConcurrentHashMap<String, String>()

    /**
     * Process-lifetime denial identities: a delayed reply has no finite lifetime in the protocol,
     * so no cap, TTL or LRU may silently reauthorize a stopped turn. Service/reconnect/recreation
     * never clears this set. It grows with stopped identities and is NOT persisted across process death.
     */
    private val stoppedTurns = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** All local turns since Stop, including older WAITING turns no longer in the talk UI. */
    private val unstoppedLocalTurns = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** Legitimate received response identities survive completion, including nonlocal Phone turns. */
    private val unstoppedResponseTurns = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /**
     * Stop (visible or hidden): recordings on their way to the link
     * are withdrawn (their wake claims given back), and the turn the Watch was waiting on is
     * dropped here, so nothing of it is played later.
     */
    fun cancelPendingUploads(reason: String) {
        // Invalidate in-flight channel reads before any teardown can clear their turn identity.
        playbackStopGeneration++
        val turnId = _talk.value.turnId
        val earlier = _talk.value.earlier
        stoppedTurns += unstoppedLocalTurns + unstoppedResponseTurns + uploads.keys + listOfNotNull(turnId, playing?.turnId) + earlier
        // Safe to clear only after every identity moved to permanent process-lifetime denial.
        unstoppedLocalTurns.clear()
        unstoppedResponseTurns.clear()
        navigationGuard.onStopped()
        voiceSelections.clear()
        transit.cancel()
        transitJob?.cancel()
        transitJob = null
        grantedEpochs.clear()
        uploads.forEach { (id, job) ->
            uploadStops[id] = reason
            job.cancel()
        }
        diag.record(DiagCode.WATCH_STOPPED, DiagOrigin.WATCH, n = earlier.size + (if (turnId != null) 1 else 0))
        // This Watch's Stop is global for its own requests: the current one and every one still waiting for its reply.
        _talk.update { it.stopped(reason) }
        tellPhoneStopped(listOfNotNull(turnId) + earlier)
        if (turnId != null) Log.i(TAG, "turn ${turnId.take(12)} stopped on the watch reason=$reason waiting_stopped=${earlier.size}")
    }

    /** Asks the Phone to play the finished turn's existing reply again. The Phone reports the outcome in its next state for that turn. */
    fun replayReply() {
        val turnId = _talk.value.replayTurnId ?: return
        _talk.update { it.replayRequested() }
        scope.launch {
            val node = phoneNode()
            val sent = node != null && runCatching {
                Wearable.getMessageClient(this@WatchApp).sendMessage(node, WatchLinkPaths.REPLAY, ReplayRequest(turnId).encode()).await()
            }.isSuccess
            if (!sent) _talk.update { if (it.replayTurnId == null && it.line == WatchTalkState.REPLAY_REQUESTED) it.copy(replayTurnId = turnId, line = "Phone not reachable - try again") else it }
        }
    }

    /** Tells the Phone that these requests of this Watch were stopped (best effort): it stops them too, wherever they are. */
    private fun tellPhoneStopped(turnIds: List<String>) {
        if (turnIds.isEmpty()) return
        scope.launch {
            val node = phoneNode() ?: return@launch
            turnIds.forEach { id ->
                runCatching {
                    Wearable.getMessageClient(this@WatchApp)
                        .sendMessage(node, WatchLinkPaths.CANCEL, TurnStateMessage(id, "cancel", "", false).encode()).await()
                }
            }
        }
    }

    private fun send(turnId: String, upload: WatchTurnUpload) {
        _talk.update { if (it.turnId == turnId) it.sending() else it }
        holds.acquire(HoldReason.TRANSFER, WakeContract.transitLimitMs(upload.audio.size))
        // Registered before it runs, so its own end always finds (and removes) its entry.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val failure = runCatching {
                if (qaUploadDelayMs > 0) {
                    Log.i(TAG, "qa slow transfer: turn=${turnId.take(12)} waits $qaUploadDelayMs ms (debug builds only)")
                    delay(qaUploadDelayMs)
                }
                val phone = phoneNode() ?: throw PhoneUnreachableException()
                val captured = voiceSelections[turnId] ?: error(VOICE_SELECTION_CHANGED)
                val current = voiceSelection()
                if ((captured.account != null && captured.account != current.account) ||
                    (captured.phone != null && captured.phone != phone) ||
                    (captured.target != null && (captured != current || captured.account == null || captured.phone == null))) {
                    error(VOICE_SELECTION_CHANGED)
                }
                navigationGuard.onUploadNode(turnId, phone)
                val channels = Wearable.getChannelClient(this@WatchApp)
                val channel = channels.openChannel(phone, WatchLinkPaths.turnPath(turnId)).await()
                val output = channels.getOutputStream(channel).await()
                val frame = upload.toFrame().encode()
                withContext(Dispatchers.IO) { output.use { it.write(frame); it.flush() } }
            }.exceptionOrNull()
            val stopped = if (failure != null) uploadStops.remove(turnId) else null
            val transfer = DiagWatchTransfer.record(diag, turnId, failure, userStopped = stopped != null)
            if (failure == null) {
                Log.i(TAG, "upload sent turn=${turnId.take(12)} trigger=${upload.trigger} kind=" +
                    (if (upload.recognizedText != null) "recognized_request" else "wav") + " bytes=${upload.audio.size}")
            } else {
                Log.w(TAG, "upload failed: ${stopped ?: transfer?.cause?.wire}")
                transit.onTransferFailed(turnId)
                voiceSelections.remove(turnId)
                val line = if (failure.message == VOICE_SELECTION_CHANGED) VOICE_SELECTION_CHANGED else transfer?.status
                _talk.update { if (it.turnId == turnId) it.sendFailed(stopped ?: line ?: "Couldn't send to the phone") else it }
            }
            uploads.remove(turnId)
            if (uploads.isEmpty()) holds.release(HoldReason.TRANSFER)
        }
        uploads[turnId] = job
        job.start()
    }

    /** One user-started diagnostics export on the Phone asks for this Watch's events: answered to that node only, once, bounded. */
    fun onDiagRequest(sourceNodeId: String, data: ByteArray, pathSchema: Int) {
        if (DiagWire.decodeRequestAny(data)?.first != pathSchema) return
        val response = runCatching { diagResponder.answer(data) }.getOrNull() ?: return
        scope.launch {
            runCatching {
                withTimeoutOrNull(DIAG_SEND_MS) {
                    Wearable.getMessageClient(this@WatchApp).sendMessage(sourceNodeId, WatchLinkPaths.DIAG_RESPONSE, response).await()
                }
            }
        }
    }

    /**
     * The Phone's state for a request. A "not sent" end is kept as owed (durably) until the screen reports it was shown, then it is
     * settled and acknowledged to [sourceNodeId] (the Phone node it came from); a repeat of a shown one is only acknowledged again,
     * a repeat of one not yet shown is shown again. The Phone keeps owing it until it is acknowledged.
     */
    fun onPhoneState(message: TurnStateMessage, sourceNodeId: String? = null) {
        val failure = message.terminal && WatchTalkState.isRetainedFailure(message.detail)
        if (!failure) return applyPhoneState(message)
        when (failureInbox.receive(message.turnId, message.detail, sourceNodeId)) {
            com.rumi.hermesvoice.core.watchlink.WatchFailureInbox.Receipt.SHOWN_AND_SAVED -> acknowledgeFailure(message.turnId, sourceNodeId)
            com.rumi.hermesvoice.core.watchlink.WatchFailureInbox.Receipt.SHOWN_NOT_SAVED -> Unit
            com.rumi.hermesvoice.core.watchlink.WatchFailureInbox.Receipt.OWED -> {
                applyPhoneState(message)
                hydrateOwedFailure()
            }
        }
    }

    private fun applyPhoneState(message: TurnStateMessage) {
        Log.i(TAG, "phone state turn=${message.turnId.take(12)} stage=${message.stage} terminal=${message.terminal}")
        val ownTurn = message.turnId == _talk.value.turnId || message.turnId in _talk.value.earlier
        // The Phone answered this turn: its wake claim was used up (or, if the turn ended there, is given back).
        transit.onPhoneState(message.turnId, message.terminal)?.let { claimId ->
            val granted = grantedEpochs.remove(claimId)
            if (!message.terminal) {
                // Admitted: one more answered wake request, which this Watch's next window must know.
                if (granted != null && wakeEpoch == granted) wakeEpoch = granted + 1
                claimSender.forget(claimId)
            }
        }
        _talk.update { it.onPhoneState(message) }
        // A finished Watch turn may have added messages to the conversation being read, or created
        // a new conversation: re-read both through the Phone.
        if (message.terminal && ownTurn) {
            voiceSelections.remove(message.turnId)
            refreshSelected()
            loadSessions()
        }
    }

    // ── haptics ──────────────────────────────────────────────────────────────────────────────

    /**
     * One haptic from [WatchHapticPolicy], with its exact waveform (the platform "tick" effect played
     * ~100 ms on the emulator, far from the confirmed 10 ms step). On API 33+ it carries the policy's
     * usage: hardware feedback for recording start/end, touch feedback for scroll steps. No flag
     * bypasses Do Not Disturb or the user's vibration settings; older APIs use the default attributes.
     * Recording start/end timing is decided by [com.rumi.hermesvoice.core.watchlink.CaptureCoordinator],
     * never by button intent.
     */
    fun haptic(event: HapticEvent) {
        if (!_settings.value.hapticsEnabled) return
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            } ?: return
            if (!vibrator.hasVibrator()) return
            val effect = VibrationEffect.createWaveform(WatchHapticPolicy.patternFor(event).timings(), -1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val usage = when (WatchHapticPolicy.usageFor(event)) {
                    HapticUsage.HARDWARE_FEEDBACK -> VibrationAttributes.USAGE_HARDWARE_FEEDBACK
                    HapticUsage.TOUCH -> VibrationAttributes.USAGE_TOUCH
                }
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(usage))
            } else {
                vibrator.vibrate(effect)
            }
        }
    }

    /** A short status line shown only while nothing is recording, sending or playing. */
    fun notice(line: String) = _talk.update { if (it.canArmWakePhrase) it.copy(line = line) else it }

    // ── conversation reader ──────────────────────────────────────────────────────────────────

    /** Saved READY (even empty) is not a current Phone read. Keep an existing request's custody. */
    fun refreshSessionTitlesOnResume() {
        if (_reader.value.sessions.pendingReqId == null) loadSessions()
    }

    fun loadSessions() {
        val reqId = newRequestId()
        updateReader { it.requestSessions(reqId) }
        dispatch(ReaderRequest(reqId, ReaderKind.SESSIONS, progress = true))
    }

    /** Handled arrival alerts of this Watch (bounded, durable, device-local): one alert per identity, even across a restart. */
    private val replyLedger by lazy { ReplyAlertLedger(localStore) }
    private val replyNotifier by lazy { WatchReplyAlertNotifier(this) }

    /** A conversation is "opened" only when it is the one shown on the chat surface AND the Watch app is in the foreground. */
    val presence: ConversationPresence by lazy {
        ConversationPresence().also {
            // Its stacked alerts go only once the conversation's history was read successfully again.
            it.onOpened = { id -> dismissAfterVisibleRead(id, fresh = true) }
        }
    }

    /**
     * The history of [sessionId] (the selected conversation) was read again and the read succeeded; waits until no read of it is pending
     * (a newer request that replaces the pending one is waited for too), else asks for one. Bounded.
     */
    private val openingReads = java.util.concurrent.atomic.AtomicLong()

    private fun dismissAfterVisibleRead(sessionId: String, fresh: Boolean) {
        val opening = openingReads.incrementAndGet()
        val generation = presence.generation
        if (!presence.isVisible(sessionId)) return
        // A return to CHAT/foreground must not reuse a request of an earlier opening.
        if (fresh) refreshSelected()
        scope.launch {
            if (readVisibleHistory(sessionId) && openingReads.get() == opening) {
                presence.ifVisible(sessionId, generation) {
                    if (openingReads.get() == opening) replyNotifier.dismissConversation(sessionId)
                }
            }
        }
    }

    private suspend fun readVisibleHistory(sessionId: String): Boolean {
        if (_reader.value.selectedSessionId != sessionId || !presence.isVisible(sessionId)) return false
        if (_reader.value.historyFor(sessionId)?.pendingReqId == null) refreshSelected()
        if (_reader.value.historyFor(sessionId)?.pendingReqId != null) {
            withTimeoutOrNull(WatchReaderLimits.ACCEPTED_REQUEST_TIMEOUT_MS + READ_WAIT_SLACK_MS) {
                _reader.first { it.selectedSessionId != sessionId || it.historyFor(sessionId)?.pendingReqId == null }
            } ?: return false
        }
        if (_reader.value.selectedSessionId != sessionId || !presence.isVisible(sessionId)) return false
        val history = _reader.value.historyFor(sessionId)
        return history != null && history.status == com.rumi.hermesvoice.core.watchlink.LoadStatus.READY && history.error == null
    }

    private fun updateReader(change: (WatchReaderState) -> WatchReaderState) {
        val before = _reader.value.selectedSessionId
        _reader.update(change)
        if (before != _reader.value.selectedSessionId) voiceSelectionRevision++
        syncPresence()
        syncFixedPoll()
    }

    // ── the fixed readers (the Phone's records, mirrored in memory only) ─────────────────────

    @Volatile private var inForeground = false
    internal val isInForeground: Boolean get() = inForeground
    private var fixedPoll: Job? = null

    /** The Live record grows while it is being read: one bounded re-read at a time, only while it is on screen with the app in front. A reader never touches a call. */
    private fun syncFixedPoll() {
        val wanted = inForeground && _reader.value.fixed?.kind == FixedReader.LIVE
        if (!wanted) { fixedPoll?.cancel(); fixedPoll = null; return }
        if (fixedPoll?.isActive == true) return
        fixedPoll = scope.launch {
            while (true) {
                delay(FIXED_POLL_MS)
                refreshFixed()
            }
        }
    }

    /** Opening a fixed entry clears the ordinary selection and preempts a pending routed move. An active Watch Live continues. */
    fun openFixedReader(kind: FixedReader) {
        navigationGuard.onUserNavigation()
        val reqId = newRequestId()
        liveMirrorShown = false
        val selectionCleared = _reader.value.selectedSessionId != null
        updateReader { it.openFixedFromList(kind, reqId) }
        if (selectionCleared) live.selectionChanged()
        Log.i(TAG, "fixed reader opened kind=${kind.wire} selection_cleared=$selectionCleared")
        // R124 (R121 F17): without the Phone, what this Watch kept of the Live transcript is shown instead.
        if (kind == FixedReader.LIVE) restoreLiveMirror(reqId)
        dispatch(ReaderRequest(reqId, ReaderKind.of(kind)))
    }

    fun closeFixedReader() {
        updateReader { it.closeFixed() }
        loadSessions()
    }

    fun refreshFixed() {
        val reqId = newRequestId()
        var request: ReaderRequest? = null
        updateReader { state ->
            val next = state.refreshFixed(reqId)
            request = next?.fixed?.let { ReaderRequest(reqId, ReaderKind.of(it.kind)) }
            next ?: state
        }
        request?.let(::dispatch)
    }

    fun loadFixedOlder() {
        // C136 (audit129 A05): the Live reader shows what this Watch kept (its Phone could not be reached): older pages come from its own disk.
        if (liveMirrorShown && _reader.value.fixed?.kind == FixedReader.LIVE) { loadLiveMirrorOlder(); return }
        val reqId = newRequestId()
        var request: ReaderRequest? = null
        updateReader { state ->
            val next = state.slidFixedOlder().requestFixedOlder(reqId)
            request = next?.fixed?.let { ReaderRequest(reqId, ReaderKind.of(it.kind), offset = it.history.nextOlderOffset) }
            next ?: state
        }
        request?.let(::dispatch)
    }

    /** The Phone and stable account whose Live transcript this Watch may show now; null when either is not known. */
    private fun liveMirrorKey(): String? {
        val phone = readerTitlePhone ?: return null
        val account = readerTitleScope ?: return null
        return "$phone|$account"
    }

    /**
     * R124 (R121 F17): the Live transcript this Watch kept for the last Phone and account it knew, shown when this open's own read could not
     * reach the Phone ([LoadStatus.OFFLINE]): a Phone that can be reached answers for its current account itself, so a transcript kept for
     * another account is never shown while it is asked. Read off the main thread; nothing records, plays or starts Live.
     */
    private fun restoreLiveMirror(reqId: String) {
        val key = liveMirrorKey() ?: return
        val generation = bodyGeneration.get()
        scope.launch {
            val settled = _reader.first { state -> state.fixed?.takeIf { it.kind == FixedReader.LIVE }?.history?.pendingReqId != reqId }
            val open = settled.fixed?.takeIf { it.kind == FixedReader.LIVE } ?: return@launch
            if (open.history.status != LoadStatus.OFFLINE || open.history.messages.isNotEmpty()) return@launch
            // C136 (audit129 A05): the newest rows the reader holds in memory, read from only the segments they are in; older ones page in
            // from this Watch's disk ([loadLiveMirrorOlder]) as far back as it kept, with no 200-row bound on what can be reached.
            val saved = withContext(Dispatchers.IO) { liveMirrorWrites.withLock { liveMirror.page(key, 0, WatchReaderLimits.MAX_MESSAGES_PER_SESSION) } } ?: return@launch
            if (saved.rows.isEmpty() || bodyGeneration.get() != generation || liveMirrorKey() != key) return@launch
            var shown = false
            updateReader { state ->
                val now = state.fixed?.takeIf { it.kind == FixedReader.LIVE } ?: return@updateReader state
                val history = now.history
                if (history.messages.isNotEmpty() || history.status != LoadStatus.OFFLINE) return@updateReader state
                shown = true
                state.copy(fixed = now.copy(history = history.copy(messages = saved.rows, nextOlderOffset = saved.rows.size, hasOlder = saved.hasOlder)))
            }
            if (shown) liveMirrorShown = true
            Log.i(TAG, "live transcript restored on this watch rows=${saved.rows.size}")
        }
    }

    /** C136 (A05): the open Live reader shows rows this Watch kept ([restoreLiveMirror]) because its Phone could not be reached. */
    @Volatile private var liveMirrorShown = false

    /**
     * C136 (audit129 A05): the next older page of the Live transcript from this Watch's own disk, while the reader shows what it kept: the same
     * pending-request steps as a Phone read (one at a time, the in-memory window bounded), read off the main thread from only the segments of
     * that page. Nothing is asked of the Phone, recorded, played or started; another account's record is never read (its key is the Phone and
     * account this Watch last knew).
     */
    private fun loadLiveMirrorOlder() {
        val key = liveMirrorKey() ?: return
        val generation = bodyGeneration.get()
        val reqId = newRequestId()
        var offset = -1
        updateReader { state ->
            val next = state.slidFixedOlder().requestFixedOlder(reqId)
            offset = next?.fixed?.history?.nextOlderOffset ?: -1
            next ?: state
        }
        if (offset < 0) return
        scope.launch {
            val saved = withContext(Dispatchers.IO) { liveMirrorWrites.withLock { liveMirror.page(key, offset, WatchReaderLimits.MAX_PAGE_MESSAGES) } }
            if (saved == null || bodyGeneration.get() != generation || liveMirrorKey() != key || !liveMirrorShown) {
                updateReader { it.onSendFailed(reqId) }
                return@launch
            }
            val page = ReaderResponse(reqId, ReaderKind.LIVE, true, scope = key.substringAfter('|'), messages = saved.rows, offset = offset,
                nextOffset = offset + saved.rows.size, hasOlder = saved.hasOlder && saved.rows.isNotEmpty())
            updateReader { state ->
                val merged = state.onResponse(page)
                // Still this Watch's own copy: the reader keeps saying its Phone could not be reached.
                merged.fixed?.takeIf { it.kind == FixedReader.LIVE && it.history.pendingReqId == null && state.fixed?.history?.pendingReqId == reqId }
                    ?.let { merged.copy(fixed = it.copy(history = it.history.copy(status = LoadStatus.OFFLINE, error = ReaderError.OFFLINE))) } ?: merged
            }
        }
    }

    /** R124 (R121 F17): a Live page the Phone answered for this Watch's current account is kept on this Watch's own disk, off the main thread. */
    private fun keepLiveMirror(node: String, response: ReaderResponse, older: Boolean) {
        val account = response.scope ?: return
        if (readerTitlePhone != node || readerTitleScope != account) return
        val key = "$node|$account"
        val generation = bodyGeneration.get()
        val page = response.messages.toList()
        val hidden = response.hidden.mapTo(HashSet()) { it.rowId }
        val hasOlder = response.hasOlder
        scope.launch(Dispatchers.IO) {
            val saved = liveMirrorWrites.withLock {
                if (bodyGeneration.get() != generation) return@withLock true
                liveMirror.put(key, page, hidden, older, hasOlder)
            }
            if (!saved) {
                Log.w(TAG, "storage notice kind=live_mirror")
                _storageFailed.value = true
                _reader.update { it.copy(sessions = it.sessions.copy(notice = SAVE_FAILURE)) }
            }
        }
    }

    /** R124 (R121 F10): the open fixed record with room for one more older page: at the in-memory bound its newest rows leave memory. */
    private fun WatchReaderState.slidFixedOlder(): WatchReaderState {
        val open = fixed ?: return this
        if (!open.history.olderBlocked || open.history.pendingReqId != null) return this
        val kept = open.history.messages.take(WatchReaderLimits.MAX_MESSAGES_PER_SESSION - WatchReaderLimits.MAX_PAGE_MESSAGES)
        return copy(fixed = open.copy(history = open.history.copy(messages = kept)))
    }

    private fun syncPresence() {
        val state = _reader.value
        presence.setShown(state.selectedSessionId?.takeIf { state.surface == ReaderSurface.CHAT })
    }

    fun onForeground(foreground: Boolean) {
        inForeground = foreground
        syncFixedPoll()
        syncPresence()
        presence.setForeground(foreground)
        if (foreground) { receivedFinals.recover(); live.syncResident() }
    }

    fun contentDisplayed(id: String, messages: List<ReaderMessageRow>) = receivedFinals.displayed(id, messages)
    fun onSessionFinalReceipt(node: String, bytes: ByteArray) = receivedFinals.acknowledged(node, bytes)

    fun onSessionFinals(node: String, bytes: ByteArray) {
        if (bytes.size > 60_000) return
        val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
        if (json.optInt("v") != 1) return
        val rows = json.optJSONArray("finals") ?: return
        receivedFinals.receive(node, json.optString("scope"), (0 until minOf(rows.length(),100)).map { rows.getJSONObject(it) })
    }

    /**
     * The Phone says a final answer for this Watch arrived without audio ([ReplyAlertMessage]): this Watch alone shows the alert
     * (local-only; the Phone showed none). A repeat of the same identity does nothing. Returns what was decided (null: not valid).
     */
    internal suspend fun applyLiveAccountFrom(node: String, json: String): Boolean {
        val item = com.rumi.hermesvoice.core.watchlink.LiveAccountItem.parse(json) ?: return false
        return acceptLiveAccount(item, node)
    }

    private suspend fun refreshProactiveAccount(node: String, exact: Boolean = true, stillCurrent: () -> Boolean = { true }): Boolean =
        runCatching {
            val uri = android.net.Uri.Builder().scheme("wear").authority(node).path(WatchLinkPaths.LIVE_ACCOUNT).build()
            val items = Wearable.getDataClient(this).getDataItems(uri).await()
            try {
                if (!stillCurrent()) return@runCatching false
                val candidates = items.filter { it.uri.host == node && it.uri.path == WatchLinkPaths.LIVE_ACCOUNT }
                    .map { com.google.android.gms.wearable.DataMapItem.fromDataItem(it).dataMap.getString("json") }
                val json = candidates.singleOrNull() ?: return@runCatching false
                // A retained item must itself be accepted under the current exact source.
                if (exact && phoneNode() != node) return@runCatching false
                if (!stillCurrent()) return@runCatching false
                val item = com.rumi.hermesvoice.core.watchlink.LiveAccountItem.parse(json) ?: return@runCatching false
                if (exact && item.signedIn && (item.scope == null || item.bodyScope == null)) {
                    // Ordinary legacy retained items still apply through their listener.
                    return@runCatching false
                }
                applyLiveAccountFrom(node, json) && stillCurrent()
            } finally { items.release() }
        }.getOrDefault(false)

    private val refusedProactive by lazy { ReplyAlertLedger(localStore, key = "proactive_refused_attempts_v1") }
    private val uncertainProactive by lazy { ReplyAlertLedger(localStore, key = "proactive_uncertain_attempts_v1") }

    internal suspend fun onProactiveAlert(node: String, bytes: ByteArray) {
        val message = com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage.decode(bytes) ?: return
        if (message.rowId <= 0 || message.attempt.isBlank() || !message.identity.endsWith("#proactive")) return
        val refusal = "${message.identity}:${message.bodyScope}:${message.attempt}"
        suspend fun ack(presented: Boolean) {
            val receipt = com.rumi.hermesvoice.core.watchlink.ProactiveAlertAck(message.identity, message.scope,
                message.bodyScope, message.attempt, presented)
            runCatching {
                withTimeoutOrNull(PROGRESS_SEND_MS) {
                    Wearable.getMessageClient(this@WatchApp).sendMessage(node,
                        WatchLinkPaths.PROACTIVE_ACK, receipt.encode()).await()
                }
            }
        }
        suspend fun refuse() {
            // A previously posted identity remains on this Watch. A refusal is an
            // irreversible no-presentation decision for this attempt, including duplicates.
            if (replyLedger.isHandled(message.identity) || uncertainProactive.isHandled(refusal) || replyNotifier.hasProactive(message.identity) != false) return
            if (!refusedProactive.isHandled(refusal)) refusedProactive.commit(refusal)
            if (refusedProactive.durablyHandled(refusal)) ack(false)
        }
        if (withTimeoutOrNull(3_000) { phoneNode() == node && refreshProactiveAccount(node) } != true) {
            android.util.Log.i("HermesProactive", "proactive_failure reason=watch_authority row_id=${message.rowId}")
            refuse()
            return
        }
        fun current() = account()?.let { it.node == node && !it.purgePending &&
            !accountWriteFailed && it.item.authorizes(message) } == true
        if (!current()) { refuse(); return }
        if (refusedProactive.isHandled(refusal)) {
            if (refusedProactive.durablyHandled(refusal)) ack(false)
            return
        }
        if (!replyLedger.isHandled(message.identity)) {
            if (replyNotifier.hasProactive(message.identity) == true) {
                replyLedger.commit(message.identity)
            } else {
                if (!replyNotifier.canShowProactive(message.quiet)) { refuse(); return }
                if (!replyLedger.begin(message.identity)) return
                var outcome = WatchReplyAlertNotifier.ProactiveResult.REFUSED
                try {
                    if (current()) outcome = replyNotifier.postProactive(message.identity, message.text, message.quiet)
                    android.util.Log.i("HermesProactive", "proactive_watch_display row_id=${message.rowId} outcome=${if (outcome == WatchReplyAlertNotifier.ProactiveResult.POSTED) "notified" else "unavailable"}")
                } finally {
                    if (outcome == WatchReplyAlertNotifier.ProactiveResult.POSTED) replyLedger.commit(message.identity)
                    else replyLedger.release(message.identity)
                }
                if (outcome == WatchReplyAlertNotifier.ProactiveResult.UNKNOWN) uncertainProactive.commit(refusal)
                if (outcome == WatchReplyAlertNotifier.ProactiveResult.REFUSED) { refuse(); return }
            }
        }
        if (current() && replyLedger.durablyHandled(message.identity)) ack(true)
    }

    suspend fun onReplyAlert(bytes: ByteArray): ReplyAlertResult? {
        val message = ReplyAlertMessage.decode(bytes) ?: return null
        val alert = ReplyAlert(message.identity, message.sessionId)
        if (replyLedger.isHandled(alert.identity)) return ReplyAlertResult.DUPLICATE
        if (!replyLedger.begin(alert.identity)) return ReplyAlertResult.NOT_SHOWN_HERE
        var spent = false
        try {
            // Refresh the real reader only for the conversation already visible; never navigate on arrival.
            // This read is independent of alert delivery: failure/timeout must not spend or suppress its identity.
            if (presence.isVisible(message.sessionId)) refreshSelected()
            // The content-free wire cannot bind this final identity to a history row. An older assistant row is not
            // positive display of the new answer: keep one deduplicated alert, even when this conversation is visible.
            // A later explicit open/read uses presence.onOpened to dismiss it only after a successful history read.
            val shown = alertOrder.direct(alert, receivedFinals.knownRow(alert.storedSessionId)) {
                // Still on screen: it was shown before a restart that lost only its record.
                replyNotifier.isShowing(alert) ||
                    if (replica.current.privateAudio) replyNotifier.show(alert, null, true) else replyNotifier.show(alert)
            }
            if (shown == ReplyAlertOrder.Post.REFUSED) return ReplyAlertResult.NOT_SHOWN_HERE
            spent = true
            // Refused earlier and passed by a newer alert of its conversation since: it never comes back over that one.
            return if (shown == ReplyAlertOrder.Post.PASSED) ReplyAlertResult.DUPLICATE else ReplyAlertResult.SHOWN_HERE
        } finally {
            if (spent) replyLedger.commit(alert.identity) else replyLedger.release(alert.identity)
        }
    }

    /** A tapped arrival alert: the conversation it names is opened like the user's own choice. */
    fun openFromReplyAlert(sessionId: String) = selectSession(sessionId)

    fun selectSession(sessionId: String) {
        live.navigationChanged()
        navigationGuard.onUserNavigation()
        val alreadyVisible = presence.isVisible(sessionId)
        openConversation(sessionId)
        if (alreadyVisible) dismissAfterVisibleRead(sessionId, fresh = false)
    }

    private fun com.rumi.hermesvoice.core.net.HistoryMessage.toReaderRow() =
        ReaderMessageRow(rowId, role, text, truncated, messageUid, timestamp, received = received)

    private fun openConversation(sessionId: String) {
        if (_reader.value.historyFor(sessionId) == null) recentBodies.load(sessionId)?.let { saved ->
            updateReader { state -> state.copy(histories = (state.histories +
                com.rumi.hermesvoice.core.watchlink.ReaderHistory(sessionId,
                    saved.page.messages.map { it.toReaderRow() },
                    nextOlderOffset = saved.page.returned, hasOlder = saved.hasOlder))
                .takeLast(WatchReaderLimits.MAX_CACHED_SESSIONS)) }
            // R124 (R121 F10): what this Watch stored is one run: its older rows come from this Watch's own disk first.
            olderOnDisk += sessionId
        }
        val reqId = newRequestId()
        updateReader { it.select(sessionId, reqId) }
        // onOpened may have synchronously replaced this with a fresh opening read.
        if (_reader.value.historyFor(sessionId)?.pendingReqId == reqId) dispatch(ReaderRequest(reqId, ReaderKind.HISTORY, sessionId))
    }

    /**
     * The Phone says a request this Watch spoke was DELIVERED to a conversation ([WatchNavigation]). With the Phone-owned option on
     * and the guard satisfied (own newest request, once, from the node it went to, no user navigation since) the conversation is
     * selected and its history requested, for the next visit: nothing is launched and the screen is not woken. A newly created
     * conversation is also fetched into the list. Returns what was decided (null: not a valid message, or the option is off).
     */
    fun onNavigation(sourceNodeId: String, bytes: ByteArray): WatchNavigationGuard.Verdict? {
        val navigation = WatchNavigation.decode(bytes) ?: return null
        if (!_settings.value.watchAutoNavigateToRouted) return null
        val verdict = navigationGuard.accept(navigation, sourceNodeId)
        Log.i(TAG, "navigation turn=${navigation.turnId.take(12)} verdict=$verdict created=${navigation.created}")
        if (verdict != WatchNavigationGuard.Verdict.APPLY) return verdict
        openConversation(navigation.sessionId)
        if (navigation.created) loadSessions()
        return verdict
    }

    fun refreshSelected() {
        val reqId = newRequestId()
        var request: ReaderRequest? = null
        updateReader { state ->
            val next = state.refreshLatest(reqId)
            request = next?.selectedSessionId?.let { ReaderRequest(reqId, ReaderKind.HISTORY, it) }
            next ?: state
        }
        request?.let(::dispatch)
    }

    /**
     * The next older rows of the selected conversation. R124 (R121 F10): with no bound on how far back: at the in-memory bound the newest
     * rows held leave memory (they stay on this Watch's disk and come back with the newest page), so the walk goes on. A conversation whose
     * shown history came from this Watch's own disk ([olderOnDisk]) takes its older rows from that disk first, off the main thread and also
     * without the Phone; only past what it kept is the Phone asked, with the same request.
     */
    fun loadOlder() {
        val reqId = newRequestId()
        var asked: com.rumi.hermesvoice.core.watchlink.ReaderHistory? = null
        updateReader { state ->
            val next = state.slidOlder().requestOlder(reqId)
            asked = next?.selectedHistory
            next ?: state
        }
        val history = asked ?: return
        val floor = history.messages.minOfOrNull { it.rowId }
        if (history.sessionId !in olderOnDisk || floor == null) {
            dispatch(ReaderRequest(reqId, ReaderKind.HISTORY, history.sessionId, offset = history.nextOlderOffset))
            return
        }
        scope.launch {
            val saved = try { recentBodies.older(history.sessionId, floor, WatchReaderLimits.MAX_PAGE_MESSAGES) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            val pending = _reader.value.pendingHistoryRequest(reqId)?.takeIf { it.sessionId == _reader.value.selectedSessionId } ?: return@launch
            val rows = saved?.page?.messages.orEmpty().filter { it.rowId < floor }.map { it.toReaderRow() }
            if (saved == null || rows.isEmpty()) {
                dispatch(ReaderRequest(reqId, ReaderKind.HISTORY, pending.sessionId, offset = pending.nextOlderOffset))
                return@launch
            }
            updateReader { state ->
                val current = state.pendingHistoryRequest(reqId) ?: return@updateReader state
                val known = current.messages.mapTo(HashSet()) { it.rowId }
                val merged = (rows.filter { it.rowId !in known } + current.messages).sortedBy { it.rowId }
                state.copy(histories = state.histories.map {
                    if (it.pendingReqId != reqId) it
                    else current.copy(messages = merged, status = LoadStatus.READY, error = null, pendingReqId = null, loadingOlder = false,
                        hasOlder = saved.hasOlder, nextOlderOffset = maxOf(current.nextOlderOffset, saved.page.returned))
                })
            }
            Log.i(TAG, "reader older rows from this watch's disk rows=${rows.size}")
        }
    }

    /** R124 (R121 F10): the selected history with room for one more older page: at the in-memory bound its newest rows leave memory. */
    private fun WatchReaderState.slidOlder(): WatchReaderState {
        val history = selectedHistory ?: return this
        if (!history.olderBlocked || history.pendingReqId != null) return this
        val kept = history.messages.take(WatchReaderLimits.MAX_MESSAGES_PER_SESSION - WatchReaderLimits.MAX_PAGE_MESSAGES)
        return copy(histories = histories.map { if (it.sessionId == history.sessionId) it.copy(messages = kept) else it })
    }

    /**
     * The left swipe, and Back or the right swipe from a history (WatchActivity): browser <-> the selected conversation's history.
     * With nothing selected on the browser nothing changes, so it returns before any side effect: an active Watch Live goes on. Any
     * real switch is reader navigation and, like selecting a conversation, ends the Watch Live locally first (accepted Hermes work goes on).
     */
    fun toggleReaderSurface() {
        if (_reader.value.surface == ReaderSurface.FIXED) return closeFixedReader()
        // Only the browser and a selected conversation's history exist: with nothing selected the browser stays.
        if (_reader.value.surface == ReaderSurface.SESSIONS && _reader.value.selectedHistory == null) return
        live.navigationChanged()
        navigationGuard.onUserNavigation()
        updateReader { it.toggleSurface() }
        if (_reader.value.surface == ReaderSurface.SESSIONS) loadSessions()
    }

    /** A fresh launcher open shows the browser; the selection, its cached history and the voice session are kept (the resume re-reads the list). */
    fun openSelector() {
        if (_reader.value.surface != ReaderSurface.SESSIONS) updateReader { it.showSurface(ReaderSurface.SESSIONS) }
    }

    fun onReaderResponse(sourceNodeId: String, bytes: ByteArray) {
        val response = ReaderResponse.decode(bytes) ?: return
        val expectedNode = readerTargets[response.reqId]
        if (expectedNode == null || expectedNode != sourceNodeId) {
            Log.w(TAG, "reader response ignored req=${response.reqId.take(12)} (not pending from this node)")
            return
        }
        if (response.part > 0) return onReaderPart(sourceNodeId, response)
        // Do not consume transport custody for a valid node's wrong kind/session/page. The
        // reducer ignores these too, but retaining the target lets the real reply or timeout settle.
        val pending = _reader.value
        when (response.kind) {
            ReaderKind.SESSIONS -> if (pending.sessions.pendingReqId != response.reqId) return
            ReaderKind.HISTORY -> {
                val history = pending.pendingHistoryRequest(response.reqId) ?: return
                if (history.sessionId != response.sessionId || history.sessionId != pending.selectedSessionId) return
                if (response.ok && response.offset != (if (history.loadingOlder) history.nextOlderOffset else 0)) return
            }
            ReaderKind.ROUTING, ReaderKind.LIVE -> {
                val open = pending.fixed?.takeIf { it.history.pendingReqId == response.reqId && ReaderKind.of(it.kind) == response.kind } ?: return
                if (response.ok && (response.scope == null || response.offset != (if (open.history.loadingOlder) open.history.nextOlderOffset else 0))) return
            }
        }
        readerTargets.remove(response.reqId, sourceNodeId)
        val storeSince = if (response.kind == ReaderKind.HISTORY) readerStoreEpochs.remove(response.reqId) else null
        val bodyNamespace=response.bodyScope?:response.scope
        val changedScope = (response.scope != null && readerTitleScope != null && response.scope != readerTitleScope) ||
            (bodyNamespace!=null && readerBodyScope!=null && bodyNamespace!=readerBodyScope)
        val signedOut = response.error in setOf(ReaderError.SIGN_IN_REQUIRED, ReaderError.NOT_CONFIGURED)
        if (changedScope || signedOut) {
            invalidateReaderTitles(sourceNodeId, response.scope)
            readerBodyScope=if(signedOut) null else bodyNamespace
            if (response.kind != ReaderKind.SESSIONS) {
                if (signedOut) updateReader { it.copy(sessions = ReaderSessionsState(status = LoadStatus.ERROR, error = response.error)) }
                else loadSessions()
                return
            }
            if (response.kind == ReaderKind.SESSIONS) updateReader { it.requestSessions(response.reqId) }
        }
        if (response.scope != null) readerTitleScope = response.scope
        if (!signedOut && response.scope != null) readerBodyScope = bodyNamespace
        if (response.kind == ReaderKind.SESSIONS && response.ok && response.scope == null) {
            // A legacy peer can display its current result, but cannot authenticate a durable account namespace.
            invalidateReaderTitles(sourceNodeId, clearState = false)
        }
        // R124 (R121 F06): a history read asked for before "Delete saved chats" shows and stores nothing after it. A conversation on screen is
        // read again at once; elsewhere its next opening reads again.
        if (response.kind == ReaderKind.HISTORY && storeSince != null && storeSince != recentBodies.storeEpoch()) {
            updateReader { state -> state.copy(histories = state.histories.map {
                if (it.pendingReqId == response.reqId) it.copy(status = LoadStatus.IDLE, error = null, pendingReqId = null, loadingOlder = false) else it }) }
            Log.i(TAG, "reader history req=${response.reqId.take(12)} not shown: asked for before the saved chats were deleted")
            if (_reader.value.surface == ReaderSurface.CHAT && _reader.value.selectedSessionId == response.sessionId) refreshSelected()
            return
        }
        val asked = if (response.kind == ReaderKind.HISTORY) pending.pendingHistoryRequest(response.reqId) else null
        updateReader { it.onResponse(response) }
        if (response.kind == ReaderKind.SESSIONS && response.ok) {
            response.removedSessionIds.forEach { recentBodies.evict(it) }
            response.sessions.forEach { recentBodies.eligible(it.id) }
            receivedFinals.remove(response.removedSessionIds.toSet())
            receivedFinals.eligible(response.sessions.map { it.id }.toSet())
        }
        if (response.ok && response.scope != null) receivedFinals.receive(sourceNodeId, bodyNamespace, response.finals)
        if (asked != null && response.ok && !asked.loadingOlder) {
            // R124 (R121 F10): a newest page that does not meet the rows shown leaves rows above the stored ones unread: older rows of this
            // conversation then come from the Phone, which reads that gap first.
            val shown = asked.messages.mapTo(HashSet()) { it.rowId }
            if (response.messages.none { it.rowId in shown }) olderOnDisk -= asked.sessionId
        }
        if (response.kind == ReaderKind.HISTORY && response.ok && response.scope != null && asked != null) {
            val epoch = bodyGeneration.get()
            // R124 (R121 F10/F11): older pages are kept too, and the rows the Phone names hidden leave this Watch's disk by their identity.
            val page = com.rumi.hermesvoice.core.net.HistoryPage(response.sessionId!!,
                response.messages.map { com.rumi.hermesvoice.core.net.HistoryMessage(it.rowId, it.role, it.text, it.timestamp, it.truncated, it.messageUid, finishReason = if(it.received) null else "nonfinal") },
                response.nextOffset, suppressed = response.hidden)
            val current = {
                bodyGeneration.get() == epoch && readerTitlePhone == sourceNodeId && readerTitleScope == response.scope && readerBodyScope==bodyNamespace
            }
            if (asked.loadingOlder) recentBodies.rememberOlder(page, response.hasOlder, storeSince, current)
            else recentBodies.remember(page, response.hasOlder, storeSince, current)
        }
        if (response.kind == ReaderKind.LIVE && response.ok && response.scope != null) {
            // C136 (A05): the Phone answers again: its pages, not this Watch's copy, are shown from here on.
            liveMirrorShown = false
            keepLiveMirror(sourceNodeId, response, older = pending.fixed?.history?.loadingOlder == true)
        }
        if (response.kind == ReaderKind.HISTORY && response.error == ReaderError.NOT_OWNED) {
            recentBodies.invalidate()
            updateReader { it.copy(sessions = it.sessions.copy(rows = it.sessions.rows.filterNot { row -> row.id == response.sessionId })) }
            saveReaderTitles()
        } else if (response.kind == ReaderKind.SESSIONS && response.ok) saveReaderTitles()
        // A conversation turned out to be gone: reload the browser so it cannot be tapped again.
        if (_reader.value.sessions.stale) loadSessions()
        Log.i(TAG, "reader ${response.kind.wire} req=${response.reqId.take(12)} ok=${response.ok} error=${response.error} " +
            "sessions=${response.sessions.size} messages=${response.messages.size} has_older=${response.hasOlder}")
    }

    /**
     * The Phone app says it holds exactly the request it names ([ReaderAccepted]). Only from the node that request went to, only for the
     * same id, kind, conversation and page while it is still the pending one, and only inside its first window: that request may then be
     * answered until [WatchReaderLimits.ACCEPTED_REQUEST_TIMEOUT_MS] after its first try. Anything else changes nothing.
     */
    fun onReaderAccepted(sourceNodeId: String, bytes: ByteArray) {
        val accepted = ReaderAccepted.decode(bytes) ?: return
        val window = readerWindows[accepted.reqId] ?: return
        val elapsed = SystemClock.elapsedRealtime() - window.startedAt
        if (readerTargets[accepted.reqId] != sourceNodeId || !accepted.matches(window.request) || !readerRequestPending(window.request) ||
            elapsed >= WatchReaderLimits.REQUEST_TIMEOUT_MS) return
        window.acceptedBy = sourceNodeId
        Log.i(TAG, "reader accepted kind=${accepted.kind.wire} elapsed_ms=$elapsed")
    }

    /**
     * A list part of the pending read from the node it went to ([ReaderResponse.part]): shown at once, the read stays open and its
     * transport custody stays. Only for the account the Watch already shows (a different one waits for the settling answer, which
     * invalidates); it is not saved here, though another display-saving callback ([saveReaderTitles]) may persist the merged same-account
     * rows, display-only. It counts as the Phone app answering inside the first window.
     */
    private fun onReaderPart(sourceNodeId: String, response: ReaderResponse) {
        val bodyNamespace = response.bodyScope ?: response.scope
        if (response.kind != ReaderKind.SESSIONS || !response.ok || response.scope == null || _reader.value.sessions.pendingReqId != response.reqId) return
        if ((readerTitleScope != null && readerTitleScope != response.scope) || (readerBodyScope != null && readerBodyScope != bodyNamespace)) return
        readerWindows[response.reqId]?.let { window ->
            if (window.acceptedBy == null && SystemClock.elapsedRealtime() - window.startedAt < WatchReaderLimits.REQUEST_TIMEOUT_MS) window.acceptedBy = sourceNodeId
        }
        readerTitleScope = response.scope
        readerBodyScope = bodyNamespace
        updateReader { it.onPart(response) }
        Log.i(TAG, "reader part kind=${response.kind.wire} part=${response.part} rows=${response.sessions.size}")
    }

    private fun readerRequestPending(request: ReaderRequest): Boolean {
        val pending = _reader.value
        if (request.kind == ReaderKind.SESSIONS) return pending.sessions.pendingReqId == request.reqId
        if (request.kind == ReaderKind.ROUTING || request.kind == ReaderKind.LIVE) return pending.fixed?.history?.pendingReqId == request.reqId
        val selected = pending.selectedSessionId ?: return false
        return pending.pendingHistoryRequest(request.reqId)?.sessionId == selected
    }

    /**
     * Sends a read request to the Phone. A failed Data Layer call proves nothing about whether the Phone got the message, so a call that
     * failed for a TRANSIENT typed reason, or a missing Phone node, is sent again with the same id after 1 s and then 2 s, and only while
     * it is still the pending request and the ONE original 15 s window (counted from the first try, lookups and sends included) has not
     * closed. A final failure (sign-in, access, security, protocol, size, cancellation, anything unrecognised) is shown at once. The retries
     * already spent travel with the request so the Phone continues the same allowance and the whole refresh makes at most two. A request
     * the Phone received is never sent again here: the Phone owns its dashboard retries and coalesces a repeated id. A sent request waits
     * for its answer until the window closes; when the Phone app accepted it inside that window ([onReaderAccepted]) the wait runs to the
     * bounded accepted window instead, and a stalled accepted read still ends as timed out. The local waits for the lookup and the send
     * themselves end with the first window ([readerCall]): a lookup still unresolved then is a read not sent; a send still unresolved has
     * an unknown delivery and is never sent again.
     */
    private fun dispatch(request: ReaderRequest) {
        if (request.kind == ReaderKind.HISTORY) readerStoreEpochs[request.reqId] = recentBodies.storeEpoch()
        scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            val elapsedMs = { SystemClock.elapsedRealtime() - startedAt }
            val window = ReaderWindow(request, startedAt)
            currentCoroutineContext()[Job]?.invokeOnCompletion { readerWindows.remove(request.reqId, window) }
            var retries = 0
            while (true) {
                val lookup = readerCall(WatchReaderLimits.REQUEST_TIMEOUT_MS - elapsedMs()) { lookUpPhone() }
                if (lookup == null) {
                    // No Phone was found inside the first window: nothing was sent.
                    updateReader { it.onSendFailed(request.reqId) }
                    return@launch
                }
                val node = lookup.getOrNull()
                var failure = "no_phone"
                if (node == null) {
                    _phoneReachable.value = false
                    if (lookup.isFailure && !ReaderSendAdmission.transient(lookup.exceptionOrNull()!!)) {
                        updateReader { it.onSendFailed(request.reqId) }
                        return@launch
                    }
                } else {
                    if (!readerRequestPending(request)) return@launch
                    if (elapsedMs() >= WatchReaderLimits.REQUEST_TIMEOUT_MS) {
                        updateReader { it.onSendFailed(request.reqId) }
                        return@launch
                    }
                    val changedPhone = readerTitlePhone != null && readerTitlePhone != node
                    observeReaderPhone(node)
                    if (changedPhone) {
                        if (request.kind != ReaderKind.SESSIONS) { loadSessions(); return@launch }
                        updateReader { it.requestSessions(request.reqId) }
                    }
                    readerTargets[request.reqId] = node
                    readerWindows[request.reqId] = window
                    val wire = request.copy(retriesUsed = retries).encode()
                    val sent = readerCall(WatchReaderLimits.REQUEST_TIMEOUT_MS - elapsedMs()) {
                        Wearable.getMessageClient(this@WatchApp).sendMessage(node, WatchLinkPaths.READER_REQUEST, wire).await()
                    }
                    Log.i(TAG, "reader request ${request.kind.wire} req=${request.reqId.take(12)} offset=${request.offset} sent=${sent?.isSuccess ?: "unknown"}")
                    // A send whose local wait ended unresolved has an unknown delivery, and one the Phone app already accepted or answered
                    // needs none: neither is sent again, and the read waits out its own window keeping whatever the Phone sent.
                    if (sent == null || sent.isSuccess || window.acceptedBy == node) {
                        while (true) {
                            val left = window.endsAt(node) - SystemClock.elapsedRealtime()
                            if (left <= 0) break
                            delay(left)
                        }
                        if (readerTargets.remove(request.reqId) != null) {
                            // The Phone app accepted (or partly answered) this read: a data read that did not finish is not a missing Phone.
                            val accepted = window.acceptedBy == node
                            Log.i(TAG, "reader timeout kind=${request.kind.wire} accepted=$accepted elapsed_ms=${elapsedMs()}")
                            updateReader { if (accepted) it.onIncomplete(request.reqId) else it.onTimeout(request.reqId) }
                        }
                        return@launch
                    }
                    readerTargets.remove(request.reqId)
                    if (!ReaderSendAdmission.transient(sent.exceptionOrNull()!!)) {
                        updateReader { it.onSendFailed(request.reqId) }
                        return@launch
                    }
                    failure = "send_refused"
                }
                val wait = ReadRetryBudget.LOCAL_DELAYS_MS.getOrNull(retries)
                if (wait == null || elapsedMs() + wait >= WatchReaderLimits.REQUEST_TIMEOUT_MS) {
                    updateReader { it.onSendFailed(request.reqId) }
                    return@launch
                }
                retries += 1
                Log.i(TAG, "reader request ${request.kind.wire} retry=$retries/${ReadRetryBudget.MAX_RETRIES} cause=$failure wait_ms=$wait")
                delay(wait)
                if (!readerRequestPending(request)) return@launch
                if (elapsedMs() >= WatchReaderLimits.REQUEST_TIMEOUT_MS) {
                    updateReader { it.onSendFailed(request.reqId) }
                    return@launch
                }
            }
        }
    }

    private fun newRequestId(): String = "rd-" + UUID.randomUUID().toString()

    /**
     * Debuggable QA only (see WatchActivity): synthetic, content-free reader rows applied through the
     * same request-id reducer as Phone responses, without the Data Layer. It exercises the reader UI
     * (bubbles, scrolling, bezel, follow-latest) on an unpaired Watch; it proves nothing about transport.
     * The first call opens a fixture conversation with rows up to [newest]; later calls add newer rows.
     */
    fun seedReaderForQa(count: Int, newest: Long) {
        val sessionId = "qa-fixture-1"
        val sessionsReq = newRequestId()
        val rows = (1..3).map { ReaderSessionRow("qa-fixture-$it", "QA fixture $it", "qa$it", "synthetic rows", 0.0) }
        updateReader { it.requestSessions(sessionsReq).onResponse(ReaderResponse(sessionsReq, ReaderKind.SESSIONS, ok = true, sessions = rows)) }
        val reqId = newRequestId()
        val opening = _reader.value.selectedSessionId != sessionId
        val first = if (opening) newest - count + 1 else newest - 4
        val messages = (first..newest).map { ReaderMessageRow(it, if (it % 2 == 0L) "assistant" else "user", "QA row $it: synthetic reader fixture text", false) }
        updateReader { state ->
            val requested = if (opening) state.select(sessionId, reqId) else state.refreshLatest(reqId) ?: state
            requested.onResponse(ReaderResponse(reqId, ReaderKind.HISTORY, ok = true, sessionId = sessionId, messages = messages,
                offset = 0, nextOffset = count, hasOlder = false))
        }
        Log.i(TAG, "qa reader fixture rows=${messages.size} newest=$newest opening=$opening")
    }

    // ── playback ─────────────────────────────────────────────────────────────────────────────

    private data class ScopedPlayback(val node: String, val turn: String, val scope: String, val generation: Long)
    private val stoppedScoped = LinkedHashSet<ScopedPlayback>()
    private val startedScoped = LinkedHashSet<Pair<ScopedPlayback, Int>>()
    private fun scoped(request: PlayRequest, node: String): ScopedPlayback? = request.proactiveBodyScope?.let {
        ScopedPlayback(node, request.turnId, it, requireNotNull(request.proactiveGeneration))
    }
    private fun scopedStopped(request: PlayRequest, node: String): Boolean = scoped(request, node)?.let { it in stoppedScoped } == true
    private fun fenceScoped(key: ScopedPlayback) {
        stoppedScoped += key
        while (stoppedScoped.size > 256) stoppedScoped.remove(stoppedScoped.first())
    }
    internal fun stopFromPhone(node: String, message: TurnStateMessage) {
        val body = message.proactiveBodyScope
        val run = message.proactiveGeneration
        if (body == null || run == null) {
            stopPlayback("stopped", message.turnId)
            return
        }
        val key = ScopedPlayback(node, message.turnId, body, run)
        fenceScoped(key)
        if (playing?.let { scoped(it, node) } == key && playingNode == node) stopPlayback("stopped", message.turnId)
    }

    internal fun refuseScopedFrame(node: String, turn: String, sequence: Int, body: String, generation: Long) {
        val key = ScopedPlayback(node, turn, body, generation)
        val request = PlayRequest(turn, sequence, "final", "audio/wav", byteArrayOf(),
            proactiveBodyScope = body, proactiveGeneration = generation)
        val active = playing?.let { scoped(it, node) == key && it.sequence == sequence } == true && playingNode == node
        if (active) return
        refusePlayback(request, node, "bad audio frame")
    }

    /** Source-bound channel admission: a Stop while reading cannot admit an old Phone frame later. */
    fun playReceived(request: PlayRequest, nodeId: String, receivedGeneration: Long) {
        FieldTrace.current?.clip("clip_received", request.turnId, request.sequence, "bytes" to request.audio.size)
        if (receivedGeneration != playbackStopGeneration || scopedStopped(request, nodeId)) return refusePlayback(request, nodeId, "stopped on the watch")
        if (request.proactiveBodyScope == null) {
            play(request, nodeId)
            return
        }
        scope.launch {
            if (!refreshPlaybackAccount(request, nodeId) { receivedGeneration == playbackStopGeneration } || receivedGeneration != playbackStopGeneration || scopedStopped(request, nodeId))
                refusePlayback(request, nodeId, "proactive account unavailable")
            else play(request, nodeId)
        }
    }

    private fun playbackAccountCurrent(request: PlayRequest, node: String?): Boolean =
        request.proactiveBodyScope == null || account()?.let {
            node != null && it.node == node && !it.purgePending && !accountWriteFailed &&
                it.item.signedIn && it.item.scope != null && it.item.bodyScope == request.proactiveBodyScope
        } == true

    private suspend fun refreshPlaybackAccount(request: PlayRequest, node: String, current: () -> Boolean = { true }): Boolean {
        val valid = { current() && !scopedStopped(request, node) }
        return withTimeoutOrNull(3_000) {
            valid() && phoneNode() == node && valid() && refreshProactiveAccount(node, stillCurrent = valid) &&
                valid() && playbackAccountCurrent(request, node)
        } == true
    }

    /**
     * One utterance at a time (the Phone waits for our ACK before sending the next). The utterance
     * may belong to a Phone turn: the Phone plays everything on the latest voice sender. A
     * successful `/hv/v1/played` ACK is sent only from this player's completion callback, i.e.
     * after the audio actually played; every other end (error, stop, replacement) ACKs `ok=false`.
     */
    fun play(request: PlayRequest, nodeId: String) {
        val key = scoped(request, nodeId)
        if (key != null && ((key to request.sequence) in startedScoped ||
                (playing?.let { scoped(it, nodeId) == key && it.sequence == request.sequence } == true && playingNode == nodeId))) return
        if (scopedStopped(request, nodeId) || !playbackAccountCurrent(request, nodeId)) return refusePlayback(request, nodeId, "proactive account unavailable")
        // Reject cancelled authority before touching an unrelated player, focus, speaker or hold.
        if (live.state.value.active || live.state.value.pending) return refusePlayback(request, nodeId, "Watch Live owns audio")
        if (request.turnId in stoppedTurns) return refusePlayback(request, nodeId, "stopped on the watch")
        // The Phone's headset is the only output: nothing is played here, whoever asked and whatever the reply is.
        if (replica.current.privateAudio) return refusePlayback(request, nodeId, PRIVATE_HEADSET)
        // A later reply never plays over a recording: refused as busy (not played, not failed), and what plays now goes on.
        LaterPlaybackGuard.refusal(request, recordingNow())?.let { busy -> return refusePlayback(request, nodeId, busy) }
        // Completion must not forget the authority Stop needs to revoke between utterances.
        // Invalid receive generations and cancelled/busy frames never enter this live ledger.
        unstoppedResponseTurns += request.turnId
        stopPlayback("superseded")
        diag.record(DiagCode.WATCH_PLAY_RECEIVED, DiagOrigin.WATCH, request.turnId, n = request.sequence, ms = null)
        Log.i(TAG, "play received turn=${request.turnId.take(12)} seq=${request.sequence} role=${request.role} " +
            "bytes=${request.audio.size} from=${nodeId.take(8)} own_turn=${request.turnId == _talk.value.turnId}")
        // Audio focus, as any player: not granted (a call, or a policy that silences this app) means not played.
        fun requestFocus(): Boolean =
            if (request.proactiveBodyScope == null) this@WatchApp.requestFocus()
            else runCatching { this@WatchApp.requestFocus() }.getOrDefault(false)
        if (!requestFocus()) return refusePlayback(request, nodeId, "audio focus denied")
        holds.acquire(HoldReason.PLAYBACK)
        try {
            val file = File(cacheDir, "hv-play-${request.sequence}.${if (request.mimeType.contains("wav")) "wav" else "mp3"}")
            file.writeBytes(request.audio)
            _talk.update { it.playing(request.turnId) }
            val mp = MediaPlayer()
            player = mp
            playing = request
            playbackStartedMs = SystemClock.elapsedRealtime()
            playingNode = nodeId
            playerStartAttempted = false
            mp.setAudioAttributes(playbackAttributes)
            // The player keeps the CPU awake while it plays, screen on or off.
            mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
            // A callback from a player that was already replaced must not end (or ACK) the current one.
            mp.setOnCompletionListener { if (player === it) finishPlayback(ok = true, error = "") }
            mp.setOnErrorListener { it, what, extra ->
                if (player === it) finishPlayback(ok = false, error = "watch player $what/$extra")
                true
            }
            mp.setDataSource(file.absolutePath)
            mp.setOnPreparedListener {
                if (player === it) {
                    fun startPrepared() {
                        if (player !== it) return
                        if (scopedStopped(request, nodeId) || !playbackAccountCurrent(request, nodeId)) {
                            finishPlayback(ok = false, error = "proactive account revoked")
                            return
                        }
                        playerStartAttempted = true
                        scoped(request, nodeId)?.let { key ->
                            startedScoped += key to request.sequence
                            while (startedScoped.size > 256) startedScoped.remove(startedScoped.first())
                        }
                        try { it.start() } catch (error: RuntimeException) {
                            if (request.proactiveBodyScope == null) throw error
                            finishPlayback(ok = false, error = error.javaClass.simpleName)
                            return
                        }
                        playbackStartedMs = SystemClock.elapsedRealtime()
                        FieldTrace.current?.clip("play_started", request.turnId, request.sequence)
                        Log.i(TAG, "playback started turn=${request.turnId.take(12)} seq=${request.sequence}")
                        reportProgress(it, request, nodeId)
                    }
                    if (request.proactiveBodyScope == null) startPrepared()
                    else scope.launch {
                        if (refreshPlaybackAccount(request, nodeId) { player === it } && !scopedStopped(request, nodeId)) startPrepared()
                        else if (player === it) finishPlayback(ok = false, error = "proactive account revoked")
                    }
                }
            }
            mp.prepareAsync()
        } catch (error: Exception) {
            if (playing === request) finishPlayback(ok = false, error = error.javaClass.simpleName)
            else {
                abandonFocus()
                holds.release(HoldReason.PLAYBACK)
                refusePlayback(request, nodeId, error.javaClass.simpleName)
            }
        }
    }

    /** Phone asked us to stop this turn (a newer turn took the speaker), or a new utterance replaced it. */
    fun stopPlayback(reason: String, turnId: String? = null) {
        val current = playing ?: return
        if (turnId != null && current.turnId != turnId) return
        finishPlayback(ok = false, error = reason)
    }

    /**
     * Tells the Phone where this player really is (position and duration read from it, never estimated) every few seconds
     * while this exact clip plays, so a long clip is not mistaken for a dead one. A stalled player reports the same
     * position, which the Phone does not count as progress. Ends with the playback.
     */
    private fun reportProgress(mp: MediaPlayer, request: PlayRequest, node: String) {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (player === mp && playing === request) {
                val position = runCatching { mp.currentPosition.toLong() }.getOrNull()
                val duration = runCatching { mp.duration.toLong() }.getOrNull()
                if (position != null && duration != null && duration > 0 && position in 0..duration) {
                    try {
                        withTimeoutOrNull(PROGRESS_SEND_MS) {
                            Wearable.getMessageClient(this@WatchApp)
                                .sendMessage(node, WatchLinkPaths.PLAY_PROGRESS, PlayProgress(request.turnId, request.sequence, position, duration).encode()).await()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                    }
                }
                delay(PROGRESS_INTERVAL_MS)
            }
        }
    }

    private var playbackStartedMs = 0L

    private fun finishPlayback(ok: Boolean, error: String) {
        val request = playing ?: return
        progressJob?.cancel()
        progressJob = null
        val node = playingNode
        val noEffect = !ok && !playerStartAttempted && node != null && request.proactiveBodyScope != null
        if (noEffect && node != null) scoped(request, node)?.let(::fenceScoped)
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }
        player = null
        playing = null
        playingNode = null
        abandonFocus()
        lastPlaybackEndedAtMs = SystemClock.elapsedRealtime()
        FieldTrace.current?.clip("play_ended", request.turnId, request.sequence, "ok" to ok,
            "reason" to FieldTrace.reason(ok, error), "ms" to (lastPlaybackEndedAtMs - playbackStartedMs))
        _talk.update { it.playbackEnded(request.turnId) }
        if (node == null) holds.release(HoldReason.PLAYBACK)
        else sendPlayed(request, node, ok, error, releasePlaybackHold = true, noEffect = noEffect)
    }

    /** Not played at all: the Phone is told so (it never waits for a timeout, and never takes it for played). */
    private fun refusePlayback(request: PlayRequest, nodeId: String, error: String) {
        FieldTrace.current?.clip("clip_refused", request.turnId, request.sequence, "reason" to FieldTrace.reason(false, error))
        val key = scoped(request, nodeId)
        val noEffect = key != null && (key to request.sequence) !in startedScoped
        if (noEffect && key != null) fenceScoped(key)
        sendPlayed(request, nodeId, ok = false, error = error, noEffect = noEffect)
    }

    private fun sendPlayed(request: PlayRequest, node: String, ok: Boolean, error: String, releasePlaybackHold: Boolean = false, noEffect: Boolean = false) {
        val refusal = when {
            ok -> null
            error == PlayedAck.BUSY_RECORDING || error == PRIVATE_HEADSET || error == "audio focus denied" -> DiagCause.LOCAL
            error == "stopped on the watch" -> DiagCause.CANCELLED
            else -> DiagCause.UNKNOWN
        }
        diag.record(if (ok) DiagCode.PLAYBACK_DONE else DiagCode.PLAYBACK_FAILED, DiagOrigin.WATCH, request.turnId, n = request.sequence,
            fail = if (ok) null else if (error == PlayedAck.BUSY_RECORDING) DiagFail.BUSY else refusal?.let { DiagClassify.failOf(it) } ?: DiagFail.UNKNOWN,
            stage = if (ok) null else DiagStage.PLAYBACK, cause = refusal, modality = if (ok) null else DiagModality.VOICE)
        val ackStart = SystemClock.elapsedRealtime()
        val token = Any()
        pendingPlayedAcks += token
        playedAckHolds.acquire(HoldReason.PLAYBACK, ACK_HOLD_MS)
        // Take successor CPU ownership first, then release the finished player BEFORE transport
        // can complete/reenter. The launched ACK never releases any current player's hold.
        if (releasePlaybackHold) holds.release(HoldReason.PLAYBACK)
        scope.launch {
            try {
                var sendError: Exception? = null
                val sent = try {
                    withTimeoutOrNull(ACK_HOLD_MS) {
                        Wearable.getMessageClient(this@WatchApp)
                            .sendMessage(node, WatchLinkPaths.PLAYED, PlayedAck(request.turnId, request.sequence, ok, error, noEffect).encode()).await()
                        true
                    } == true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    sendError = failure
                    false
                }
                FieldTrace.current?.clip("ack_sent", request.turnId, request.sequence, "ok" to ok,
                    "sent" to sent, "ms" to (SystemClock.elapsedRealtime() - ackStart),
                    "fail" to "timeout".takeIf { !sent && sendError == null }, error = sendError)
                Log.i(TAG, "played ack turn=${request.turnId.take(12)} seq=${request.sequence} ok=$ok" +
                    (if (ok) "" else " error=$error") + " sent=$sent")
            } finally {
                pendingPlayedAcks -= token
                if (pendingPlayedAcks.isEmpty()) playedAckHolds.release(HoldReason.PLAYBACK)
            }
        }
    }

    private val playbackAttributes: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    /** Each acquisition owns its request/listener; abandoned callbacks cannot inherit a replacement. */
    @Volatile private var focusRequest: AudioFocusRequest? = null

    private fun requestFocus(): Boolean {
        abandonFocus()
        val lost = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var acquired: AudioFocusRequest
        acquired = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(playbackAttributes)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    // Mark loss even before requestAudioFocus returns; no player exists yet then.
                    lost.set(true)
                    if (focusRequest === acquired) scope.launch {
                        // Recheck after queueing: Stop, completion or replacement may have revoked it.
                        if (focusRequest === acquired) {
                            if (playing != null) stopPlayback("audio focus lost") else abandonFocus()
                        }
                    }
                }
            }.build()
        focusRequest = acquired
        val granted = runCatching {
            getSystemService(AudioManager::class.java).requestAudioFocus(acquired) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.getOrDefault(false)
        if (!granted || lost.get() || focusRequest !== acquired) {
            if (focusRequest === acquired) abandonFocus()
            return false
        }
        return true
    }

    private fun abandonFocus() {
        val abandoned = focusRequest ?: return
        // Invalidate before calling the platform, which may synchronously or later dispatch loss.
        focusRequest = null
        runCatching { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(abandoned) }
    }

    companion object {
        private const val TAG = "HermesVoiceWatch"
        private const val PREFS = "hermes_voice_watch"
        private const val KEY_SETTINGS = "settings_json"
        private const val LIVE_ACCOUNT_KEY = "live_account_v1"
        /** The ACK error of a clip refused or stopped because the Phone's headset is the only output (never "played"). */
        const val PRIVATE_HEADSET = "private_headset"
        /** R124 (R121 F03): the Watch's auxiliary status when its disk refused to keep what it showed. */
        const val SAVE_FAILURE = "Couldn't save on this watch."
        private const val ACK_HOLD_MS = 10_000L
        private const val PROGRESS_INTERVAL_MS = 5_000L
        private const val PROGRESS_SEND_MS = 4_000L
        private const val READ_WAIT_SLACK_MS = 2_000L
        private const val DIAG_SEND_MS = 5_000L
        private const val FIXED_POLL_MS = 2_000L

        fun from(context: Context): WatchApp = context.applicationContext as WatchApp
    }
}

/** A private SharedPreferences file as the core's key-value seam. */
private class PrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun commitString(key: String, value: String): Boolean = prefs.edit().putString(key, value).commit()
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
    override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)
    override fun putInt(key: String, value: Int) { prefs.edit().putInt(key, value).apply() }
}

/** One partial wake lock per reason; every acquire carries the timeout [WakeHolds] bounded. */
class AndroidWakeLocks(context: Context, private val tagPrefix: String = "HermesVoice") : WakeLockPort {
    private val power = context.applicationContext.getSystemService(PowerManager::class.java)
    private val locks = HashMap<HoldReason, PowerManager.WakeLock>()

    @Synchronized
    override fun acquire(reason: HoldReason, timeoutMs: Long) {
        val lock = locks.getOrPut(reason) {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$tagPrefix:${reason.name.lowercase()}").apply { setReferenceCounted(false) }
        }
        lock.acquire(timeoutMs)
    }

    @Synchronized
    override fun release(reason: HoldReason) {
        locks[reason]?.takeIf { it.isHeld }?.release()
    }
}
