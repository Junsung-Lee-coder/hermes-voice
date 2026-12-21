package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onRoot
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
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.live.LiveTranscriptArchive
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.sessions.AppSessionRepository
import com.rumi.hermesvoice.core.watchlink.PhoneReaderService
import com.rumi.hermesvoice.core.watchlink.ReaderError
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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

/**
 * Independent-review F3 and F4 from the Phone's real reader service, across its wire, to the real WatchApp, WatchActivity and their reducer. The record is real files; simulated: the Data Layer
 * (mockk) and the repository beneath the service, which a Live read does not use.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchRecordRepairR44RoboTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var app: WatchApp
    private lateinit var live: WatchLiveVoiceRuntime
    private var scenario: ActivityScenario<WatchActivity>? = null
    private val sent: MutableList<Triple<String, String, ByteArray>> = Collections.synchronizedList(mutableListOf())
    private val rows = listOf(ReaderSessionRow("alpha-id", "Alpha", "alpha", "", 0.0), ReaderSessionRow("beta-id", "Beta", "beta", "", 0.0))
    private val peers = ArrayList<Peer>()
    private var now = 1000L
    private val handled = HashSet<String>()
    private val scope = "a".repeat(64)
    private lateinit var root: File
    private var clock = 1_000_000L
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var refuseHistory = false

    private class Peer : WatchLiveMedia {
        var mic: ((Boolean) -> Unit)? = null; var event: ((String) -> Unit)? = null
        var closed = false; var silenced = false
        override suspend fun connect(signal: suspend (String) -> String, event: (String) -> Unit) {
            this.event = event; mic?.invoke(true)
            assertEquals("v=0\r\nanswer\r\n", signal("v=0\r\nwatch-offer\r\n"))
            event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}")
        }
        override fun send(json: String): Boolean = true
        override fun observeActivity(listener: (Boolean) -> Unit) {}
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override fun mute(muted: Boolean) { mic?.invoke(!muted) }
        override fun output(enabled: Boolean) {}
        override fun silence() { silenced = true; mic?.invoke(false) }
        override fun close() { closed = true }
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
            sent += Triple(firstArg<String>(), secondArg<String>(), thirdArg<ByteArray>())
            Tasks.forResult(1)
        }
        val channels = mockk<ChannelClient>()
        every { channels.openChannel(any(), any()) } answers {
            val c = mockk<ChannelClient.Channel>()
            every { c.path } returns secondArg()
            every { c.nodeId } returns PHONE
            Tasks.forResult(c)
        }
        every { channels.getOutputStream(any()) } answers { Tasks.forResult(ByteArrayOutputStream()) }
        val data = mockk<DataClient>()
        every { data.getDataItems(any<Uri>()) } returns Tasks.forException<DataItemBuffer>(IllegalStateException("harness: no data item"))
        every { Wearable.getCapabilityClient(any<Context>()) } returns capability
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        every { Wearable.getChannelClient(any<Context>()) } returns channels
        every { Wearable.getDataClient(any<Context>()) } returns data
        every { Wearable.getDataClient(any<Activity>()) } returns data
    }

    @Before fun setUp() {
        WatchVoiceService.running?.finish()
        ShadowLog.stream = System.out
        app = RuntimeEnvironment.getApplication() as WatchApp
        app.localStore.putString("live_control_id", ""); app.localStore.putString("live_control_node", "")
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        stubWearable()
        app.applySettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true, revision = 100).toJson())
        live = app.live; live.now = { now }; live.admission = { live.admitted(it) }
        live.routeFactory = { _ -> object : WatchLiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        live.mediaFactory = { Peer().also { peers += it } }
        root = File(app.cacheDir, "r44-record-" + System.nanoTime())
        idle(50)
    }
    @After fun tearDown() { live.end(); idle(100); scenario?.close(); WatchVoiceService.running?.finish(); root.deleteRecursively(); unmockkAll() }

    private fun requests() = sent.toList().filter { it.second == WatchLinkPaths.READER_REQUEST }.map { JSONObject(String(it.third)) }
    private fun fixed(kind: String) = requests().filter { it.optString("kind") == kind }
    private fun archive() = LiveTranscriptArchive(root, background, Dispatchers.IO, { clock++ }, flushDelayMs = 0L)
    /** The Phone's real answer: its service over its record, labelled with the account as its bridge labels it. */
    private fun phoneAnswer(request: JSONObject): ByteArray {
        val store = archive()
        val service = PhoneReaderService(mockk<AppSessionRepository>(relaxed = true), liveTranscript = { offset, limit -> store.page(scope, offset, limit) })
        val bytes = runBlocking { service.handle(request.toString().toByteArray()) }!!
        return ReaderResponse.decode(bytes)!!.copy(scope = scope, bodyScope = scope).encode()
    }
    private fun answerReads() {
        for (r in requests()) {
            val reqId = r.getString("req_id")
            if (!handled.add(reqId)) continue
            when (r.getString("kind")) {
                "sessions" -> app.onReaderResponse(PHONE, ReaderResponse(reqId, ReaderKind.SESSIONS, true, sessions = rows, scope = scope, bodyScope = scope).encode())
                "history" -> app.onReaderResponse(PHONE, (if (refuseHistory) ReaderResponse(reqId, ReaderKind.HISTORY, false, error = ReaderError.NOT_OWNED, sessionId = r.getString("session_id"))
                    else ReaderResponse(reqId, ReaderKind.HISTORY, true, sessionId = r.getString("session_id"), nextOffset = 1, scope = scope, bodyScope = scope,
                        messages = listOf(ReaderMessageRow(1, "assistant", "ordinary ${r.getString("session_id")}", false)))).encode())
                "live" -> app.onReaderResponse(PHONE, phoneAnswer(r))
            }
        }
    }
    private fun idle(ms: Long) { answerReads(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); answerReads() }
    private fun launch() { scenario = ActivityScenario.launch(WatchActivity::class.java); idle(500) }
    private fun has(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun textsUnder(node: SemanticsNode, out: MutableList<String> = mutableListOf()): List<String> {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.children.forEach { textsUnder(it, out) }
        return out
    }
    private fun allTexts() = textsUnder(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode())
    private fun shows(text: String) = allTexts().any { it.contains(text) }
    private fun openLive() {
        compose.onNodeWithTag("session_list").performScrollToNode(hasTestTag("session_fixed_live"))
        compose.onNodeWithTag("session_fixed_live").performClick(); idle(300)
    }
    private fun back() { scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }; idle(300) }
    private fun saved(text: String) {
        val store = archive(); val call = store.begin(scope)
        call.record(LiveTranscriptFragment(true, text, 1000, 1200)); call.finish()
        runBlocking { store.flush() }
    }

    @Test fun F3_01_aTotalRecordReadFailureShowsTheErrorNotAnEmptyHistory() {
        root.writeText("a file where the record's directory belongs")
        launch()
        openLive()
        assertFalse("not an empty success", shows("No messages yet"))
        assertTrue("the same honest words as any failed read", shows("Could not load"))
    }

    @Test fun F3_02_aPartialRecordShowsItsRowsAndANotice() {
        saved("saved-words")
        File(File(root, scope), "call-0000000000000001.jsonl").writeText("not a call record\n")
        launch()
        openLive()
        assertTrue(shows("saved-words"))
        assertTrue("the Watch does not imply a whole record", shows("could not be read"))
    }

    @Test fun F3_03_aWholeRecordShowsNoNotice() {
        saved("saved-words")
        launch()
        openLive()
        assertTrue(shows("saved-words"))
        assertFalse(shows("could not be read"))
    }

    @Test fun F4_01_refreshSelectedWithNoSelectionKeepsTheReaderAndAClosedReaderStopsPolling() {
        saved("record-words")
        launch()
        compose.onNodeWithTag("session_alpha").performClick(); idle(300)
        assertEquals("alpha-id", app.reader.value.selectedSessionId)
        back()
        openLive()
        assertNull(app.reader.value.selectedSessionId)
        assertTrue(shows("record-words"))
        refuseHistory = true
        app.refreshSelected(); idle(300)
        assertNull("the conversation is gone", app.reader.value.selectedSessionId)
        assertEquals("the user did not leave the reader", ReaderSurface.FIXED, app.reader.value.surface)
        assertEquals(FixedReader.LIVE, app.reader.value.fixed?.kind)
        assertTrue(has("chat_list") && shows("record-words"))
        back()
        assertTrue(has("session_list")); assertNull(app.reader.value.fixed)
        val reads = fixed("live").size
        idle(6000)
        assertEquals("no hidden poll behind the list", reads, fixed("live").size)
    }

    private companion object { const val PHONE = "phone-node" }
}
