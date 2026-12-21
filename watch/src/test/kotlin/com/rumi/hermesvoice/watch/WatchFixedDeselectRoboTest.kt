package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ActivityScenario
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItemBuffer
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.live.WatchLiveSelection
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.LinkFrame
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.watchlink.TurnStateMessage
import com.rumi.hermesvoice.core.watchlink.TurnTrigger
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchFixedDeselectRoboTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var app: WatchApp
    private lateinit var channels: ChannelClient
    private lateinit var scenario: ActivityScenario<WatchActivity>
    private val sent = Collections.synchronizedList(mutableListOf<Pair<String, ByteArray>>())
    private val uploads = ConcurrentHashMap<String, ByteArray>()
    private val answered = mutableSetOf<String>()
    private val alpha = ReaderSessionRow("alpha-id", "Alpha", "alpha", "", 0.0)
    private val scope = "a".repeat(64)

    @Before fun setUp() {
        WatchVoiceService.running?.finish()
        app = RuntimeEnvironment.getApplication() as WatchApp
        app.localStore.putString("live_control_id", "")
        app.localStore.putString("live_control_node", "")
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        stubWearable()
        app.applySettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true, revision = 100).toJson())
        scenario = ActivityScenario.launch(WatchActivity::class.java)
        idle(500)
        assertEquals(LoadStatus.READY, app.reader.value.sessions.status)
    }

    @After fun tearDown() {
        app.live.end()
        idle(100)
        if (::scenario.isInitialized) scenario.close()
        WatchVoiceService.running?.finish()
        unmockkAll()
    }

    @Test fun tappingRoutingClearsTheSelectionAndShowsItsRecord() = checkReader(FixedReader.ROUTING)

    @Test fun tappingLiveClearsTheSelectionAndShowsItsRecord() = checkReader(FixedReader.LIVE)

    private fun checkReader(kind: FixedReader) {
        selectAlphaAndBack()
        val before = messages().size

        tap("session_fixed_${kind.wire}")

        assertNull(app.reader.value.selectedSessionId)
        assertEquals(ReaderSurface.FIXED, app.reader.value.surface)
        assertEquals(kind, app.reader.value.fixed?.kind)
        assertEquals(LoadStatus.READY, app.reader.value.fixed?.history?.status)
        compose.onNodeWithText(recordText(ReaderKind.of(kind))).assertExists()
        assertOnlyReaderRequest(kind, before)
        assertOpenLog(kind, selectionCleared = true)

        back()
        assertUnselectedList()
        compose.onNodeWithTag("reader_root").performTouchInput { swipeLeft(durationMillis = 300) }
        idle(100)
        assertUnselectedList()
    }

    @Test fun theNextUploadHasNoTargetUntilAlphaIsSelectedAgain() {
        selectAlphaAndBack()
        tap("session_fixed_routing")
        back()

        val unselected = newTurn()
        val unselectedHeader = uploadHeader(unselected)
        assertFalse(unselectedHeader.has("target"))
        assertEquals(scope, unselectedHeader.getString("capture_account"))
        scenario.onActivity { app.onPhoneState(TurnStateMessage(unselected, "responding", "", false), PHONE) }

        tap("session_alpha")
        assertEquals(alpha.id, app.reader.value.selectedSessionId)
        val selectedHeader = uploadHeader(newTurn())
        assertEquals(alpha.id, selectedHeader.getString("target"))
        assertEquals(scope, selectedHeader.getString("capture_account"))
    }

    @Test fun aTurnCapturedBeforeTheClearFailsTheExistingSelectionCheck() {
        selectAlphaAndBack()
        val turn = newTurn()
        tap("session_fixed_live")
        scenario.onActivity { app.uploadRecognized(turn, "synthetic request") }
        idle(100)

        assertEquals(WatchPhase.IDLE, app.talk.value.phase)
        assertEquals("Not sent: the Watch conversation selection or sign-in changed. Try again", app.talk.value.line)
        verify(exactly = 0) { channels.openChannel(any(), any()) }
    }

    @Test fun openingAndBackingOutOfEitherEntryKeepsAnActiveLivePeer() {
        selectAlphaAndBack()
        val peer = liveCall()
        val start = liveControls(0).single { it.getString("op") == "start" }
        val captured = checkNotNull(WatchLiveSelection.read(start))
        val control = start.getString("id")
        val query = captured.writeTo(JSONObject().put(WatchLiveSelection.CHECK_CONTROL, control)
            .put("nonce", java.util.UUID.randomUUID().toString()))
        assertEquals(alpha.id, captured.target)
        assertEquals(scope, captured.account)
        assertTrue(app.live.confirmsSelection(PHONE, query))
        assertFalse(app.live.confirmsSelection("another-phone", query))

        for (kind in FixedReader.entries) {
            val before = messages().size
            tap("session_fixed_${kind.wire}")
            assertOnlyReaderRequest(kind, before, selectionUpdate = kind == FixedReader.ROUTING)
            assertFalse(app.live.confirmsSelection(PHONE, query))
            assertOpenLog(kind, selectionCleared = kind == FixedReader.ROUTING)
            back()
            assertUnselectedList()
            assertTrue(app.live.state.value.active && app.live.state.value.inputActive)
            assertFalse(peer.closed || peer.silenced)
            val controls = liveControls(before)
            if (kind == FixedReader.ROUTING) {
                val update = controls.single()
                assertEquals(WatchLiveSelection.UPDATE, update.getString("op"))
                assertEquals(control, update.getString("id"))
                assertEquals(WatchLiveSelection(null, captured.revision + 1, scope), WatchLiveSelection.read(update))
            } else assertTrue(controls.isEmpty())
        }
    }

    @Test fun liveStartSendsExplicitNoneUntilTheWatchSelectsAlphaAgain() {
        selectAlphaAndBack()
        tap("session_fixed_routing")
        back()
        val before = messages().size
        scenario.onActivity { assertTrue(app.voice.onTalkPressed()) }
        idle(100)
        val first = liveControls(before).single { it.getString("op") == "start" }
        val cleared = checkNotNull(WatchLiveSelection.read(first))
        assertTrue(first.has("target") && first.isNull("target"))
        assertEquals(scope, cleared.account)
        scenario.onActivity { app.live.end() }
        idle(100)

        tap("session_alpha")
        val after = messages().size
        scenario.onActivity { assertTrue(app.voice.onTalkPressed()) }
        idle(100)
        val second = liveControls(after).single { it.getString("op") == "start" }
        assertEquals(WatchLiveSelection(alpha.id, cleared.revision + 1, scope), WatchLiveSelection.read(second))
    }

    private fun selectAlphaAndBack() {
        tap("session_alpha")
        assertEquals(ReaderSurface.CHAT, app.reader.value.surface)
        back()
        assertEquals(ReaderSurface.SESSIONS, app.reader.value.surface)
        assertEquals(alpha.id, app.reader.value.selectedSessionId)
    }

    private fun assertUnselectedList() {
        compose.onNodeWithTag("session_list").assertExists()
        assertEquals(ReaderSurface.SESSIONS, app.reader.value.surface)
        assertNull(app.reader.value.selectedSessionId)
    }

    private fun tap(tag: String) {
        compose.onNodeWithTag("session_list").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
        idle(300)
    }

    private fun back() {
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        idle(300)
    }

    private fun newTurn(): String {
        var turn: String? = null
        scenario.onActivity { turn = app.newTurn(TurnTrigger.WAKE_PHRASE) }
        return checkNotNull(turn)
    }

    private fun uploadHeader(turn: String): JSONObject {
        scenario.onActivity { app.uploadRecognized(turn, "synthetic request") }
        val path = WatchLinkPaths.turnPath(turn)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!uploads.containsKey(path) && System.nanoTime() < deadline) {
            idle(20)
            Thread.sleep(10)
        }
        return LinkFrame.decode(checkNotNull(uploads[path]) { "no turn frame" }).header
    }

    private fun messages() = synchronized(sent) { sent.toList() }

    private fun liveControls(from: Int) = messages().drop(from).filter { it.first == WatchLinkPaths.LIVE_CONTROL }
        .map { JSONObject(it.second.decodeToString()) }.filter { it.optInt("v") == 1 }

    private fun assertOnlyReaderRequest(kind: FixedReader, from: Int, selectionUpdate: Boolean = false) {
        val outbound = messages().drop(from)
        val paths = if (selectionUpdate) listOf(WatchLinkPaths.LIVE_CONTROL, WatchLinkPaths.READER_REQUEST)
            else listOf(WatchLinkPaths.READER_REQUEST)
        assertEquals(paths.sorted(), outbound.map { it.first }.sorted())
        val bytes = outbound.single { it.first == WatchLinkPaths.READER_REQUEST }.second
        val request = checkNotNull(ReaderRequest.decode(bytes))
        assertEquals(ReaderKind.of(kind), request.kind)
        assertFalse(JSONObject(bytes.decodeToString()).has("session_id"))
        verify(exactly = 0) { channels.openChannel(any(), any()) }
    }

    private fun assertOpenLog(kind: FixedReader, selectionCleared: Boolean) {
        assertTrue(ShadowLog.getLogsForTag("HermesVoiceWatch").any {
            it.type == Log.INFO && it.msg == "fixed reader opened kind=${kind.wire} selection_cleared=$selectionCleared"
        })
    }

    private fun recordText(kind: ReaderKind) = "${kind.wire} record"

    private fun idle(ms: Long) {
        answerReads()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        answerReads()
    }

    private fun answerReads() {
        for ((path, bytes) in messages()) {
            if (path != WatchLinkPaths.READER_REQUEST) continue
            val request = checkNotNull(ReaderRequest.decode(bytes))
            if (!answered.add(request.reqId)) continue
            val response = when (request.kind) {
                ReaderKind.SESSIONS -> ReaderResponse(request.reqId, request.kind, true, sessions = listOf(alpha))
                ReaderKind.HISTORY -> ReaderResponse(request.reqId, request.kind, true, sessionId = request.sessionId,
                    messages = listOf(ReaderMessageRow(1, "assistant", "ordinary history", false)), nextOffset = 1)
                ReaderKind.ROUTING, ReaderKind.LIVE -> ReaderResponse(request.reqId, request.kind, true,
                    messages = listOf(ReaderMessageRow(1, "user", recordText(request.kind), false)), nextOffset = 1)
            }
            app.onReaderResponse(PHONE, response.copy(scope = scope, bodyScope = scope).encode())
        }
    }

    private fun stubWearable() {
        mockkStatic(Wearable::class)
        val node = mockk<Node>()
        every { node.id } returns PHONE
        every { node.isNearby } returns true
        every { node.displayName } returns "phone"
        val info = mockk<CapabilityInfo>()
        every { info.nodes } returns setOf(node)
        every { info.name } returns WatchLinkPaths.CAPABILITY_PHONE
        val capability = mockk<CapabilityClient>()
        every { capability.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            sent += secondArg<String>() to thirdArg<ByteArray>()
            Tasks.forResult(1)
        }
        channels = mockk()
        every { channels.openChannel(any(), any()) } answers {
            val path = secondArg<String>()
            val channel = mockk<ChannelClient.Channel>()
            every { channel.path } returns path
            every { channel.nodeId } returns PHONE
            Tasks.forResult(channel)
        }
        every { channels.getOutputStream(any()) } answers {
            val path = firstArg<ChannelClient.Channel>().path
            Tasks.forResult(object : ByteArrayOutputStream() {
                override fun close() { uploads[path] = toByteArray() }
            })
        }
        val data = mockk<DataClient>()
        every { data.getDataItems(any<Uri>()) } returns Tasks.forException<DataItemBuffer>(IllegalStateException("no data item"))
        every { Wearable.getCapabilityClient(any<Context>()) } returns capability
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        every { Wearable.getChannelClient(any<Context>()) } returns channels
        every { Wearable.getDataClient(any<Context>()) } returns data
        every { Wearable.getDataClient(any<Activity>()) } returns data
    }

    private fun liveCall(): Peer {
        val live = app.live
        val peer = Peer()
        live.now = { 1000L }
        live.admission = { live.admitted(it) }
        live.routeFactory = { object : WatchLiveRoute {
            override fun open() = true
            override fun valid() = true
            override fun close() {}
        } }
        live.mediaFactory = { peer }
        live.toggle()
        idle(100)
        val start = messages().filter { it.first == WatchLinkPaths.LIVE_CONTROL }
            .map { JSONObject(it.second.decodeToString()) }.single { it.optString("op") == "start" }
        val id = start.getString("id")
        live.onStatus(PHONE, WatchLiveWire.packet(id, "media-deselect", "phone-epoch", 1, "open"))
        idle(100)
        live.onStatus(PHONE, WatchLiveWire.packet(id, "media-deselect", "phone-epoch", 2, "answer", "v=0\r\nanswer\r\n"))
        idle(100)
        assertTrue(app.live.state.value.active && app.live.state.value.inputActive)
        return peer
    }

    private class Peer : WatchLiveMedia {
        private var mic: ((Boolean) -> Unit)? = null
        var closed = false
        var silenced = false

        override suspend fun connect(signal: suspend (String) -> String, event: (String) -> Unit) {
            mic?.invoke(true)
            assertEquals("v=0\r\nanswer\r\n", signal("v=0\r\nwatch-offer\r\n"))
            event("""{"type":"session.started","session":{"id":"provider"}}""")
        }

        override fun send(json: String) = true
        override fun observeActivity(listener: (Boolean) -> Unit) {}
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override fun mute(muted: Boolean) { mic?.invoke(!muted) }
        override fun output(enabled: Boolean) {}
        override fun silence() { silenced = true; mic?.invoke(false) }
        override fun close() { closed = true }
    }

    private companion object { const val PHONE = "phone-node" }
}
