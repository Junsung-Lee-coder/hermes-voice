package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.headset.VoiceRoute
import com.rumi.hermesvoice.core.headset.VoiceOutput
import android.util.Log
import com.rumi.hermesvoice.core.HermesAuthRequiredException
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.sessions.AppSessionRepository
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertAck
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

internal fun proactiveMode(owner: OutputOwner, typed: Boolean, phoneLive: Boolean, watchLive: Boolean,
                           consent: Boolean, defaultHeadset: Boolean): ProactiveDeliveryMode {
    val live = if (owner.device == VoiceOrigin.PHONE) phoneLive else watchLive
    if (!typed && owner.device == VoiceOrigin.WATCH && defaultHeadset) return ProactiveDeliveryMode.NOTIFICATION
    return proactiveDeliveryMode(typed, live, consent || defaultHeadset)
}

internal data class ProactiveMessage(val scope: String, val session: String, val row: HistoryMessage,
                                     val owner: OutputOwner, val generation: Long = 0, val revision: Long = 0) {
    val identity get() = ReplyAlert.identityOf("$scope|$session|${row.rowId}", "proactive")
}

/** The Phone is the sole reader and durable reservation authority for both output devices. */
internal class ProactiveFollow(private val app: PhoneApp) {
    private val state = RoutingAlertState(app.localStore)
    private var job: Job? = null
    private val acceptance = Mutex()
    @Volatile private var generation = 0L
    private var testClock = false
    internal var wallNow: () -> Long = System::currentTimeMillis
        set(value) { field = value; testClock = true }
    @Volatile private var elapsedDeadline: Long? = null
    @Volatile private var purgePending = false
    private fun remaining(scope: String): Long {
        val savedUntil = state.until(scope)
        if (savedUntil == 0L) return 0
        if (testClock) return (savedUntil - wallNow()).coerceAtLeast(0)
        val now = android.os.SystemClock.elapsedRealtime()
        val deadline = elapsedDeadline ?: (now + (savedUntil - wallNow()).coerceIn(0, app.settings.laterReplyWindowMillis))
            .also { elapsedDeadline = it }
        return (deadline - now).coerceAtLeast(0)
    }
    private data class Accepted(val scope: String, val owner: OutputOwner, val revision: Long, val until: Long)
    @Volatile private var acceptedOwner: Accepted? = null
    @Volatile private var runningScope: String? = null
    private class ReaderRun(val scope: String, val generation: Long) {
        @Volatile var cold: PhoneApp.ColdProactiveReader? = null
    }
    @Volatile private var readerRun: ReaderRun? = null

    private fun currentSessions(scope: String): AppSessionRepository? =
        app.existingWiring()?.takeIf { it.namespace == scope }?.core?.sessions
            ?: readerRun?.takeIf { it.scope == scope && it.generation == generation }?.cold
                ?.takeIf { it.scope == scope && it.generation == app.inputDeliveryGeneration() }?.sessions

    /** Only the armed collector can open a source. Delivery guards merely inspect
     * the source already in use. Switch to the ordinary repository once it exists. */
    private fun ensureSessions(scope: String, run: Long): AppSessionRepository? {
        val reader = readerRun?.takeIf { it.scope == scope && it.generation == run } ?: return null
        if (!valid(scope, run)) return null
        app.existingWiring()?.takeIf { it.namespace == scope }?.let {
            reader.cold?.close()
            reader.cold = null
            return it.core.sessions
        }
        currentSessions(scope)?.let { return it }
        if (app.settings.effectiveWatchSettings().let { it.phoneLiveEnabled || it.watchLiveEnabled })
            return app.wiring().takeIf { it.namespace == scope }?.core?.sessions
        val cold = app.coldProactiveReader(scope) ?: return null
        reader.cold?.close()
        reader.cold = cold
        return currentSessions(scope)
    }
    private val retainedSettlements = mutableSetOf<String>()
    private data class Refusal(val message: ProactiveMessage, val attempt: String, val audio: Boolean = false)
    private val retainedRefusals = mutableMapOf<String, Refusal>()
    private data class SourceProof(val scope: String, val session: String, val generation: Long,
                                   val sessions: AppSessionRepository, val checked: Long)
    @Volatile private var sourceProof: SourceProof? = null
    internal var sourceNow: () -> Long = android.os.SystemClock::elapsedRealtime

    internal suspend fun verifySource(message: ProactiveMessage): Boolean {
        if (!current(message)) return false
        return try {
            val sessions = currentSessions(message.scope) ?: return false
            if (withTimeoutOrNull(5_000) { sessions.requireRoutingAlertSource(message.session); true } != true) {
                sourceProof = null
                return false
            }
            if (!current(message) || currentSessions(message.scope) !== sessions) return false
            sourceProof = SourceProof(message.scope, message.session, message.generation, sessions, sourceNow())
            true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            sourceProof = null
            diagnostic("proactive_failure reason=ownership")
            false
        }
    }

    internal fun sourceCurrent(message: ProactiveMessage): Boolean = sourceProof?.let {
        it.scope == message.scope && it.session == message.session && it.generation == message.generation &&
            currentSessions(message.scope) === it.sessions && sourceNow() - it.checked <= 15_000
    } == true
    private data class WatchAttempt(val node: String, val message: ProactiveAlertMessage, val delivery: ProactiveMessage,
                                    val ack: CompletableDeferred<Boolean>, var result: Boolean? = null)
    private val watchAcks = LinkedHashMap<String, WatchAttempt>()
    val activeRoutingSessionId: String? get() = runningScope?.takeIf { active }?.let { currentSessions(it)?.activeRoutingSessionId() }
    val active: Boolean get() = runningScope?.let { it == app.bodyScope() && remaining(it) > 0 } == true
    internal val baselineReady: Boolean get() = activeHistoryFrontier != null
    internal val windowGeneration: Long get() = generation
    internal val activeHistoryFrontier: Long? get() {
        val scope = runningScope ?: return null
        val router = activeRoutingSessionId ?: return null
        return state.cursor(scope, router)?.through
    }

    internal var diagnosticObserver: ((String) -> Unit)? = null
    private fun diagnostic(record: String) {
        Log.i(TAG, record)
        diagnosticObserver?.let { observer -> runCatching { observer(record) } }
    }

    fun accepted(scope: String?, owner: OutputOwner?, revision: Long = app.replyInput.state().revision,
                 until: Long = wallNow() + app.settings.laterReplyWindowMillis) {
        if (scope == null || owner == null || app.bodyScope() != scope) return
        val accepted = Accepted(scope, owner, revision, until)
        val run = synchronized(this) {
            if (acceptedOwner?.let { it.scope == scope && it.revision >= revision && it.until >= until } == true) return
            if (state.revision(scope) >= revision) return
            acceptedOwner = accepted
            generation
        }
        val now = wallNow()
        val retainCursor = remaining(scope) > 0 || runningScope == scope
        val deadline = android.os.SystemClock.elapsedRealtime() + (until - now).coerceIn(0, app.settings.laterReplyWindowMillis)
        app.appScope.launch(Dispatchers.Main.immediate) {
            acceptance.withLock {
                while (run == generation && app.bodyScope() == scope && acceptedOwner == accepted) {
                    val ok = withContext(Dispatchers.IO) {
                        synchronized(this@ProactiveFollow) {
                            run == generation && acceptedOwner == accepted &&
                                state.accept(scope, now, until - now, owner, retainCursor, revision)
                        }
                    }
                    if (ok) { elapsedDeadline = deadline; start(); break }
                    diagnostic("proactive_failure reason=storage")
                    delay(POLL_MS)
                }
            }
        }
    }

    fun start() {
        val scope = app.bodyScope()
        if (scope == null) {
            purge()
            return
        }
        val recovered = app.replyInput.durableAcceptance()
        if (recovered != null && recovered.scope == scope && recovered.revision > state.revision(scope) &&
            (recovered.until > wallNow() || state.hasPending(scope))) {
            accepted(recovered.scope, recovered.owner, recovered.revision, recovered.until)
            return
        }
        if (state.owner(scope) == null) {
            purge()
            return
        }
        if (remaining(scope) <= 0 && !state.hasPending(scope)) return
        if (runningScope == scope && job?.isActive == true) return
        job?.cancel()
        val run = generation
        runningScope = scope
        val reader = ReaderRun(scope, run).also { readerRun = it }
        Log.i(TAG, "proactive_follow active=true reason=window")
        job = app.appScope.launch(Dispatchers.Main.immediate) {
            var reason = "window"
            try {
                coroutineScope {
                    // Resolve the read-only registry even when recovering an expired pending window.
                    while (valid(scope, run) && currentSessions(scope) == null) {
                        try { if (ensureSessions(scope, run) == null) delay(POLL_MS) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (auth: HermesAuthRequiredException) { throw auth }
                        catch (_: Exception) { diagnostic("proactive_failure reason=history"); delay(POLL_MS) }
                    }
                    var collecting = true
                    val dispatch = launch {
                        while (valid(scope, run)) {
                            if (!collecting && !state.hasPending(scope)) break
                            val sessions = currentSessions(scope) ?: if (!collecting) {
                                try { ensureSessions(scope, run) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (auth: HermesAuthRequiredException) { throw auth }
                                catch (_: Exception) { diagnostic("proactive_failure reason=history"); null }
                            } else null
                            if (sessions == null) { delay(POLL_MS); continue }
                            val session = sessions.activeRoutingSessionId()
                            val previous = state.router(scope)
                            if (previous != null && session != previous && remaining(scope) <= 0) {
                                if (state.revokeRouter(scope, previous)) diagnostic("proactive_failure reason=router_changed")
                            }
                            val pending = session?.let { router -> state.pending(scope, router).firstOrNull { delivery ->
                                val destination = delivery.offeredOwner ?: owner(scope)
                                val identity = destination?.let { ProactiveMessage(scope, router, delivery.row, it).identity }
                                (identity != null && synchronized(this@ProactiveFollow) { identity in retainedSettlements || identity in retainedRefusals }) ||
                                    destination?.device != VoiceOrigin.WATCH || delivery.watchNotificationReady(wallNow())
                            } }
                            if (session != null && pending != null) dispatch(scope, session, pending, run)
                            else if (!collecting) break
                            delay(if (pending == null && !state.hasPending(scope)) 100L else POLL_MS)
                        }
                    }
                    try {
                        do {
                            val collectingWindow = remaining(scope) > 0
                            while (valid(scope, run) && remaining(scope) > 0) {
                                read(scope, run)
                                delay(minOf(POLL_MS, remaining(scope).coerceAtLeast(1)))
                            }
                            // A running window owns one last snapshot. A process restored after
                            // expiry only retries rows it had durably reserved.
                            if (collectingWindow && valid(scope, run)) {
                                val cutoff = Cutoff()
                                var complete = false
                                for (attempt in 1..MAX_CUTOFF_ATTEMPTS) {
                                    if (!valid(scope, run)) break
                                    if (read(scope, run, cutoff)) { complete = true; break }
                                    delay(POLL_MS)
                                }
                                if (!complete) diagnostic("proactive_failure reason=cutoff_unavailable")
                            }
                            while (valid(scope, run) && remaining(scope) <= 0 && state.hasPending(scope)) delay(POLL_MS)
                        } while (valid(scope, run) && remaining(scope) > 0)
                    } finally { collecting = false }
                    dispatch.join()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: HermesAuthRequiredException) { reason = "auth"; stop("auth") }
            finally {
                reader.cold?.close()
                if (readerRun === reader) readerRun = null
                if (generation == run && runningScope == scope && readerRun == null) {
                    runningScope = null
                    job = null
                    Log.i(TAG, "proactive_follow active=false reason=$reason")
                    if (app.bodyScope() == scope && remaining(scope) > 0)
                        app.appScope.launch(Dispatchers.Main) { start() }
                }
            }
        }
    }

    @Synchronized fun stop(reason: String = "scope", clear: Boolean = true, purgeNotifications: Boolean = true) {
        if (runningScope != null) Log.i(TAG, "proactive_follow active=false reason=$reason")
        generation++
        runningScope = null
        job?.cancel()
        job = null
        if (clear) {
            acceptedOwner = null
            elapsedDeadline = null
            retainedSettlements.clear()
            retainedRefusals.clear()
            sourceProof = null
            state.invalidate()
            if (purgeNotifications) purge()
            app.appScope.launch(Dispatchers.IO) {
                while (!state.retryClear()) delay(POLL_MS)
            }
        }
    }

    private fun purge() {
        purgePending = !ReplyAlertNotifier(app).cancelProactive(null)
        if (purgePending) app.appScope.launch(Dispatchers.Main.immediate) {
            while (purgePending) {
                delay(POLL_MS)
                synchronized(this@ProactiveFollow) {
                    if (purgePending) purgePending = !ReplyAlertNotifier(app).cancelProactive(null)
                }
            }
        }
    }

    private fun valid(scope: String, run: Long) = generation == run && runningScope == scope && app.bodyScope() == scope
    private fun current(scope: String, session: String, sessions: AppSessionRepository, run: Long) =
        valid(scope, run) && currentSessions(scope) === sessions && sessions.activeRoutingSessionId() == session

    /** The first successful latest page at expiry fixes the server's numeric row
     * frontier. Keep it through page inconsistencies and transient read failures. */
    private class Cutoff(var router: String? = null, var through: Long? = null)
    private data class ScanPage(val offset: Int, val before: String?, val ids: List<Long>)

    private suspend fun read(scope: String, run: Long, cutoff: Cutoff? = null): Boolean {
        return try { poll(scope, run, cutoff) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (auth: HermesAuthRequiredException) { throw auth }
        catch (_: com.rumi.hermesvoice.core.SessionNotOwnedException) {
            diagnostic("proactive_failure reason=ownership"); false
        }
        catch (_: Exception) { diagnostic("proactive_failure reason=history"); false }
    }

    private suspend fun poll(scope: String, run: Long, cutoff: Cutoff?): Boolean {
        val sessions = ensureSessions(scope, run) ?: return false
        val session = sessions.activeRoutingSessionId() ?: return true
        if (cutoff?.router != null && cutoff.router != session) return false
        val cursor = state.cursor(scope, session)
        val rows = LinkedHashMap<Long, HistoryMessage>()
        var offset = 0
        var before: String? = null
        var previousTail: Long? = null
        val low = cursor?.let { minOf(it.through, it.pending.keys.minOrNull() ?: it.through, it.pendingBoundaries.values.minOrNull() ?: it.through, it.userBoundary ?: it.through) }
        val scannedPages = ArrayList<ScanPage>()
        suspend fun history(offset: Int, before: String?): com.rumi.hermesvoice.core.net.HistoryPage {
            if (cutoff == null) return sessions.routingAlertHistory(session, PAGE_SIZE, offset, before)
            return withTimeoutOrNull(15_000) { sessions.routingAlertHistory(session, PAGE_SIZE, offset, before) }
                ?: throw IllegalStateException("cutoff history timeout")
        }
        while (current(scope, session, sessions, run)) {
            val page = history(offset, before)
            val ids = page.rawIds.ifEmpty { page.messages.map { it.rowId } }
            val tail = ids.minOrNull()
            val head = ids.maxOrNull()
            if (ids.size != page.returned || ids.distinct().size != ids.size ||
                (previousTail != null && (tail == null || tail >= previousTail ||
                    if (before == null) head != previousTail else head == null || head >= previousTail))) {
                diagnostic("proactive_failure reason=scan_gap"); return false
            }
            if (cutoff != null && cutoff.through == null) {
                cutoff.router = session
                cutoff.through = ids.maxOrNull() ?: 0
                diagnostic("proactive_cutoff row_id=${cutoff.through}")
            }
            val eligible = ids.filter { cutoff?.through?.let { limit -> it <= limit } != false }
            scannedPages += ScanPage(offset, before, eligible)
            for (row in page.messages) if (row.rowId in eligible) rows[row.rowId] = row
            if (tail == null || page.returned < PAGE_SIZE ||
                (low == null && rows.values.filter { it.role == "user" && !it.queuedPrompt && !it.scaffold }.maxOfOrNull { it.rowId }?.let { user ->
                    rows.values.any { it.terminalTurn && it.rowId < user }
                } == true) ||
                (low != null && tail <= low && cursor?.let { saved ->
                    !saved.awaitingFinal || saved.userBoundary != null || rows.values.any {
                        it.role == "user" && !it.queuedPrompt && !it.scaffold && it.rowId <= saved.through
                    }
                } != false)) break
            if (scannedPages.size * PAGE_SIZE >= MAX_SCAN_ROWS) {
                diagnostic("proactive_failure reason=scan_overflow"); return false
            }
            previousTail = tail
            val next = page.nextCursor
            if (next != null) {
                before = next
                offset = 0
            } else if (before != null) break
            else offset += page.returned - 1
        }
        if (!current(scope, session, sessions, run)) return false
        // Re-read by the same page address. Equal IDs alone do not prove that a
        // provisional assistant still has the same body or terminality.
        if (scannedPages.size > 1 || cutoff != null) {
            for (address in scannedPages.asReversed()) {
                val check = history(address.offset, address.before)
                val ids = check.rawIds.ifEmpty { check.messages.map { it.rowId } }
                    .filter { cutoff?.through?.let { limit -> it <= limit } != false }
                if (ids != address.ids) {
                    diagnostic("proactive_failure reason=scan_gap"); return false
                }
                for (id in ids) rows.remove(id)
                for (row in check.messages) if (row.rowId in ids) rows[row.rowId] = row
            }
        }
        val snapshot = sessions.routingFinality(session, rows.values.toList(), cursor?.ambiguousPending?.isNotEmpty() == true)
        if (!current(scope, session, sessions, run)) return false
        if (cursor == null) {
            val stableHigh = snapshot.filterNot { it.queuedPrompt }.maxOfOrNull { it.rowId } ?: 0
            // Baseline closes all existing identities, including unfinished rows. Infer only
            // the turn boundary for future rows, with the same mixed-boundary rules as scans.
            val context = RoutingAlertCursor(0, false, ambiguousPrompt = true)
                .scan(snapshot) { it.rowId in sessions.ownRoutingRows(session, snapshot) }.lastOrNull()?.cursor
            val committed = withContext(Dispatchers.IO) {
                synchronized(this@ProactiveFollow) {
                    generation == run && currentSessions(scope) === sessions && state.baseline(scope, session, stableHigh, context?.ownPrompt == true,
                        context?.ambiguousPrompt != false, context?.awaitingFinal == true, context)
                }
            }
            if (committed) {
                diagnostic("proactive_baseline row_id=$stableHigh")
                Log.i(TAG, "proactive_rows user=0 own=0 structured=0 nonfinal=0 actual=0 duplicate=0 baseline=${snapshot.size}")
            } else diagnostic("proactive_failure reason=storage")
            return committed
        }
        // Active transcript compaction can remove an anchor. A scan traversed
        // through or past its numeric boundary; absent pending IDs stay bounded.
        val ownRows = sessions.ownRoutingRows(session, snapshot)
        val entries = cursor.scan(snapshot) { it.rowId in ownRows }
        val counts = entries.groupingBy { it.kind }.eachCount()
        fun count(kind: RoutingAlertKind) = counts[kind] ?: 0
        Log.i(TAG, "proactive_rows user=${count(RoutingAlertKind.USER)} own=${count(RoutingAlertKind.OWN)} " +
            "structured=${count(RoutingAlertKind.STRUCTURED)} nonfinal=${count(RoutingAlertKind.NONFINAL)} " +
            "actual=${count(RoutingAlertKind.ACTUAL)} duplicate=${count(RoutingAlertKind.DUPLICATE)} baseline=0")
        for (entry in entries) {
            if (entry.kind == RoutingAlertKind.DUPLICATE) continue
            if (entry.kind == RoutingAlertKind.OVERFLOW) {
                diagnostic("proactive_failure reason=unresolved_overflow")
            }
            if (!current(scope, session, sessions, run)) return false
            val actual = entry.row.takeIf { entry.kind == RoutingAlertKind.ACTUAL }
            // A cutoff snapshot is already observed. Keep its bounded scan results in
            // memory while the dispatcher drains capacity or a transient disk failure clears.
            // During ordinary collection, backpressure releases the read for the next poll.
            while (true) {
                if (!current(scope, session, sessions, run) || state.cursor(scope, session) == null) return false
                val full = actual != null && state.pending(scope, session).size >= RoutingAlertState.MAX_DELIVERIES
                if (!full && withContext(Dispatchers.IO) {
                    synchronized(this@ProactiveFollow) {
                        generation == run && currentSessions(scope) === sessions && state.cursor(scope, session) != null &&
                            state.advance(scope, session, entry.cursor, actual)
                    }
                }) break
                diagnostic("proactive_failure reason=${if (full) "pending_overflow" else "storage"}")
                if (cutoff == null) return false
                delay(POLL_MS)
            }
            diagnostic("proactive_classification row_id=${entry.row.rowId} kind=${entry.kind.name.lowercase()}")
            if (actual != null) diagnostic("proactive_reservation row_id=${actual.rowId}")
        }
        return true
    }

    @Volatile private var missingWatch = false
    private fun outputMissing() = app.headset.route() is VoiceRoute.Blocked ||
        (app.settings.voiceOutput == VoiceOutput.Watch && missingWatch)

    private fun alertOwner(last: OutputOwner): OutputOwner {
        val output = app.settings.voiceOutput
        return if (output.requiresExternal || (output == VoiceOutput.Watch && missingWatch)) OutputOwner(VoiceOrigin.PHONE)
        else app.outputHandoff.outputOwner(last)
    }

    private suspend fun dispatch(scope: String, session: String, pending: RoutingAlertDelivery, run: Long) {
        if (pending.offeredOwner == null && app.settings.voiceOutput == VoiceOutput.Watch)
            missingWatch = app.outputHandoff.reachableWatchNode() == null
        val owner = pending.offeredOwner ?: owner(scope) ?: return
        val message = ProactiveMessage(scope, session, pending.row, owner, run, app.replyInput.state().revision)
        if (!current(message)) return
        if (synchronized(this) { message.identity in retainedSettlements }) { settle(message); return }
        val refusal = synchronized(this) { retainedRefusals[message.identity] }
        if (refusal != null) { releaseOffer(refusal.message, refusal.attempt, refusal.audio); return }
        val mode = pending.offeredMode ?: mode(message)
        try {
            val notification = pending.offeredOwner != null || remaining(scope) <= 0 ||
                mode == ProactiveDeliveryMode.NOTIFICATION || mode == ProactiveDeliveryMode.SILENT
            // Cold collection itself only needs the reader. Actual Live or TTS
            // delivery installs the normal output graph at the point of need.
            if (!notification && app.existingWiring()?.namespace != scope) app.wiring()
            if (!verifySource(message)) return
            // Recovered offered audio has uncertain acoustic custody. Only text can be offered again.
            if (notification) {
                if (pending.offeredOwner == null && remaining(scope) > 0 && app.settings.voiceOutput.explicit && outputMissing()) {
                    app.wiring().core.orchestrator.unavailableFollowup(session, pending.row.rowId, pending.row.text)
                }
                notify(message, mode)
            } else app.live.follow.deliverProactive(message, wallNow() + remaining(scope))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { diagnostic("proactive_failure reason=dispatch row_id=${message.row.rowId}") }
    }

    internal fun owner(scope: String): OutputOwner? =
        (app.replyInput.state(scope).owner ?: acceptedOwner?.takeIf { it.scope == scope }?.owner ?: state.owner(scope))
            ?.let(::alertOwner)
    private fun custody(message: ProactiveMessage) = state.pending(message.scope, message.session)
        .firstOrNull { it.row.rowId == message.row.rowId }
    private fun offered(message: ProactiveMessage) = custody(message)?.offeredOwner

    internal fun latest(message: ProactiveMessage): ProactiveMessage =
        message.copy(owner = offered(message) ?: owner(message.scope) ?: alertOwner(message.owner), revision = app.replyInput.state().revision)

    internal fun mode(message: ProactiveMessage): ProactiveDeliveryMode {
        val settings = app.settings.effectiveWatchSettings()
        val typed = app.replyInput.state().text
        if (!typed && outputMissing())
            return ProactiveDeliveryMode.NOTIFICATION
        val destination = alertOwner(message.owner)
        return proactiveMode(destination, typed, settings.phoneLiveEnabled,
            settings.watchLiveEnabled && app.outputHandoff.canUseWatchLive(),
            app.headset.speaksLater(app.laterConsent.enabled),
            app.headset.privateDefault())
    }

    internal fun current(message: ProactiveMessage): Boolean = valid(message.scope, message.generation) &&
        currentSessions(message.scope)?.activeRoutingSessionId() == message.session

    internal fun firstOfferCurrent(message: ProactiveMessage, mode: ProactiveDeliveryMode): Boolean =
        current(message) && !purgePending && synchronized(this) { message.identity !in retainedRefusals } &&
            (offered(message)?.let { it == message.owner } ?:
            (latest(message) == message && mode(message) == mode))

    private fun <T> withOffer(message: ProactiveMessage, mode: ProactiveDeliveryMode,
                              fallback: Boolean, attempt: String? = null, audioAttempt: String? = null, effect: () -> T): T? {
        return synchronized(app.replyInput) {
            if (!current(message) || purgePending || !sourceCurrent(message)) return null
            val previous = offered(message)
            if (previous == null && app.replyInput.state().pending) return null
            val checkMode = !fallback || remaining(message.scope) > 0
            if (previous == null && (latest(message) != message || (checkMode && mode(message) != mode))) return null
            if (!fallback && !app.replyInput.state().playable) return null
            synchronized(this) {
                if (message.generation != generation || purgePending) return null
                val watchNotificationNow = wallNow().takeIf { fallback && attempt != null && message.owner.device == VoiceOrigin.WATCH }
                if (!state.offer(message.scope, message.session, message.row.rowId, message.owner, mode, attempt, audioAttempt,
                        watchNotificationNow)) {
                    diagnostic("proactive_failure reason=storage row_id=${message.row.rowId}")
                    return null
                }
                if (previous == null) {
                    diagnostic("proactive_offer row_id=${message.row.rowId} device=${message.owner.device.name.lowercase()} mode=${mode.name.lowercase()}")
                    if (!fallback && mode in setOf(ProactiveDeliveryMode.TTS, ProactiveDeliveryMode.LIVE)) log(message, mode, "started")
                }
                effect()
            }
        }
    }

    internal fun offer(message: ProactiveMessage, mode: ProactiveDeliveryMode, audioAttempt: String): Boolean =
        withOffer(message, mode, fallback = false, audioAttempt = audioAttempt) { true } == true

    private fun settle(message: ProactiveMessage) {
        if (!current(message)) return
        synchronized(this) {
            if (message.generation != generation || custody(message) == null) return
            retainedSettlements += message.identity
            if (state.settle(message.scope, message.session, message.row.rowId)) {
                retainedSettlements -= message.identity
                diagnostic("proactive_settlement row_id=${message.row.rowId}")
            } else diagnostic("proactive_failure reason=storage row_id=${message.row.rowId}")
        }
    }

    internal fun releaseOffer(message: ProactiveMessage, refusedAttempt: String, audio: Boolean = false) {
        if (!current(message)) return
        synchronized(this) {
            if (message.generation != generation) return
            val delivery = custody(message) ?: return
            if (delivery.offeredOwner != message.owner) return
            if (audio) {
                if (delivery.audioAttempt != refusedAttempt || delivery.notificationAttempt != null) return
            } else if (delivery.notificationAttempt != refusedAttempt) return
            val ok = if (audio) state.releaseAudioOffer(message.scope, message.session, message.row.rowId, message.owner, refusedAttempt)
            else state.refuseNotification(message.scope, message.session, message.row.rowId, message.owner, refusedAttempt)
            if (ok) retainedRefusals.remove(message.identity)
            else {
                retainedRefusals[message.identity] = Refusal(message, refusedAttempt, audio)
                diagnostic("proactive_failure reason=storage row_id=${message.row.rowId}")
            }
        }
    }

    internal fun watchSent(message: ProactiveMessage) {
        diagnostic("proactive_watch_sent row_id=${message.row.rowId}")
    }

    internal fun log(message: ProactiveMessage, mode: ProactiveDeliveryMode, outcome: String) {
        diagnostic("proactive_delivery device=${message.owner.device.name.lowercase()} mode=${mode.name.lowercase()} outcome=$outcome row_id=${message.row.rowId}")
        if (outcome == "played") {
            if (message.owner.device == VoiceOrigin.WATCH) diagnostic("proactive_watch_ack row_id=${message.row.rowId}")
            settle(message)
        }
    }

    private fun watchNotificationCurrent(message: ProactiveMessage, attempt: String): Boolean =
        current(message) && synchronized(this) {
            message.identity !in retainedSettlements && custody(message)?.let {
                it.offeredOwner == message.owner && it.notificationAttempt == attempt
            } == true
        }

    private fun settleWatchNotification(message: ProactiveMessage, mode: ProactiveDeliveryMode, attempt: String) {
        if (!watchNotificationCurrent(message, attempt)) return
        diagnostic("proactive_watch_ack row_id=${message.row.rowId}")
        log(message, mode, "notified")
        settle(message)
    }

    internal fun acknowledge(node: String, bytes: ByteArray) {
        val ack = ProactiveAlertAck.decode(bytes) ?: return
        app.appScope.launch(Dispatchers.Main.immediate) {
            val scope = runningScope ?: return@launch
            if (ack.scope != app.sessionListScope() || ack.bodyScope != scope) return@launch
            val router = state.router(scope) ?: return@launch
            val delivery = state.pending(scope, router).firstOrNull { row ->
                val owner = row.offeredOwner ?: return@firstOrNull false
                owner.device == VoiceOrigin.WATCH && owner.matches(node) && row.notificationAttempt == ack.attempt &&
                    ProactiveMessage(scope, router, row.row, owner).identity == ack.identity
            } ?: return@launch
            val message = ProactiveMessage(scope, router, delivery.row, checkNotNull(delivery.offeredOwner), generation)
            if (!watchNotificationCurrent(message, ack.attempt)) return@launch
            val waiting = watchAcks[ack.identity]
            if (waiting != null) {
                if (waiting.node != node || !ack.matches(waiting.message) || !current(waiting.delivery) || waiting.result != null) return@launch
                waiting.result = ack.presented
                if (!ack.presented) releaseOffer(message, ack.attempt)
                waiting.ack.complete(ack.presented)
            } else if (ack.presented) {
                // A delayed receipt can arrive after the retry cap or process recovery.
                // The durable offer carries the same node fingerprint, scopes and attempt.
                settleWatchNotification(message, delivery.offeredMode ?: mode(message), ack.attempt)
            } else {
                releaseOffer(message, ack.attempt)
                diagnostic("proactive_watch_refused row_id=${message.row.rowId}")
            }
        }
    }

    internal suspend fun notify(arrival: ProactiveMessage, mode: ProactiveDeliveryMode) {
        if (!current(arrival)) return
        val message = latest(arrival)
        if (message.owner.device == VoiceOrigin.WATCH && custody(message)?.watchNotificationReady(wallNow()) != true) return
        if (synchronized(this) { message.identity in retainedRefusals } || !verifySource(message)) return
        if (offered(message) == null && app.replyInput.state().pending) return
        // When preparation was superseded, retry the row under the new mode.
        if (offered(message) == null && remaining(message.scope) > 0 &&
            (message != arrival || mode(message) != mode)) return
        fun quiet() = app.replyInput.state().let { it.text || !it.safe || it.pending } ||
            mode == ProactiveDeliveryMode.SILENT || app.settings.voiceOutput.requiresExternal ||
            app.headset.route().privateEndpoint != null || offered(message) != null
        val previous = offered(message)
        val shown = if (message.owner.device == VoiceOrigin.PHONE) {
            synchronized(app.replyInput) {
                if (!current(message) || !sourceCurrent(message) || latest(message) != message ||
                    (previous == null && app.replyInput.state().pending)) false
                else {
                    val stillSameMode = offered(message) != null || remaining(message.scope) <= 0 || mode(message) == mode
                    val silent = quiet()
                    if (!ReplyAlertNotifier(app).canShowProactive(silent)) {
                        diagnostic("proactive_failure reason=notification_permission row_id=${message.row.rowId}")
                        false
                    } else if (!stillSameMode) false else synchronized(this) {
                        if (message.generation != generation || purgePending) false
                        else ReplyAlertNotifier(app).showProactive(message.identity, message.row.text, silent) {
                            val attempt = custody(message)?.notificationAttempt ?: java.util.UUID.randomUUID().toString()
                            val ok = state.offer(message.scope, message.session, message.row.rowId, message.owner, mode, attempt)
                            if (ok && previous == null) diagnostic("proactive_offer row_id=${message.row.rowId} device=phone mode=${mode.name.lowercase()}")
                            ok
                        }
                    }
                }
            }
        } else {
            val node = withTimeoutOrNull(5_000) { app.outputHandoff.watchNode(message.owner) }
            val scope = app.sessionListScope()
            if (node == null || scope == null || !current(message) || latest(message) != message) {
                diagnostic("proactive_failure reason=watch_unavailable row_id=${message.row.rowId}")
                false
            } else {
                val ack = CompletableDeferred<Boolean>()
                val attempt = custody(message)?.notificationAttempt ?: java.util.UUID.randomUUID().toString()
                var waiting: WatchAttempt? = null
                try {
                    if (withTimeoutOrNull(5_000) { app.publishProactiveAuthority(message.scope) } != true ||
                        latest(message) != message || !verifySource(message)) return
                    val silent = quiet()
                    val alert = ProactiveAlertMessage(message.identity, scope,
                        message.row.text.take(ProactiveAlertMessage.MAX_TEXT), silent, message.scope, message.row.rowId, attempt)
                    val pendingAck = WatchAttempt(node, alert, message, ack)
                    waiting = pendingAck
                    watchAcks[message.identity] = pendingAck
                    val client = com.google.android.gms.wearable.Wearable.getMessageClient(app)
                    val task = withOffer(message, mode, fallback = true, attempt = attempt) {
                        client.sendMessage(node, WatchLinkPaths.PROACTIVE, alert.encode())
                    } ?: return
                    // A Task failure or timeout cannot prove the receiver never got the bytes.
                    try {
                        if (withTimeoutOrNull(5_000) { task.await(); true } == true)
                            watchSent(message)
                        else diagnostic("proactive_failure reason=watch_send row_id=${message.row.rowId}")
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { diagnostic("proactive_failure reason=watch_send row_id=${message.row.rowId}") }
                    when (withTimeoutOrNull(5_000L) { ack.await() } ?: pendingAck.result) {
                        true -> true
                        false -> {
                            diagnostic("proactive_watch_refused row_id=${message.row.rowId}")
                            false
                        }
                        null -> {
                            diagnostic("proactive_failure reason=watch_ack_timeout row_id=${message.row.rowId}")
                            false
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    diagnostic("proactive_failure reason=watch_send row_id=${message.row.rowId}")
                    false
                }
                finally {
                    if (watchAcks[message.identity] === waiting) watchAcks.remove(message.identity)
                    ack.cancel()
                    // A positive receipt wins even if cancellation overtook await().
                    if (waiting?.result == true) settleWatchNotification(message, mode, attempt)
                }
            }
        }
        if (!current(message)) return
        if (shown) {
            if (message.owner.device == VoiceOrigin.PHONE) {
                log(message, mode, "notified")
                settle(message)
            }
        } else {
            diagnostic("proactive_failure reason=notification row_id=${message.row.rowId}")
            log(message, mode, "unavailable")
        }
    }

    companion object {
        const val TAG = "HermesProactive"
        private const val POLL_MS = 2_000L
        private const val MAX_CUTOFF_ATTEMPTS = 5
        private const val PAGE_SIZE = 100
        private const val MAX_SCAN_ROWS = 5_000
    }
}
