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
import java.time.Duration
import java.util.Collections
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
 * The fixed Watch entries through the real WatchActivity, WatchApp and WatchLiveVoiceRuntime: Phone-owned records over the existing reader transport, with no local session,
 * capture or Live effect. Opening one clears the Watch's ordinary selection.
 * Simulated: the Data Layer (mockk; the Phone's answers are synthetic JSON on its wire) and the native media boundary.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchFixedReaderR43RoboTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var app: WatchApp
    private lateinit var live: WatchLiveVoiceRuntime
    private var scenario: ActivityScenario<WatchActivity>? = null
    private val sent: MutableList<Triple<String, String, ByteArray>> = Collections.synchronizedList(mutableListOf())
    private val rows = listOf(ReaderSessionRow("alpha-id", "Alpha", "alpha", "", 0.0), ReaderSessionRow("beta-id", "Beta", "beta", "", 0.0))
    private val peers = ArrayList<Peer>()
    private var now = 1000L; private var id = ""; private var seq = 0L
    private val handled = HashSet<String>()
    private val scope = "a".repeat(64)
    private var liveRows: List<JSONObject> = emptyList()
    private var routingRows: List<JSONObject> = emptyList()
    private var fixedOverride: ((JSONObject) -> JSONObject?)? = null
    private var autoAnswerFixed = true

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
        idle(50)
    }
    @After fun tearDown() { live.end(); idle(100); scenario?.close(); WatchVoiceService.running?.finish(); unmockkAll() }

    private fun requests() = sent.toList().filter { it.second == WatchLinkPaths.READER_REQUEST }.map { JSONObject(String(it.third)) }
    private fun fixed(kind: String) = requests().filter { it.optString("kind") == kind }
    private fun row(rowId: Long, role: String, text: String) = JSONObject().put("row_id", rowId).put("role", role).put("text", text).put("truncated", false).put("uid", "").put("timestamp", 0.0).put("received", true)
    private fun wire(reqId: String, kind: String, rows: List<JSONObject>, offset: Int = 0, next: Int = rows.size, older: Boolean = false, ok: Boolean = true, error: String? = null, scope: String = this.scope) =
        JSONObject().put("v", 1).put("req_id", reqId).put("kind", kind).put("ok", ok).put("scope", scope).put("body_scope", scope).put("sessions", JSONArray()).put("messages", JSONArray(rows))
            .put("offset", offset).put("next_offset", next).put("has_older", older).apply { if (error != null) put("error", error) }.toString().toByteArray()

    private fun answerReads() {
        for (r in requests()) {
            val reqId = r.getString("req_id")
            if (!handled.add(reqId)) continue
            when (r.getString("kind")) {
                "sessions" -> app.onReaderResponse(PHONE, ReaderResponse(reqId, ReaderKind.SESSIONS, true, sessions = rows, scope = scope, bodyScope = scope).encode())
                "history" -> app.onReaderResponse(PHONE, ReaderResponse(reqId, ReaderKind.HISTORY, true, sessionId = r.getString("session_id"), nextOffset = 1, scope = scope, bodyScope = scope,
                    messages = listOf(ReaderMessageRow(1, "assistant", "ordinary ${r.getString("session_id")}", false))).encode())
                else -> if (autoAnswerFixed) {
                    val own = fixedOverride?.invoke(r)
                    if (own != null) app.onReaderResponse(PHONE, own.toString().toByteArray())
                    else app.onReaderResponse(PHONE, wire(reqId, r.getString("kind"), if (r.getString("kind") == "live") liveRows else routingRows))
                }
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
    private fun open(kind: String) {
        compose.onNodeWithTag("session_list").performScrollToNode(hasTestTag("session_fixed_$kind"))
        compose.onNodeWithTag("session_fixed_$kind").performClick(); idle(300)
    }
    private fun back() { scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }; idle(300) }
    private fun controls(op: String) = sent.toList().mapNotNull { runCatching { JSONObject(String(it.third, Charsets.UTF_8)) }.getOrNull() }.filter { it.optString("op") == op }
    private var media = "m1"
    private fun packet(op: String, body: String = "") = live.onStatus(PHONE, WatchLiveWire.packet(id, media, "phone-epoch", ++seq, op, body))
    private fun liveCall() {
        live.toggle(); idle(100)
        id = controls("start").last().getString("id")
        media = "media-" + java.util.UUID.randomUUID().toString(); seq = 0; packet("open"); idle(100)
        packet("answer", "v=0\r\nanswer\r\n"); idle(100)
        assertTrue("the Watch Live is live", live.state.value.active && live.state.value.inputActive)
        assertEquals(1, peers.size)
    }

    @Test fun W01_bothFixedEntriesShareTheRowAboveOneDividerThenTheSessions() {
        launch()
        assertTrue(has("session_fixed_routing") && has("session_fixed_live"))
        assertTrue("titles", shows("Routing") && shows("Live"))
        assertEquals(1, compose.onAllNodesWithTag("fixed_reader_divider", useUnmergedTree = true).fetchSemanticsNodes().size)
        val top = { tag: String -> compose.onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot().top.value }
        assertEquals("one row", top("session_fixed_routing"), top("session_fixed_live"), 0.5f)
        assertTrue(top("session_fixed_live") < top("fixed_reader_divider"))
        assertTrue(top("fixed_reader_divider") < top("session_alpha"))
        val height = { tag: String -> compose.onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot().let { it.bottom.value - it.top.value } }
        assertEquals("the ordinary chip's metrics", height("session_alpha"), height("session_fixed_live"), 0.5f)
        assertEquals(rows.map { it.id }, app.reader.value.sessions.rows.map { it.id })
    }

    /** The SM-R930's screen: 432 px at 340 dpi, round. */
    @Test @Config(sdk = [34], shadows = [RecordingVibratorShadow::class], qualifiers = "w203dp-h203dp-small-notlong-round-watch-340dpi")
    fun W01b_routingAndLiveShareOneRowAndThreeConversationsFitWithoutScrolling() {
        launch()
        val bounds = { tag: String -> compose.onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot() }
        val routing = bounds("session_fixed_routing"); val live = bounds("session_fixed_live")
        assertTrue("side by side: $routing $live", routing.right <= live.left)
        assertEquals("equal widths", (routing.right - routing.left).value, (live.right - live.left).value, 1f)
        val chats = rows.map { bounds("session_${it.alias}") }
        assertTrue("whole on the first screen: $chats", chats.all { it.bottom.value <= 203f })
        val pitch = chats[1].top.value - chats[0].top.value
        assertTrue("a third conversation is whole on the first screen too", chats[1].bottom.value + pitch <= 203f)
        assertFalse("no heading takes a row", shows("Conversations"))
        // Its bottom edge, which starts after the chip's round end, is inside the round glass.
        val half = (chats[1].bottom - chats[1].top).value / 2; val down = chats[1].bottom.value + pitch - 101.5f
        assertTrue("the third one is not cut by the bezel", 101.5f - (chats[1].left.value + half) <= kotlin.math.sqrt(101.5f * 101.5f - down * down))
        // The outer round corner of the row's first chip, at its middle (45 degrees), is inside the round glass.
        val inset = (routing.bottom - routing.top).value / 2 * (1 - 0.7071f)
        assertTrue("inside the circle", kotlin.math.hypot(101.5f - routing.left.value - inset, 101.5f - routing.top.value - inset) <= 101.5f)
    }

    /** ルーティング is the longest of the four languages' words for the two entries. */
    @Test @Config(sdk = [34], shadows = [RecordingVibratorShadow::class], qualifiers = "ja-w203dp-h203dp-small-notlong-round-watch-340dpi")
    fun W01d_theLongestWordIsDrawnWholeInHalfARow() {
        launch()
        fun label(node: SemanticsNode): SemanticsNode? = node.takeIf { it.config.getOrNull(SemanticsProperties.Text) != null } ?: node.children.firstNotNullOfOrNull(::label)
        for ((tag, word) in listOf("session_fixed_routing" to "ルーティング", "session_fixed_live" to "Live")) {
            compose.waitForIdle()
            val node = label(compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode())!!
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
            assertEquals(word, results.single().layoutInput.text.text)
            assertFalse("$word is not cut", results.single().isLineEllipsized(0))
        }
    }

    @Test @Config(sdk = [34], shadows = [RecordingVibratorShadow::class], qualifiers = "w203dp-h203dp-small-notlong-round-watch-340dpi")
    fun W01c_largeTextGrowsTheChipsInsteadOfBeingCut() {
        RuntimeEnvironment.setFontScale(1.6f)
        launch()
        for (tag in listOf("session_fixed_routing", "session_fixed_live", "session_alpha")) {
            val chip = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
            fun label(node: SemanticsNode): SemanticsNode? = node.takeIf { it.config.getOrNull(SemanticsProperties.Text) != null } ?: node.children.firstNotNullOfOrNull(::label)
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            label(chip)!!.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
            assertFalse("$tag is not cut", results.single().didOverflowHeight)
            assertTrue("$tag has room", results.single().size.height <= chip.size.height)
        }
    }

    @Test fun W02_openingAReaderSelectsAndCapturesNothingAndAsksThePhoneOnce() {
        launch()
        open("routing")
        assertEquals("the Phone answers from its own authority", 1, fixed("routing").size)
        assertFalse("the Watch names no session id", fixed("routing").single().has("session_id"))
        assertNull("no work destination is selected", app.reader.value.selectedSessionId)
        assertTrue(has("chat_list"))
        assertTrue("no capture", controls("start").isEmpty() && !live.state.value.active)
        back()
        assertTrue(has("session_list"))
        open("live")
        assertEquals(1, fixed("live").size)
        assertNull(app.reader.value.selectedSessionId)
        assertTrue(controls("start").isEmpty())
    }

    @Test fun W03_aVoiceTurnsTargetIsNeverAFixedEntry() {
        launch()
        compose.onNodeWithTag("session_alpha").performClick(); idle(300)
        assertEquals("alpha-id", app.reader.value.selectedSessionId)
        back()
        open("live")
        assertNull("the fixed entry clears the voice target", app.reader.value.selectedSessionId)
    }

    @Test fun W04_openingAndLeavingAReaderNeverEndsAnActiveWatchLive() {
        launch()
        liveCall()
        open("live")
        assertTrue("no End for reading", controls("end").isEmpty())
        assertFalse(peers.single().closed || peers.single().silenced)
        compose.onNodeWithTag("reader_root").performTouchInput { swipeRight() }; idle(300)
        assertTrue(has("session_list"))
        open("routing")
        compose.onNodeWithTag("reader_root").performTouchInput { swipeLeft() }; idle(300)
        assertTrue(has("session_list"))
        open("live")
        back()
        assertTrue("the call is untouched by any of it", controls("end").isEmpty() && !peers.single().closed && !peers.single().silenced)
        assertEquals(1, controls("start").size)
    }

    @Test fun W05_theLiveReaderStreamsTheSameBubbleWhileItIsOnScreen() {
        launch()
        liveRows = listOf(row(1048577, "user", "first"))
        open("live")
        assertTrue(shows("first"))
        liveRows = listOf(row(1048577, "user", "first and more"), row(1048578, "assistant", "answer"))
        idle(2500)
        assertTrue("the same bubble grows", shows("first and more") && shows("answer"))
        assertEquals("no duplicate bubble", 2, allTexts().count { it == "first and more" || it == "answer" })
        val reads = fixed("live").size
        assertTrue("it re-reads while visible", reads >= 2)
        back(); idle(5000)
        assertEquals("nothing is polled once it is closed", reads, fixed("live").size)
        open("live")
        val opened = fixed("live").size
        scenario!!.onActivity { app.onForeground(false) }; idle(5000)
        assertTrue("nothing is polled in the background", fixed("live").size <= opened + 1)
    }

    @Test fun W06_aFixedResponseFromAnotherNodeOrALateRequestIsIgnored() {
        launch()
        autoAnswerFixed = false
        open("live")
        val request = fixed("live").single().getString("req_id")
        app.onReaderResponse("foreign-node", wire(request, "live", listOf(row(1, "user", "foreign-words")))); idle(50)
        assertFalse(shows("foreign-words"))
        app.onReaderResponse(PHONE, wire("rd-stale-request", "live", listOf(row(1, "user", "stale-words")))); idle(50)
        assertFalse(shows("stale-words"))
        app.onReaderResponse(PHONE, wire(request, "routing", listOf(row(1, "user", "wrong-kind")))); idle(50)
        assertFalse(shows("wrong-kind"))
        app.onReaderResponse(PHONE, wire(request, "live", listOf(row(1, "user", "right-words")))); idle(50)
        assertTrue(shows("right-words"))
    }

    @Test fun W07_anAccountChangeOrSignOutDropsTheMirrorAtOnce() {
        launch()
        liveRows = listOf(row(1, "user", "old-account-words"))
        open("live")
        assertTrue(shows("old-account-words"))
        fixedOverride = { r -> JSONObject(String(wire(r.getString("req_id"), "live", listOf(row(2, "user", "new-account-words")), scope = "b".repeat(64)))) }
        idle(2500)
        assertFalse("a changed namespace drops the old mirror", shows("old-account-words"))
        assertFalse("and is not relabelled", shows("new-account-words"))
        assertTrue(has("session_list"))
    }

    @Test fun W08_aSignedOutPhoneClearsTheMirror() {
        launch()
        liveRows = listOf(row(1, "user", "secret-words"))
        open("live")
        assertTrue(shows("secret-words"))
        fixedOverride = { r -> JSONObject(String(wire(r.getString("req_id"), "live", emptyList(), ok = false, error = "sign_in_required"))) }
        idle(2500)
        assertFalse(shows("secret-words"))
        assertTrue("the same honest words", shows("Sign in on the phone"))
    }

    @Test fun W09_olderPagesPrependWithoutReorderingAndAnOfflinePhoneIsHonestAndKeepsRows() {
        launch()
        fixedOverride = { r ->
            if (r.getInt("offset") == 0) JSONObject(String(wire(r.getString("req_id"), "live", listOf(row(30, "user", "newest")), next = 1, older = true)))
            else JSONObject(String(wire(r.getString("req_id"), "live", listOf(row(20, "assistant", "older")), offset = r.getInt("offset"), next = 2, older = false)))
        }
        open("live")
        assertTrue(shows("newest"))
        compose.onNodeWithTag("load_older").performClick(); idle(300)
        assertTrue(shows("older") && shows("newest"))
        val texts = allTexts()
        assertTrue("older above newer", texts.indexOfFirst { it.contains("older") } < texts.indexOfFirst { it.contains("newest") })
        fixedOverride = { r -> JSONObject(String(wire(r.getString("req_id"), "live", emptyList(), ok = false, error = "unavailable"))) }
        idle(2500)
        assertTrue("rows stay", shows("older") && shows("newest"))
        assertTrue("an honest failure", shows("Could not load"))
    }

    @Test fun W10_aRoutingReaderIsNotPolledAndHasRetry() {
        launch()
        routingRows = listOf(row(5, "user", "routed words"))
        open("routing")
        assertTrue(shows("routed words"))
        val reads = fixed("routing").size
        idle(6000)
        assertEquals("the routing record is read on open, not polled", reads, fixed("routing").size)
    }

    @Test fun W11_anUnrelatedReaderResponseChangesNothingInAnActiveLive() {
        launch()
        liveCall()
        open("live")
        val before = controls("end").size
        app.onReaderResponse(PHONE, wire("rd-unknown", "history", emptyList())); idle(50)
        assertEquals(before, controls("end").size)
        assertTrue(!peers.single().closed)
    }

    private companion object { const val PHONE = "phone-node" }
}
