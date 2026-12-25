package com.rumi.hermesvoice.phone

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rumi.hermesvoice.core.*
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.notify.*
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.*
import com.rumi.hermesvoice.lab.J96Lab
import com.rumi.hermesvoice.phone.live.LiveDebtKey
import com.rumi.hermesvoice.phone.live.LiveRowRule
import com.rumi.hermesvoice.phone.live.PhoneLiveFollow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class J96UnspokenSuppressionLabTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app = PhoneApp.from(J96Lab.context)
    private val session = "${J96Lab.prefix}-chat"
    private val scope = "${J96Lab.prefix}-scope"
    private val lease = "live-${"$session|PHONE|null".hashCode()}"
    private val turn = "live-turn-${J96Lab.nonce}"
    private val legacy = mapOf(
        lease to "2 Live updates saved here, not spoken. Latest: Synthetic update",
        "$lease-unplayed-11" to "A reply from a conversation is saved in that conversation",
        "$turn-unplayed-12" to "A reply from a conversation is saved in that conversation",
        "$lease-13" to "Live update saved here, not spoken: Synthetic update",
    )
    private val manager get() = J96Lab.manager

    @Test fun textSurvivesWithoutFailureControls() {
        ReplyAlertNotifier.createChannel(app)
        J96Lab.requireReplyChannels()
        val prefs = app.getSharedPreferences(scope, Context.MODE_PRIVATE)
        val store = SharedPreferencesKeyValueStore(prefs)
        val baseline = J96Lab.active().associate { it.key to it.postTime }
        val chatTag = "reply/$session"
        val posted = mutableListOf<ReplyAlert>()
        val rows = listOf("Synthetic update one", "Synthetic update two", "Synthetic Watch final", "Synthetic Phone final")
            .mapIndexed { index, text -> HistoryMessage(9L + index, "assistant", text, 100.0 + index, finishReason = "stop") }
        try {
            seedLegacy()
            startupCleanup()
            fun verifyShade(expected: HistoryMessage?) {
                // Allow deferred posts to reach system_server before making a negative observation.
                SystemClock.sleep(500)
                val changed = J96Lab.active().filter { baseline[it.key] != it.postTime }
                    // Android's own summary of several ungrouped alerts, which it posts and removes when it gets to it. The app posts no summary.
                    .filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
                    .filter { it.id == 7 || it.id == 49 || it.notification.channelId in
                        setOf(ReplyAlertContent.CHANNEL_ID, ReplyAlertContent.QUIET_CHANNEL_ID) }
                assertEquals("unexpected new alert", if (expected == null) 0 else 1, changed.size)
                if (expected != null) {
                    val arrival = changed.single()
                    assertEquals(7, arrival.id)
                    assertEquals(chatTag, arrival.tag)
                    assertTrue(arrival.notification.actions.isNullOrEmpty())
                    assertEquals(ReplyAlertContent.TITLE, arrival.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                    assertEquals(expected.text, arrival.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                }
            }
            verifyShade(null)
            val received = ReceivedConversations(store) { scope }
            assertTrue(received.ingest(session, rows.take(2), baseline = false, watch = false))
            J96Lab.onMain {
                // Simulation of Live media accepting the report but never returning evidence of output.
                val follow = PhoneLiveFollow(app, app.live, store)
                val key = LiveDebtKey(scope, session, app.live.callOrigin(), app.live.callNode())
                follow.bind(key, HistoryPage(session, emptyList(), 0), app.live.clockNow())
                for (row in rows.take(2)) {
                    val id = row.rowId
                    // The queued report is owed until the first actual offer ends unheard.
                    follow.reportUnspoken(scope, session, id, offered = false)
                    assertTrue(id in follow.rowsOwed(key))
                    assertEquals(LiveRowRule.TELL, follow.rowRule(scope, session, id))
                    follow.reportDispatched(scope, session, id)
                    follow.reportUnspoken(scope, session, id, offered = true)
                    assertEquals(LiveRowRule.SKIP, follow.rowRule(scope, session, id))
                    assertFalse(id in follow.rowsOwed(key))
                }
            }
            verifyShade(null)
            for ((origin, row) in listOf(VoiceOrigin.WATCH to rows[2], VoiceOrigin.PHONE to rows[3])) {
                val final = failedPlayback(origin, row, store)
                assertEquals(row.text, final.text)
                assertFalse(final.heard || final.cancelled)
                assertNull(final.noticeTitle)
                assertEquals(row.rowId, final.canonicalRowId)
                // Record the canonical address before the simulated history row arrives.
                val node = (final.sink as? WatchPlaybackSink)?.nodeId
                assertEquals(origin == VoiceOrigin.WATCH, node != null)
                assertTrue(received.expect(session, row.rowId, node, final.quiet))
                assertTrue(received.ingest(session, listOf(row), baseline = false, watch = false))
                // Ordinary arrival is still allowed. Exercise the real local notifier, including
                // the fallback when the simulated Watch link cannot take its arrival message.
                posted += ReplyAlert(final.identity, session)
                runBlocking {
                    val alerts = ReplyAlerts(ReplyAlertLedger(store), ReplyAlertNotifier(app), this)
                    assertEquals(ReplyAlertResult.SHOWN_HERE, alerts.dispatch(final))
                }
                J96Lab.await("ordinary arrival") { all -> all.any { it.tag == chatTag &&
                    it.notification.extras.getString(ReplyAlertContent.EXTRA_IDENTITY) == final.identity } }
                verifyShade(row)
            }
            startupCleanup()
            verifyShade(rows.last())
            val restored = ReceivedConversations(SharedPreferencesKeyValueStore(prefs)) { scope }
            val history = rows.map { row ->
                val saved = checkNotNull(restored.canonicalRow(session, row.rowId))
                assertEquals(row.text, saved.getString("text"))
                row.copy(text = saved.getString("text"))
            }
            assertEquals(rows.takeLast(2).map { it.text }, UnplayedReplyStore(store).all().map { it.text })
            checkChat(history)
            verifyShade(history.last())
            J96Lab.record("suppression", JSONObject().put("removed", legacy.size).put("stored", history.size))
        } finally {
            legacy.keys.forEach { manager.cancel(it, 49) }
            manager.cancel(chatTag, 7)
            J96Lab.active().filter { it.tag.orEmpty().contains(J96Lab.nonce) }.forEach { manager.cancel(it.tag, it.id) }
            posted.forEach { alert ->
                PendingIntent.getActivity(app, alert.identity.hashCode(), ReplyAlertNotifier.openIntent(app, alert),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.cancel()
            }
            app.deleteSharedPreferences(scope)
            J96Lab.await("suppression cleanup") { all -> all.none { it.tag in legacy || it.tag == chatTag } }
        }
    }

    // Simulation of J95's showLiveNotice: same lease/turn/per-item tags, channels, ID, title,
    // tap destination and BigText payload. These notices did not carry a replay action.
    private fun seedLegacy() {
        val tap = PendingIntent.getActivity(app, 49, Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        for ((tag, text) in legacy) {
            val quiet = "-unplayed-" in tag
            val channel = if (quiet) ReplyAlertContent.QUIET_CHANNEL_ID else ReplyAlertContent.CHANNEL_ID
            val publicVersion = NotificationCompat.Builder(app, channel).setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle(ReplyAlertContent.PUBLIC_TITLE).setContentText(ReplyAlertContent.PUBLIC_BODY).build()
            val builder = NotificationCompat.Builder(app, channel).setSmallIcon(R.drawable.ic_stat_voice)
                .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
                .setPublicVersion(publicVersion)
                .setContentTitle("Live could not say this").setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(tap).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            if (quiet) builder.setSilent(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            manager.notify(tag, 49, builder.build())
        }
        J96Lab.await("J95 failures") { all -> all.count { it.id == 49 && it.tag in legacy } == legacy.size }
    }

    private fun startupCleanup() {
        // Same idempotent entry point as PhoneApp.onCreate, without restarting unrelated services.
        ReplyAlertNotifier(app).cancelLegacyUnspoken()
        J96Lab.await("startup cleanup") { all -> all.none { it.id == 49 && it.tag in legacy } }
    }

    private fun failedPlayback(origin: VoiceOrigin, row: HistoryMessage, store: KeyValueStore): FinalReply = runBlocking {
        // Simulate the external Hermes completion and TTS bytes. No recorder, sockets or audio device.
        val speech = object : HermesSpeechGateway {
            override suspend fun transcribe(audio: ByteArray, mimeType: String) = error("no microphone")
            override suspend fun speak(text: String) = SpokenAudio(byteArrayOf(1, 2, 3), "audio/mpeg")
        }
        val gateway = object : HermesConversationPort {
            override suspend fun create(source: String, title: String, seedInstruction: String, hidden: Boolean) = error("direct")
            override suspend fun submit(storedSessionId: String, text: String, attachments: List<OutgoingAttachment>): SubmittedTurn {
                check(storedSessionId == session)
                return object : SubmittedTurn {
                    override val submitStatus = "streaming"
                    override val attributable = true
                    override suspend fun collect(timeoutMs: Long, onEvent: suspend (RecipientEvent) -> Unit) {
                        onEvent(RecipientEvent.Complete(row.text, "complete", row.rowId))
                    }
                    override fun release() {}
                }
            }
        }
        val acks = WatchAckRegistry()
        var refused = 0
        // Simulate only the external endpoint. The Watch frame, ACK registry and sink are real.
        val transport = object : WatchTransport {
            override val nodeId = "synthetic-watch"
            override suspend fun sendMessage(path: String, bytes: ByteArray) = error("simulated link unavailable")
            override suspend fun sendChannel(path: String, bytes: ByteArray) {
                val play = PlayRequest.fromFrame(LinkFrame.decode(bytes))
                val ack = play.role == SpokenRole.ACK.name
                if (!ack) {
                    check(play.role == SpokenRole.FINAL.name)
                    refused++
                }
                check(acks.onPlayedMessage(nodeId, PlayedAck(play.turnId, play.sequence, ack,
                    if (ack) "" else "player_error").encode()))
            }
        }
        val sink = if (origin == VoiceOrigin.WATCH) WatchPlaybackSink(transport, acks)
            else PlaybackSink { _, cue ->
                if (cue.role == SpokenRole.ACK) return@PlaybackSink
                check(cue.role == SpokenRole.FINAL)
                refused++
                throw HermesPlaybackException("simulated player refusal")
            }
        val allowed = DestinationAllowlist.create(listOf(DestinationEntry("lab", session)), null)
        val finals = mutableListOf<FinalReply>()
        val engine = VoiceTurnOrchestrator(speech, gateway, config = { VoiceTurnConfig(null, allowed, ResponsePlaybackSettings()) },
            unplayedStore = UnplayedReplyStore(store), finalReply = { finals.add(it) })
        val turn = "${J96Lab.prefix}-${row.rowId}"
        val outcome = withTimeout(15_000) {
            engine.run(VoiceTurnRequest(turn, origin, ByteArray(0), "text/plain", sink,
                recognizedText = "Synthetic request", routing = TurnRouting.Direct(session),
                originNodeId = if (origin == VoiceOrigin.WATCH) transport.nodeId else ""))
        }
        assertTrue(outcome.toString(), outcome is VoiceTurnOutcome.DeliveredResponseFailed)
        assertEquals("Delivered to lab", VoiceOutcomeText.describe(outcome))
        assertEquals(1, refused)
        assertEquals(origin, finals.single().target)
        assertTrue(engine.unplayedReplies.value.any { it.identity == finals.single().identity })
        finals.single()
    }

    private fun checkChat(history: List<HistoryMessage>) {
        val selected = OwnedSession(session, OwnedRole.CONVERSATION, "Synthetic", "lab", "", false, 1L)
        val state = PhoneUiState(signedIn = true, history = history, selected = selected)
        compose.setContent {
            HermesVoiceTheme(dark = true) {
                ChatPane(session, history, false, "", emptyList(), {}, {}, {}, {}, {},
                    voiceActions = { ConversationVoiceActions(state, selected) {} })
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("message_${history.last().rowId}", useUnmergedTree = true).assertIsDisplayed()
        for (tag in listOf("unplayed_replies", "unplayed_0", "unplayed_play_0", "unplayed_unavailable_0",
                "unplayed_background_action", "unplayed_background_status", "reader_notice", "pending_requests"))
            compose.onNodeWithTag(tag, useUnmergedTree = true).assertDoesNotExist()
        for (label in listOf("Play again", "Replay", "Retry", "not spoken", "not played", "could not say"))
            compose.onNodeWithText(label, substring = true, ignoreCase = true).assertDoesNotExist()
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val gap = bounds("composer_row").top - bounds("chat_list").bottom
        // Only ChatPane's normal 8 dp composer padding, no empty warning panel.
        assertEquals(8f * compose.activity.resources.displayMetrics.density, gap, 2f)
    }
}
