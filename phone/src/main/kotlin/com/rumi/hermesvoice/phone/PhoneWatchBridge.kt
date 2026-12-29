package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.diag.DiagClassify
import com.rumi.hermesvoice.core.diag.DiagCode
import com.rumi.hermesvoice.core.diag.DiagModality
import com.rumi.hermesvoice.core.diag.DiagOrigin
import com.rumi.hermesvoice.core.diag.DiagStage
import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.WakeClaimService
import com.rumi.hermesvoice.core.wake.WakeEpochItem
import com.rumi.hermesvoice.core.watchlink.BoundedRead
import com.rumi.hermesvoice.core.watchlink.PhoneReaderService
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderAccepted
import com.rumi.hermesvoice.core.watchlink.ReaderError
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReplayRequest
import com.rumi.hermesvoice.core.watchlink.TurnStateMessage
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Data Layer sends to the single Watch node a turn came from. Holds only the application
 * context: it lives in app-scoped coroutines well past the listener service that created it.
 */
class DataLayerWatchTransport(context: Context, override val nodeId: String) : WatchTransport {
    private val messages = Wearable.getMessageClient(context.applicationContext)
    private val channels = Wearable.getChannelClient(context.applicationContext)

    private fun channelStep(path: String, name: String, start: Long) {
        val trace = FieldTrace.current ?: return
        if (!path.startsWith(WatchLinkPaths.PLAY_PREFIX)) return
        val parts = path.removePrefix(WatchLinkPaths.PLAY_PREFIX).split('/')
        val clip = parts.getOrNull(1)?.toIntOrNull() ?: return
        trace.clip(name, parts.first(), clip, "ms" to (android.os.SystemClock.elapsedRealtime() - start))
    }

    override suspend fun sendMessage(path: String, bytes: ByteArray) {
        messages.sendMessage(nodeId, path, bytes).await()
    }

    override suspend fun sendChannel(path: String, bytes: ByteArray) = sendChannelAuthorized(path, bytes) { true }

    override suspend fun sendChannelAuthorized(path: String, bytes: ByteArray, authorize: () -> Boolean) {
        val start = android.os.SystemClock.elapsedRealtime()
        val channel = channels.openChannel(nodeId, path).await()
        channelStep(path, "channel_opened", start)
        try {
            val output = channels.getOutputStream(channel).await()
            withContext(Dispatchers.IO) {
                output.use {
                    if (!authorize()) throw com.rumi.hermesvoice.core.HermesPlaybackException("audio offer revoked")
                    it.write(bytes)
                    it.flush()
                    channelStep(path, "bytes_written", start)
                }
            }
        } catch (error: Exception) {
            runCatching { channels.close(channel).await() }
            throw error
        }
    }

    override suspend fun sendScopedChannel(path: String, bytes: ByteArray, authorize: () -> Boolean, noEffect: () -> Unit) =
        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { caller ->
            // The platform stream may block in write, flush or close. Its worker must
            // not be a child that the cancelled caller has to join. Cancellation closes
            // the exact resources independently, including a channel that opens late.
            val start = android.os.SystemClock.elapsedRealtime()
            val worker = kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val channelRef = java.util.concurrent.atomic.AtomicReference<ChannelClient.Channel?>()
            val streamRef = java.util.concurrent.atomic.AtomicReference<java.io.OutputStream?>()
            fun closeResources() {
                channelRef.getAndSet(null)?.let { channel ->
                    worker.launch { runCatching { channels.close(channel).await() } }
                }
                streamRef.getAndSet(null)?.let { output ->
                    worker.launch { runCatching { output.close() } }
                }
            }
            caller.invokeOnCancellation {
                cancelled.set(true)
                closeResources()
            }
            worker.launch {
                try {
                    val channel = channels.openChannel(nodeId, path).await()
                    channelRef.set(channel)
                    channelStep(path, "channel_opened", start)
                    if (cancelled.get()) { closeResources(); return@launch }
                    val output = channels.getOutputStream(channel).await()
                    streamRef.set(output)
                    if (cancelled.get()) { closeResources(); return@launch }
                    if (!authorize()) throw com.rumi.hermesvoice.core.HermesPlaybackException("audio offer revoked")
                    if (cancelled.get()) {
                        noEffect()
                        closeResources()
                        return@launch
                    }
                    output.write(bytes)
                    output.flush()
                    channelStep(path, "bytes_written", start)
                    output.close()
                    streamRef.compareAndSet(output, null)
                    channelRef.compareAndSet(channel, null)
                    caller.resumeWith(Result.success(Unit))
                } catch (error: Exception) {
                    closeResources()
                    caller.resumeWith(Result.failure(error))
                }
            }
        }

}

private class WatchSelectionCheck(val node: String, val confirmed: CompletableDeferred<Unit> = CompletableDeferred())

// A response may arrive through a new listener service instance.
private val selectionChecks = ConcurrentHashMap<String, WatchSelectionCheck>()

internal suspend fun confirmWatchSelection(transport: WatchTransport, query: JSONObject): Boolean {
    val nonce = UUID.randomUUID().toString()
    val check = WatchSelectionCheck(transport.nodeId)
    selectionChecks[nonce] = check
    return try {
        withTimeoutOrNull(3_000L) {
            transport.sendMessage(WatchLinkPaths.VOICE_SELECTION_CHECK, query.put("nonce", nonce).toString().encodeToByteArray())
            check.confirmed.await()
            true
        } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    } finally {
        selectionChecks.remove(nonce, check)
    }
}

/**
 * Receives Watch turns (`/hv/v1/turn/<id>` channels), playback ACKs (`/hv/v1/played`) and reader
 * requests (`/hv/v1/reader/request`). Turns are handed to the shared
 * [com.rumi.hermesvoice.core.HermesVoiceCore]; an accepted turn makes its Watch node the playback
 * target, reached through [DataLayerWatchTransport]. Reader requests are answered to the asking
 * node only and never touch voice state. Work outlives this service, so only the application
 * context is used from app-scoped coroutines.
 */
class PhoneWatchListenerService : WearableListenerService() {
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        val path = channel.path
        if(path.startsWith(com.rumi.hermesvoice.core.live.WatchRelayAudio.PREFIX)||path.startsWith(com.rumi.hermesvoice.core.live.WatchLivePcm.PREFIX)){
            PhoneApp.from(applicationContext).liveWatch.audioChannel(channel);return
        }
        val turnId = WatchLinkPaths.turnIdFromPath(path) ?: return
        val context = applicationContext
        val app = PhoneApp.from(context)
        val transport = DataLayerWatchTransport(context, channel.nodeId)
        val wiring = runCatching { app.wiring() }.getOrNull()
        val origin = wiring?.let(app::asyncActionOrigin)
        // In the application scope, as a tracked turn: it outlives this service call and the screen.
        app.launchTurn(turnId, phoneOrigin = false) {
            val client = Wearable.getChannelClient(context)
            // null = unreadable or larger than one frame: rejected below without reaching the orchestrator.
            val bytes = try {
                val input = client.getInputStream(channel).await()
                withContext(Dispatchers.IO) { BoundedRead.readAtMost(input, BoundedRead.FRAME_LIMIT) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val cause = DiagClassify.of(error).cause.let { if (it == DiagCause.UNKNOWN) DiagClassify.causeOfName(error.javaClass.simpleName) else it }
                Log.w(TAG, "watch turn read failed cause=${cause.wire}")
                app.diagnostics.log.record(DiagCode.REQUEST_FAILED, DiagOrigin.WATCH, turnId, fail = DiagClassify.failOf(cause),
                    stage = DiagStage.TRANSFER, cause = cause, modality = DiagModality.VOICE)
                null
            } finally {
                runCatching { client.close(channel).await() }
            }
            if (wiring == null || origin == null || !app.asyncActionCurrent(origin)) {
                runCatching {
                    transport.sendMessage(WatchLinkPaths.STATE, TurnStateMessage(turnId, "rejected", "Set up Hermes on the phone", true).encode())
                }
                return@launchTurn
            }
            Log.i(TAG, "watch turn ${turnId.take(12)} received bytes=${bytes?.size ?: -1}")
            val outcome = wiring.core.watchIntake.onTurnChannel(path, bytes, transport, captureCurrent = { upload ->
                val captureAccount = upload.captureAccount
                val accountMatches = if (captureAccount == null) upload.target == null else captureAccount == wiring.namespace
                app.asyncActionCurrent(origin) && accountMatches
            }) { upload ->
                val target = upload.target
                app.asyncActionCurrent(origin) &&
                    (target == null || (wiring.namespace?.let {
                        confirmWatchSelection(transport, JSONObject().put("turn", upload.turnId).put("target", target).put("account", it))
                    } == true)) &&
                    app.asyncActionCurrent(origin)
            }
            Log.i(TAG, "watch turn ${turnId.take(12)} outcome=${outcome?.javaClass?.simpleName ?: "rejected"}")
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            WatchLinkPaths.PROACTIVE_ACK ->
                PhoneApp.from(this).proactiveFollow.acknowledge(event.sourceNodeId, event.data)
            WatchLinkPaths.VOICE_SELECTION_CONFIRMED -> {
                val nonce = event.data.decodeToString()
                selectionChecks[nonce]?.takeIf { it.node == event.sourceNodeId }?.confirmed?.complete(Unit)
            }
            WatchLinkPaths.LIVE_CONTROL -> PhoneApp.from(this).liveWatch.receive(event.sourceNodeId, event.data)
            FinalRecovery.RECEIPT -> PhoneApp.from(this).finalRecovery.onReceipt(event.sourceNodeId, event.data)
            WatchLinkPaths.PLAYED -> {
                val accepted = runCatching { PhoneApp.from(this).wiring().core.watchAcks.onPlayedMessage(event.sourceNodeId, event.data) }
                if (accepted.getOrNull() != true) Log.w(TAG, "ignored playback ack from ${event.sourceNodeId.take(8)}")
            }
            WatchLinkPaths.PLAY_PROGRESS ->
                runCatching { PhoneApp.from(this).wiring().core.watchAcks.onProgressMessage(event.sourceNodeId, event.data) }
            WatchLinkPaths.STATE_SYNC -> {
                // The asking Watch sees the Phone again: what is still owed to THAT node (and to no other) is sent to it again.
                val app = PhoneApp.from(this)
                val owed = app.watchFailureOutbox.owedTo(event.sourceNodeId)
                if (owed.isNotEmpty()) {
                    val transport = DataLayerWatchTransport(applicationContext, event.sourceNodeId)
                    app.appScope.launch {
                        for (failure in owed) runCatching {
                            transport.sendMessage(WatchLinkPaths.STATE, TurnStateMessage(failure.turnId, "done", failure.detail, true).encode())
                        }
                    }
                }
            }
            WatchLinkPaths.STATE_ACK -> {
                val ack = TurnStateMessage.decode(event.data)
                val settled = ack != null && PhoneApp.from(this).watchFailureOutbox.acknowledge(ack.turnId, event.sourceNodeId)
                Log.i(TAG, "watch failure acknowledgement from=${event.sourceNodeId.take(8)} settled=$settled")
            }
            WatchLinkPaths.CANCEL -> {
                val request = TurnStateMessage.decode(event.data)
                val stopped = request != null && runCatching {
                    PhoneApp.from(this).wiring().core.watchIntake.cancelTurn(request.turnId, event.sourceNodeId)
                }.getOrNull() == true
                Log.i(TAG, "watch stop request from=${event.sourceNodeId.take(8)} stopped=$stopped")
            }
            WatchLinkPaths.REPLAY -> {
                val request = ReplayRequest.decode(event.data)
                if (request == null) Log.i(TAG, "watch replay request ignored: unreadable")
                else {
                    val app = PhoneApp.from(this)
                    val transport = DataLayerWatchTransport(applicationContext, event.sourceNodeId)
                    val node = event.sourceNodeId
                    app.appScope.launch {
                        val accepted = runCatching { app.wiring().core.watchIntake.replayReply(request, node, transport) }.getOrNull() == true
                        Log.i(TAG, "watch replay request accepted=$accepted")
                    }
                }
            }
            WatchLinkPaths.PRIVATE_AUDIO -> {
                val confirmed = runCatching { PhoneApp.from(this).privateAudio.onReceipt(event.data) }.getOrDefault(false)
                Log.i(TAG, "watch private-audio receipt from=${event.sourceNodeId.take(8)} confirmed=$confirmed")
            }
            WatchLinkPaths.DIAG_RESPONSE -> PhoneApp.from(this).diagnostics.onWatchResponse(event.sourceNodeId, event.data)
            WatchLinkPaths.STORAGE_RESULT -> PhoneApp.from(this).watchStorage.onResult(event.sourceNodeId, event.data)
            WatchLinkPaths.READER_REQUEST -> answerReader(event.sourceNodeId, event.data)
            WatchLinkPaths.WAKE_CLAIM -> answerWakeClaim(event.sourceNodeId, event.data)
        }
    }

    /**
     * "Both": the Watch asks for, renews or releases the wake claim. The Phone decides
     * ([com.rumi.hermesvoice.core.wake.WakeAdmission]) with the Watch's node id taken from the Data
     * Layer, and answers that node only. No answer (Phone not set up) makes the Watch fail closed.
     */
    private fun answerWakeClaim(nodeId: String, data: ByteArray) {
        val context = applicationContext
        val app = PhoneApp.from(context)
        val wiring = runCatching { app.wiring() }
            .onFailure { Log.w(TAG, "wake claim unavailable reason=wiring cause=${it.javaClass.simpleName}") }
            .getOrNull() ?: return
        val verdict = WakeClaimService.handle(wiring.core.wakeAdmission, nodeId, data)
        Log.i(TAG, "wake claim verdict=${verdict?.verdict ?: "released"} holder=${wiring.core.wakeAdmission.holder()} " +
            "epoch=${wiring.core.wakeAdmission.epoch}")
        verdict ?: return
        app.appScope.launch {
            runCatching { Wearable.getMessageClient(context).sendMessage(nodeId, WatchLinkPaths.WAKE_VERDICT, verdict.encode()).await() }
                .onFailure { Log.w(TAG, "wake verdict send unconfirmed cause=${it.javaClass.simpleName}") }
        }
    }

    private fun answerReader(nodeId: String, data: ByteArray) {
        val context = applicationContext
        val app = PhoneApp.from(context)
        val request = ReaderRequest.decode(data) ?: return
        // Bind at listener admission, before the application coroutine can be delayed.
        val scope = app.sessionListScope()
        val requestedNamespace = app.bodyScope()
        val url = app.settings.dashboardUrl
        val profile = app.settings.profile
        // Tell the asking Watch, at once, that this app holds this exact request (also a repeat that is still being served): its own
        // sendMessage succeeding says only that the message left the Watch. Best effort; the answer below is unchanged.
        runCatching { Wearable.getMessageClient(context).sendMessage(nodeId, WatchLinkPaths.READER_ACCEPTED, ReaderAccepted.of(request).encode()) }
        val carriedRetries = app.readerLedger.admit(nodeId, request) ?: return
        var retriesSpent: Int? = null
        var recovery = false
        var recoveryScope: String? = null
        val fixedRead = request.kind == ReaderKind.ROUTING || request.kind == ReaderKind.LIVE
        app.appScope.launch {
          try {
            if(app.bodyScope()!=requestedNamespace || app.settings.dashboardUrl!=url || app.settings.profile!=profile) return@launch
            val wiring = runCatching { app.wiring() }.getOrNull()
            val origin = wiring?.let(app::asyncActionOrigin)
            fun current() = app.bodyScope() == requestedNamespace && app.settings.dashboardUrl == url && app.settings.profile == profile &&
                origin != null && app.asyncActionCurrent(origin)
            // A list part goes to the asking Watch at once, under the same account, connection and scope fences as the answer, without
            // finals and without waiting for the Data Layer task: the answer below still settles the read.
            val sendPart: suspend (ByteArray) -> Unit = part@{ bytes ->
                val part = ReaderResponse.decode(bytes) ?: return@part
                val currentScope = app.sessionListScope()
                if (origin == null || currentScope == null || scope != currentScope || !current()) return@part
                val scoped = app.finalRecovery.reader(nodeId, part.copy(scope = currentScope, bodyScope = origin.namespace)).copy(finals = emptyList())
                if (scoped.ok && scoped.part > 0) runCatching { Wearable.getMessageClient(context).sendMessage(nodeId, WatchLinkPaths.READER_RESPONSE, scoped.encode()) }
            }
            val response = when {
                wiring == null -> ReaderResponse(request.reqId, request.kind, ok = false, error = ReaderError.NOT_CONFIGURED,
                    sessionId = request.sessionId).encode()
                app.tokens.load() == null -> ReaderResponse(request.reqId, request.kind, ok = false, error = ReaderError.SIGN_IN_REQUIRED,
                    sessionId = request.sessionId).encode()
                else -> {
                    // App-owned recovery is requested once this read was answered, not here, where its own list and history reads
                    // would compete with the Watch's read on the same dashboard.
                    // A fixed read is the Watch looking at a record; it asks nothing of recovery (a Live reader re-reads while it is on screen).
                    recovery = !fixedRead
                    recoveryScope = origin?.namespace
                    PhoneReaderService(wiring.core.sessions, readLog = { Log.i(TAG, it) }, stillCurrent = ::current,
                        liveTranscript = { offset, limit -> origin?.namespace?.let { namespace -> app.liveTranscript.open(namespace); app.liveTranscript.page(namespace, offset, limit) } })
                        .handle(data, carriedRetries, onPart = sendPart) { retriesSpent = it }
                }
            } ?: return@launch
            val currentScope = app.sessionListScope()
            val decoded = ReaderResponse.decode(response) ?: return@launch
            // A list/history read of the previous connection/account cannot be relabelled as the new one.
            val currentAuthLoss = currentScope == null && decoded.error == ReaderError.SIGN_IN_REQUIRED &&
                origin != null && app.asyncActionCurrent(origin, authLost = true)
            val currentOrigin = origin != null && app.asyncActionCurrent(origin)
            val currentUnconfigured = origin == null && decoded.error == ReaderError.NOT_CONFIGURED && scope == currentScope &&
                app.settings.dashboardUrl == url && app.settings.profile == profile && app.bodyScope() == requestedNamespace
            val scoped = if ((scope == currentScope && currentOrigin) || currentAuthLoss || currentUnconfigured)
                decoded.copy(scope = currentScope, bodyScope = origin?.namespace?.takeIf { currentOrigin }) else
                ReaderResponse(request.reqId, request.kind, ok = false, error = ReaderError.UNAVAILABLE,
                    sessionId = request.sessionId, scope = currentScope)
            val scopedBytes = if (scoped.ok && scoped.scope != null && !fixedRead) app.finalRecovery.reader(nodeId, scoped).encode() else scoped.encode()
            // The LOCAL wait for this answer's Data Layer task is bounded (as FinalRecovery.send): when it ends unresolved the delivery is
            // UNKNOWN. The task is neither cancelled nor sent again, and the read is released below either way; no outcome is a receipt.
            val sent: Boolean? = try {
                withTimeoutOrNull(ANSWER_SEND_WAIT_MS) {
                    Wearable.getMessageClient(context).sendMessage(nodeId, WatchLinkPaths.READER_RESPONSE, scopedBytes).await()
                    true
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                false
            }
            Log.i(TAG, "reader ${request.kind.wire} req=${request.reqId.take(12)} to=${nodeId.take(8)} bytes=${response.size} " +
                "sent=${sent ?: "unknown"}")
          } finally {
            app.readerLedger.finish(nodeId, request.reqId, retriesSpent)
            if (recovery) app.finalRecovery.requestReconcile(recoveryScope)
          }
        }
    }

    companion object {
        private const val TAG = "HermesVoiceWatch"

        /** The local wait for a reader answer's Data Layer task; its delivery is unknown after it. */
        private const val ANSWER_SEND_WAIT_MS = 5_000L
    }
}

/** Whether a reachable Watch node advertises the Hermes Voice Watch capability (the app is installed there). */
object WatchPresence {
    fun watch(context: Context, changed: () -> Unit): AutoCloseable {
        val client = Wearable.getCapabilityClient(context.applicationContext)
        val listener = CapabilityClient.OnCapabilityChangedListener { changed() }
        client.addListener(listener, WatchLinkPaths.CAPABILITY_WATCH)
        return AutoCloseable { client.removeListener(listener, WatchLinkPaths.CAPABILITY_WATCH) }
    }

    suspend fun reachable(context: Context): Boolean = Wearable.getCapabilityClient(context)
        .getCapability(WatchLinkPaths.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE).await().nodes.isNotEmpty()
}

/** Publishes the Watch settings as a Data Layer item the Watch observes. */
object WatchSettingsSync {
    suspend fun publish(context: Context, settings: WatchSettings) {
        val effective = PhoneApp.from(context).settings.voiceOutput.effective(settings)
        val request = PutDataMapRequest.create(WatchLinkPaths.SETTINGS).apply {
            dataMap.putString("json", effective.toJson())
            dataMap.putLong("updated_at", System.currentTimeMillis())
        }.asPutDataRequest().setUrgent()
        FieldTrace.current?.event("private_publish", "value" to settings.privateAudio, "revision" to settings.revision)
        Wearable.getDataClient(context).putDataItem(request).await()
    }
}

/** Publishes whether this Phone has an account for Live, as a retained Data Layer item a hidden or unreachable Watch still hears. */
object LiveAccountSync {
    suspend fun publish(context: Context, item: com.rumi.hermesvoice.core.watchlink.LiveAccountItem) {
        val request = PutDataMapRequest.create(WatchLinkPaths.LIVE_ACCOUNT).apply {
            dataMap.putString("json", item.toJson())
        }.asPutDataRequest().setUrgent()
        Wearable.getDataClient(context).putDataItem(request).await()
    }
}

/** Publishes the count of answered wake requests as a Data Layer item the Watch reads before it listens. */
object WakeEpochSync {
    suspend fun publish(context: Context, item: WakeEpochItem) {
        val request = PutDataMapRequest.create(WatchLinkPaths.WAKE_EPOCH).apply {
            dataMap.putString("json", item.toJson())
        }.asPutDataRequest().setUrgent()
        Wearable.getDataClient(context).putDataItem(request).await()
    }
}
