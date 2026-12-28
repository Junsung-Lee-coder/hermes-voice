package com.rumi.hermesvoice.watch

import com.rumi.hermesvoice.core.diag.FieldTrace
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.rumi.hermesvoice.core.diag.DiagWire
import com.rumi.hermesvoice.core.diag.DiagWireV2
import com.rumi.hermesvoice.core.watchlink.BoundedRead
import com.rumi.hermesvoice.core.watchlink.LinkFrame
import com.rumi.hermesvoice.core.watchlink.PlayRequest
import com.rumi.hermesvoice.core.watchlink.PlayedAck
import com.rumi.hermesvoice.core.watchlink.TurnStateMessage
import com.rumi.hermesvoice.core.watchlink.WatchTalkState
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Phone → Watch: playback channels, stage/stop messages, reader responses and the settings data
 * item. Work continues in the app scope after this service returns, so only the application
 * context is used there.
 */
class WatchListenerService : WearableListenerService() {
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (!channel.path.startsWith(WatchLinkPaths.PLAY_PREFIX)) return
        val context = applicationContext
        val app = WatchApp.from(context)
        // Capture before queuing/reading: local Stop revokes already-open channels, not future
        // legitimate Phone-origin replies admitted in the new generation.
        val receivedGeneration = app.playbackStopGeneration
        val parts = channel.path.removePrefix(WatchLinkPaths.PLAY_PREFIX).split('/')
        val seq = parts.getOrNull(1)?.toIntOrNull()
        if (seq != null && WatchLinkPaths.isValidTurnId(parts[0])) FieldTrace.current?.clip("channel_received", parts[0], seq)
        app.scope.launch {
            val client = Wearable.getChannelClient(context)
            val request = runCatching {
                val input = client.getInputStream(channel).await()
                val bytes = withContext(Dispatchers.IO) { BoundedRead.readAtMost(input, BoundedRead.FRAME_LIMIT) } ?: error("too large")
                PlayRequest.fromFrame(LinkFrame.decode(bytes)).also {
                    check(WatchLinkPaths.playPath(it.turnId, it.sequence, it.proactiveBodyScope, it.proactiveGeneration) == channel.path ||
                        WatchLinkPaths.playPath(it.turnId, it.sequence) == channel.path) { "path mismatch" }
                }
            }
            runCatching { client.close(channel).await() }
            request.onSuccess { app.playReceived(it, channel.nodeId, receivedGeneration) }.onFailure {
                // Tell the Phone so it does not wait for the ack timeout.
                val body = parts.getOrNull(2)?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                val generation = parts.getOrNull(3)?.toLongOrNull()?.takeIf { it >= 0 }
                if (parts.size == 4 && seq != null && seq >= 0 && WatchLinkPaths.isValidTurnId(parts[0]) && body != null && generation != null) {
                    app.refuseScopedFrame(channel.nodeId, parts[0], seq, body, generation)
                } else if (parts.size == 2 && seq != null && WatchLinkPaths.isValidTurnId(parts[0])) {
                    FieldTrace.current?.clip("clip_refused", parts[0], seq, "reason" to "bad_frame", error = it)
                    val start = android.os.SystemClock.elapsedRealtime()
                    val sent = runCatching {
                        Wearable.getMessageClient(context).sendMessage(channel.nodeId, WatchLinkPaths.PLAYED,
                            PlayedAck(parts[0], seq, false, "bad audio frame").encode()).await()
                    }
                    FieldTrace.current?.clip("ack_sent", parts[0], seq, "ok" to false, "sent" to sent.isSuccess,
                        "ms" to (android.os.SystemClock.elapsedRealtime() - start), error = sent.exceptionOrNull())
                }
            }
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        val app = WatchApp.from(this)
        when (event.path) {
            WatchLinkPaths.LIVE_STATUS -> app.scope.launch { app.live.onStatus(event.sourceNodeId, event.data) }
            "/hv/v1/finals/intake" -> app.onSessionFinals(event.sourceNodeId, event.data)
            "/hv/v1/finals/receipt_ack" -> app.onSessionFinalReceipt(event.sourceNodeId, event.data)
            WatchLinkPaths.VOICE_SELECTION_CHECK -> app.scope.launch { app.confirmVoiceSelection(event.sourceNodeId, event.data) }
            WatchLinkPaths.STATE -> TurnStateMessage.decode(event.data)?.let { state ->
                // The Phone node is needed only to acknowledge a "not sent" end to it.
                val source = if (state.terminal && WatchTalkState.isRetainedFailure(state.detail)) event.sourceNodeId else null
                app.scope.launch { app.onPhoneState(state, source) }
            }
            WatchLinkPaths.STOP -> TurnStateMessage.decode(event.data)?.let { app.scope.launch { app.stopFromPhone(event.sourceNodeId, it) } }
            WatchLinkPaths.DIAG_REQUEST -> app.onDiagRequest(event.sourceNodeId, event.data, DiagWire.SCHEMA)
            WatchLinkPaths.DIAG_REQUEST_V2 -> app.onDiagRequest(event.sourceNodeId, event.data, DiagWireV2.SCHEMA)
            WatchLinkPaths.DIAG_REQUEST_V3 -> app.onDiagRequest(event.sourceNodeId, event.data, DiagWireV2.SCHEMA_3)
            WatchLinkPaths.STORAGE_DELETE -> {
                val source = event.sourceNodeId
                val data = event.data
                app.scope.launch { app.onStorageDelete(source, data) }
            }
            WatchLinkPaths.WAKE_VERDICT -> {
                val source = event.sourceNodeId
                val data = event.data
                app.scope.launch { app.onWakeVerdict(source, data) }
            }
            WatchLinkPaths.NAVIGATE -> {
                val source = event.sourceNodeId
                val data = event.data
                app.scope.launch { app.onNavigation(source, data) }
            }
            WatchLinkPaths.PROACTIVE -> {
                app.scope.launch { app.onProactiveAlert(event.sourceNodeId, event.data) }
            }
            WatchLinkPaths.REPLY -> {
                val data = event.data
                app.scope.launch { app.onReplyAlert(data) }
            }
            WatchLinkPaths.READER_RESPONSE -> {
                val source = event.sourceNodeId
                val data = event.data
                app.scope.launch { app.onReaderResponse(source, data) }
            }
            WatchLinkPaths.READER_ACCEPTED -> {
                val source = event.sourceNodeId
                val data = event.data
                app.scope.launch { app.onReaderAccepted(source, data) }
            }
        }
    }

    override fun onDataChanged(events: DataEventBuffer) {
        val app = WatchApp.from(this)
        events.filter { it.type == DataEvent.TYPE_CHANGED }.forEach { event ->
            val json = DataMapItem.fromDataItem(event.dataItem).dataMap.getString("json") ?: return@forEach
            when (event.dataItem.uri.path) {
                WatchLinkPaths.SETTINGS -> app.scope.launch { app.applySettings(json) }
                WatchLinkPaths.WAKE_EPOCH -> app.scope.launch { app.applyWakeEpoch(json) }
                WatchLinkPaths.LIVE_ACCOUNT -> {
                    val node = event.dataItem.uri.host ?: return@forEach
                    app.scope.launch { app.applyLiveAccountFrom(node, json) }
                }
            }
        }
    }
}
