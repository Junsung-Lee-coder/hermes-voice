package com.rumi.hermesvoice.phone

import android.util.Log
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.ChatService
import com.rumi.hermesvoice.core.chat.ComposerDispatch
import com.rumi.hermesvoice.core.chat.DispatchedSend
import com.rumi.hermesvoice.core.chat.FailedSend
import com.rumi.hermesvoice.core.chat.PendingSend
import com.rumi.hermesvoice.core.diag.DiagClassify
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.OutgoingAttachment
import com.rumi.hermesvoice.core.notify.FinalReply
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * R124 (R121 F04): the one serialized writer of this phone's message store. Callers hand it work and return at once: no store IO or store
 * monitor is ever taken on the caller's (main) thread. Work runs in the order it was handed over, on an IO thread.
 */
internal class StoreWriter(private val scope: CoroutineScope) {
    private val work = Channel<() -> Unit>(Channel.UNLIMITED)
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    fun run(op: () -> Unit) {
        if (started.compareAndSet(false, true)) scope.launch(Dispatchers.IO) {
            for (next in work) try { next() } catch (cancelled: CancellationException) { throw cancelled } catch (error: Exception) {
                Log.w("HermesVoice", "message store work failed type=${error.javaClass.simpleName}")
            }
        }
        work.trySend(op)
    }
}

/**
 * The text requests being sent and answered, owned by the application and not by the screen that sent them: closing or recreating
 * the screen only detaches what it observes ([Screen]); the wait for the answer, its delivery (alert or merge into the open
 * conversation) and the failure of a request go on here, and a screen created later is shown what is still waiting and what failed.
 * The accepted request itself is also kept on disk by the core (AcceptedTurnStore), for a process restart.
 *
 * R102 (Owner102): a typed text request shown as a provisional bubble or a failed row is also kept on this phone's private disk
 * ([MessageArchive.KeptSend]) with its id, words and state, so a new process shows it again: an accepted one as Sent, one that ended
 * uncertain or whose process ended before any answer as not confirmed (never sent again, no Retry), a definitely unsent one with its Retry.
 * Nothing kept is ever sent again on its own; only the user's Retry under the same sign-in generation that kept it sends one again. Kept
 * requests are shown to their own account only.
 *
 * R124 (R121 F02/F03/F04/F06/F14): a request with attachments (with or without words) is kept too, with each attachment's name, type and
 * size, and this phone's temporary copy of its bytes until the conversation's own row carrying it is on this phone's disk ([archived]):
 * then the bytes go, and an answered request's record with them. Every store write runs on the [StoreWriter], never
 * on the caller's thread; a write the disk refuses is said ([PhoneApp.storageFailed]) and changes nothing of the request (it is not made
 * "not sent" and nothing is sent again). A write queued before the user's delete is not made after it. [completion] is each request's own
 * end: its outcome told to the screen and its last store write made.
 */
class TextSends(private val scope: CoroutineScope, private val app: PhoneApp? = null) {
    interface Screen {
        fun accepted(send: DispatchedSend, origin: PhoneApp.AsyncActionOrigin)
        fun finished(send: DispatchedSend, result: ChatSendResult, origin: PhoneApp.AsyncActionOrigin)
    }

    /** [active] waits in this process; [kept] are requests an earlier process left on disk (never in flight here), [unconfirmed] the ids of
     *  those whose acceptance was never confirmed. */
    class Snapshot(val active: List<PendingSend>, val failed: List<FailedSend>, val kept: List<PendingSend> = emptyList(), val unconfirmed: Set<Long> = emptySet())

    /** Request ids of this process, shared by every screen; never below a kept request's id. */
    val ids = AtomicLong(0)

    private val lock = Any()
    private val active = LinkedHashMap<Long, PendingSend>()
    private var failed: List<FailedSend> = emptyList()
    // Custody belongs to the initiating auth connection, not the screen or the session id.
    private val origins = HashMap<Long, PhoneApp.AsyncActionOrigin>()
    private var screen: Screen? = null
    /** R102: what is on disk for each request this app knows of (its account, sign-in generation, baseline and state). */
    private val records = HashMap<Long, MessageArchive.KeptSend>()
    /** R102: requests an earlier process kept, by id: none of them is in [active] or has an origin here. */
    private val restored = HashMap<Long, MessageArchive.KeptSend>()
    private val restoredPending = LinkedHashMap<Long, PendingSend>()
    /** Requests whose kept copy the user deleted while they were still in flight here: never written to disk again. */
    private val unkept = HashSet<Long>()
    /** R124: requests whose conversation row is already on this phone's disk: their local copy is not kept again. */
    private val handedOff = HashSet<Long>()
    /** R124 (R121 F06): bumped by the user's delete; a store write queued under an earlier value is not made. */
    private var deletes = 0L
    /** R124 (R121 F14): each request's own completion, newest last (bounded). */
    private val completions = object : LinkedHashMap<Long, CompletableJob>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, CompletableJob>?): Boolean = size > MAX_COMPLETIONS && eldest?.value?.isCompleted == true
    }

    init {
        app?.let { owner ->
            // C136 (audit129 A02/A04): a dismissed request stays on disk with its words but is not read or offered again here.
            val kept = runCatching { owner.messageArchive.activeSends() }.getOrDefault(emptyList()).filter { it.state != MessageArchive.DISMISSED }
            ids.set(maxOf(ids.get(), runCatching { owner.messageArchive.maxKeptId() }.getOrDefault(0L), kept.maxOfOrNull { it.id } ?: 0L))
            for (record in kept) {
                val retryable = record.state == MessageArchive.NOT_SENT
                val attachments = record.attachments.mapIndexed { index, a ->
                    // Bytes are read back only where a Retry may need them; otherwise the reference alone is shown (no download).
                    val bytes = if (retryable && a.stored) runCatching { owner.messageArchive.attachmentBytes(record.id, index) }.getOrNull() else null
                    OutgoingAttachment(a.name, a.mime, bytes ?: ByteArray(0))
                }
                val send = DispatchedSend(record.id, record.session, record.text, attachments)
                records[record.id] = record
                restored[record.id] = record
                when (record.state) {
                    MessageArchive.NOT_SENT -> failed = failed + FailedSend(send, record.reason, record.label)
                    MessageArchive.ACCEPTED, MessageArchive.DELIVERED -> restoredPending[record.id] = PendingSend(send, record.baseline, delivered = true)
                    else -> restoredPending[record.id] = PendingSend(send, record.baseline, delivered = false)
                }
            }
        }
    }

    /** R124 (R121 F14): the completion of request [id] itself (its outcome told and its last store write made); null for an unknown id. */
    fun completion(id: Long): Job? = synchronized(lock) { completions[id] }

    private fun begin(id: Long) = synchronized(lock) { completions[id] = Job() }

    /** What waits and what failed now, and from now on [screen] hears of every change (the one screen at a time). */
    fun attach(screen: Screen, current: (PhoneApp.AsyncActionOrigin) -> Boolean): Snapshot {
        // Kept requests are shown only to the signed-in account that kept them (never another account, never while signed out).
        val account = if (synchronized(lock) { restored.isEmpty() }) null else app?.let { owner -> owner.sessionListScope()?.takeIf { owner.bodyScope() != null } }
        return synchronized(lock) {
            this.screen = screen
            fun visible(id: Long) = origins[id]?.let { it.scope != null && current(it) } == true
            fun keptVisible(id: Long) = account != null && restored[id]?.stable == account
            val kept = restoredPending.values.filter { keptVisible(it.send.id) }
            Snapshot(active.values.filter { visible(it.send.id) }, failed.filter { visible(it.send.id) || keptVisible(it.send.id) },
                kept, kept.filter { !it.delivered }.map { it.send.id }.toSet())
        }
    }

    fun detach(screen: Screen) = synchronized(lock) {
        if (this.screen === screen) this.screen = null
    }

    /** C136 (audit129 A02): the user's Dismiss hides the failed request and ends its Retry; its words stay on this phone's disk (marked
     *  dismissed, never offered or sent again) until the user's own "Delete chat messages". */
    fun dismissFailed(id: Long) {
        val (dismissed, fence) = synchronized(lock) {
            failed = failed.filterNot { it.send.id == id }
            if (!active.containsKey(id)) origins.remove(id)
            restored.remove(id)
            (if (active.containsKey(id)) false else { records.remove(id); true }) to deletes
        }
        val owner = app ?: return
        if (dismissed) owner.storeWriter.run {
            if (synchronized(lock) { deletes == fence } && !owner.messageArchive.dismissSend(id)) owner.storageFailed()
        }
    }

    /** R102: kept requests of an earlier process that the conversation's own rows now carry (or the user deleted): they leave the disk. */
    fun settled(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val gone = synchronized(lock) {
            ids.filter { id -> restoredPending.remove(id) != null }.onEach { id -> restored.remove(id); records.remove(id) }
        }
        if (gone.isNotEmpty()) drop(gone)
    }

    /**
     * R124 (R121 F02): rows of [sessionId] were just kept on this phone's disk (the canonical durable copy). For a kept request they carry
     * (its own user row, after the newest row it was sent below) the temporary copies of its attachment bytes leave; its record, with each
     * attachment's name, type and size, stays as R102 keeps it (an uncertain one comes back after the process). An answered
     * ([MessageArchive.DELIVERED]) request leaves with them, and so does one Hermes accepted whose turn then failed
     * ([MessageArchive.ACCEPTED], no longer in flight here): C138 (review137 F6) its words are now on this phone's disk in the conversation's
     * own row, so a new process shows that row and not a second, provisional copy. A request that never reached Hermes is never matched.
     */
    fun archived(sessionId: String, rows: List<HistoryMessage>) {
        val owner = app ?: return
        val users = rows.filter { it.role == "user" }
        if (users.isEmpty()) return
        val gone = ArrayList<Long>()
        val stripped = ArrayList<Long>()
        val fence = synchronized(lock) {
            val matched = records.values.filter { r -> r.session == sessionId && r.state != MessageArchive.NOT_SENT && r.id !in handedOff && users.any { carries(it, r) } }
            for (r in matched) {
                handedOff += r.id
                if ((r.state == MessageArchive.DELIVERED || r.state == MessageArchive.ACCEPTED) && !active.containsKey(r.id)) {
                    records.remove(r.id); restored.remove(r.id); gone += r.id
                } else if (r.attachments.any { it.stored }) {
                    val kept = r.copy(attachments = r.attachments.map { it.copy(stored = false) })
                    records[r.id] = kept
                    if (restored.containsKey(r.id)) restored[r.id] = kept
                    stripped += r.id
                }
            }
            deletes
        }
        if (gone.isEmpty() && stripped.isEmpty()) return
        owner.storeWriter.run {
            if (gone.isNotEmpty() && !owner.messageArchive.dropSends(gone)) owner.storageFailed()
            for (id in stripped) {
                // The record first (it no longer names a copy), then the copy itself.
                val record = synchronized(lock) { records[id].takeIf { deletes == fence && id !in unkept } } ?: continue
                if (!owner.messageArchive.keepSend(record) || !owner.messageArchive.dropAttachmentCopies(id)) owner.storageFailed()
            }
        }
    }

    private fun carries(row: HistoryMessage, record: MessageArchive.KeptSend): Boolean {
        if (row.rowId <= record.baseline) return false
        val words = record.text.trim()
        return if (words.isNotEmpty()) row.text.contains(words) else record.attachments.isNotEmpty() && record.attachments.all { row.text.contains(it.name) }
    }

    /** R102: the ids still in flight in this process. */
    fun activeIds(): Set<Long> = synchronized(lock) { active.keys.toSet() }

    /** The exact request still owned by the app, including acceptance after its screen bubble is reconciled. */
    internal fun activeSend(id: Long): PendingSend? = synchronized(lock) { active[id] }

    /** R102: the user deleted this phone's stored chat messages: every kept and failed request leaves memory (the disk was cleared); a
     *  request still in flight goes on and is not written again. R124: a write queued before this is not made after it. */
    fun forgetKept() = synchronized(lock) {
        deletes += 1
        restored.clear(); restoredPending.clear(); records.clear(); handedOff.clear()
        failed = emptyList()
        origins.keys.retainAll(active.keys)
        unkept.addAll(active.keys)
    }

    fun start(chat: ChatService, pending: PendingSend, origin: PhoneApp.AsyncActionOrigin) {
        val send = pending.send
        synchronized(lock) { active[send.id] = pending; origins[send.id] = origin }
        begin(send.id)
        keep(pending, origin, MessageArchive.PENDING)
        dispatch(chat, pending, origin)
    }

    /** The application, not a possibly stale screen, owns proof that this exact send is still
     * definitively unsent. Claim once before dispatch; accepted/possibly-sent and active sends
     * have no such authority. A newly composed message has a fresh id and uses [start].
     * R102: a definitely unsent request kept by an earlier process is claimed by the user's Retry only under the sign-in generation that
     * kept it (an explicit sign-out ends it, as for a request of this process). */
    fun retry(chat: ChatService, pending: PendingSend, origin: PhoneApp.AsyncActionOrigin): Boolean {
        val send = pending.send
        val owner = synchronized(lock) {
            if (active.containsKey(send.id) || failed.none { it.send === send }) return false
            val original = origins[send.id]
            if (original != null) {
                if (original.scope == null || original.scope != origin.scope || original.wiring !== origin.wiring ||
                    original.connection != origin.connection || original.url != origin.url || original.profile != origin.profile) return false
                failed = failed.filterNot { it.send.id == send.id }
                active[send.id] = pending
                original
            } else {
                val kept = restored[send.id] ?: return false
                if (kept.state != MessageArchive.NOT_SENT || origin.scope == null || origin.scope != kept.stable || origin.namespace == null ||
                    origin.namespace != kept.generation) return false
                // An attachment whose bytes this phone no longer has cannot be sent again as it was.
                if (send.attachments.any { it.bytes.isEmpty() }) return false
                failed = failed.filterNot { it.send.id == send.id }
                restored.remove(send.id)
                active[send.id] = pending
                origins[send.id] = origin
                origin
            }
        }
        begin(send.id)
        keep(pending, owner, MessageArchive.PENDING)
        dispatch(chat, pending, owner)
        return true
    }

    /** R102/R124: the request's state on disk (its words, attachment references, id, account, sign-in generation and baseline), written by
     *  the store writer. [ifIdle]: an outcome written after the screen heard of it; a request the user has already sent again is its new
     *  attempt's. [then]: run after this write (in order), whether it was made or not. */
    private fun keep(pending: PendingSend, origin: PhoneApp.AsyncActionOrigin, state: String, failure: FailedSend? = null, ifIdle: Boolean = false,
        then: (() -> Unit)? = null) {
        val owner = app ?: run { then?.invoke(); return }
        val send = pending.send
        var copyBytes = false
        var dropNow = false
        val prepared = synchronized(lock) {
            if (send.id in unkept || (send.attachments.isEmpty() && send.text.isBlank())) null
            // [ifIdle]: an outcome written after the screen heard of it; a request the user has already sent again is its new attempt's.
            else if (ifIdle && active.containsKey(send.id)) null
            // Answered, and its conversation's own row is already on this phone's disk: nothing of it is kept any more.
            else if (state == MessageArchive.DELIVERED && send.id in handedOff) { records.remove(send.id); restored.remove(send.id); dropNow = true; null }
            else {
                val stable = origin.scope
                if (stable == null) null else {
                    val previous = records[send.id]
                    // After the handoff only the references stay: the bytes are not copied again.
                    val handed = send.id in handedOff
                    copyBytes = !handed && (previous == null || previous.attachments.any { !it.stored })
                    val attachments = send.attachments.map { MessageArchive.KeptAttachment(it.name, it.mimeType, it.bytes.size.toLong(), stored = !handed && it.bytes.isNotEmpty()) }
                    (previous ?: MessageArchive.KeptSend(send.id, stable, origin.namespace, send.sessionId, send.text, state, baseline = pending.baselineRowId))
                        .copy(state = state, reason = failure?.reason ?: "", label = failure?.label, attachments = attachments).also { records[send.id] = it } to deletes
                }
            }
        }
        owner.storeWriter.run {
            if (dropNow) {
                if (!owner.messageArchive.dropSends(listOf(send.id))) owner.storageFailed()
            } else if (prepared != null) {
                val (record, fence) = prepared
                if (synchronized(lock) { deletes == fence && send.id !in unkept }) {
                    var saved = true
                    if (copyBytes && synchronized(lock) { send.id !in handedOff })
                        send.attachments.forEachIndexed { index, a -> if (a.bytes.isNotEmpty() && !owner.messageArchive.keepAttachment(send.id, index, a.bytes)) saved = false }
                    if (!owner.messageArchive.keepSend(record)) saved = false
                    if (!saved) owner.storageFailed()
                }
            }
            then?.invoke()
        }
    }

    private fun drop(ids: List<Long>) {
        val owner = app ?: return
        owner.storeWriter.run { if (!owner.messageArchive.dropSends(ids)) owner.storageFailed() }
    }

    private fun unkeep(id: Long, then: () -> Unit) {
        val owner = app ?: return then()
        val known = synchronized(lock) { if (active.containsKey(id)) null else records.remove(id) }
        owner.storeWriter.run {
            if (known != null && !owner.messageArchive.dropSends(listOf(id))) owner.storageFailed()
            then()
        }
    }

    private fun dispatch(chat: ChatService, pending: PendingSend, origin: PhoneApp.AsyncActionOrigin) {
        val send = pending.send
        // Before launch/submit: the independent history feed can beat onAccepted.
        val input = app?.replyInput?.beginTyped(origin.namespace)
        app?.let { owner -> owner.mainScope.launch { owner.live.inputModeChanged() } }
        scope.launch {
            val result = try {
                val durable = app?.let { owner -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { owner.replyInput.persistBeforeTyped(origin.namespace, input) } } ?: true
                if (!durable) ChatSendResult.Failed("Not sent: input-mode custody could not be saved", delivery = com.rumi.hermesvoice.core.SendDelivery.NOT_SENT)
                else chat.send(send.sessionId, send.text, send.attachments, onAccepted = {
                    try {
                        app?.replyInput?.acceptedTyped(origin.namespace, input, com.rumi.hermesvoice.core.voice.OutputOwner(com.rumi.hermesvoice.core.VoiceOrigin.PHONE))
                    } finally {
                        // The submit already succeeded, even if a local observer or
                        // the input store could not record its mode change.
                        accepted(send, origin)
                        app?.let { owner -> owner.mainScope.launch { owner.live.inputModeChanged() } }
                    }
                })
            } catch (error: CancellationException) {
                app?.replyInput?.finishedTyped(origin.namespace, input, ChatSendResult.Failed("Acceptance unresolved", delivery = com.rumi.hermesvoice.core.SendDelivery.POSSIBLY_SENT))
                app?.let { owner -> owner.mainScope.launch { owner.live.inputModeChanged() } }
                synchronized(lock) { completions[send.id] }?.completeExceptionally(error)
                throw error
            } catch (error: Exception) {
                val classified = DiagClassify.of(error)
                Log.w(TAG, "send failed cause=${classified.cause.wire}")
                ChatSendResult.Failed("Acceptance uncertain; check the conversation. Do not retry this request", cause = classified.cause,
                    delivery = com.rumi.hermesvoice.core.SendDelivery.POSSIBLY_SENT)
            }.let { signInNamed(it, origin) }
            app?.replyInput?.finishedTyped(origin.namespace, input, result)
            app?.let { owner -> owner.mainScope.launch { owner.live.inputModeChanged() } }
            finished(send, result, origin)
        }
    }

    /** An unsent request whose sign-in expired under it says so, also when another request of the app found that out first: this one then
     *  fails for another reason (its input record belongs to the ended login, or its connection was closed with it). */
    private fun signInNamed(result: ChatSendResult, origin: PhoneApp.AsyncActionOrigin): ChatSendResult =
        if (result is ChatSendResult.Failed && !result.authRequired && result.delivery == com.rumi.hermesvoice.core.SendDelivery.NOT_SENT &&
            app?.signInExpired(origin) == true)
            result.copy(reason = "Hermes dashboard sign-in required", authRequired = true, cause = com.rumi.hermesvoice.core.diag.DiagCause.AUTH)
        else result

    private fun accepted(send: DispatchedSend, origin: PhoneApp.AsyncActionOrigin) {
        val (listener, pending) = synchronized(lock) {
            val updated = active[send.id]?.copy(delivered = true)?.also { active[send.id] = it }
            screen to updated
        }
        try {
            listener?.accepted(send, origin)
        } finally {
            pending?.let { keep(it, origin, MessageArchive.ACCEPTED) }
        }
    }

    private fun finished(send: DispatchedSend, result: ChatSendResult, origin: PhoneApp.AsyncActionOrigin) {
        val failure = ComposerDispatch.failure(send, result)
        val (listener, was) = synchronized(lock) {
            val pending = active.remove(send.id)
            failure?.let { failed = ComposerDispatch.withFailed(failed.filterNot { f -> f.send.id == send.id }, it) }
            origins.keys.retainAll(active.keys + failed.map { it.send.id })
            screen to pending
        }
        val completion = synchronized(lock) { completions[send.id] }
        val done: () -> Unit = { completion?.complete() }
        try {
            // The screen hears at once, before any disk work: the sign-in it checks can move on meanwhile (an auth loss rebuilds the wiring).
            listener?.finished(send, result, origin)
        } finally {
            // R102/R124: then what stays on disk: a definitely unsent request with its Retry, an uncertain one as not confirmed, a delivered
            // one until its conversation's own row is on this phone's disk. The request's completion follows that last write.
            val kept = was ?: PendingSend(send, 0L)
            when {
                failure != null -> keep(kept, origin, MessageArchive.NOT_SENT, failure, ifIdle = true, then = done)
                result is ChatSendResult.Failed && result.delivery == com.rumi.hermesvoice.core.SendDelivery.POSSIBLY_SENT ->
                    keep(kept, origin, MessageArchive.UNCERTAIN, ifIdle = true, then = done)
                // C136 (audit129 A09): accepted by Hermes, then its turn failed. Its words were shown, so they leave this phone's disk only
                // once the conversation's own row carrying them is kept here ([archived]); until then the request stays kept as accepted
                // (shown again as sent after a new process, never offered for Retry or sent again).
                result is ChatSendResult.Failed && synchronized(lock) { send.id in handedOff } -> unkeep(send.id, done)
                result is ChatSendResult.Failed -> keep(kept, origin, MessageArchive.ACCEPTED, ifIdle = true, then = done)
                else -> keep(kept, origin, MessageArchive.DELIVERED, ifIdle = true, then = done)
            }
        }
    }

    private companion object {
        const val TAG = "HermesVoice"
        const val MAX_COMPLETIONS = 256
    }
}

/** What the open conversation on screen can say about itself to the reply alerts. */
interface ConversationDisplay {
    /** The visible conversation was refreshed from the server and now shows [reply] itself, and is still in front of the user. */
    suspend fun confirmArrival(reply: FinalReply): Boolean

    /** The visible conversation's newest history was read again successfully and it is still in front of the user. */
    suspend fun confirmOpened(storedSessionId: String): Boolean
}
