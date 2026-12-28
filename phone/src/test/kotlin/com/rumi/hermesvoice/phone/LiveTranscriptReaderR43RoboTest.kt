package com.rumi.hermesvoice.phone

import android.Manifest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.ViewModelProvider
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.DestinationAllowlist
import com.rumi.hermesvoice.core.voice.DestinationEntry
import com.rumi.hermesvoice.core.voice.RoutingContract
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTextHistory
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.Collections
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * The two fixed selector entries and the streaming Live transcript through the real MainActivity, PhoneViewModel, PhoneLiveVoiceController and
 * PhoneWatchListenerService. Simulated: the provider peer (synthetic transcript events), the dashboard contract double, the Data Layer and touch input.
 * No device, microphone, provider or paid session.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class LiveTranscriptReaderR43RoboTest : PhoneRoboBase() {
    val rule = createEmptyComposeRule()
    @get:Rule val cleanupThenCompose: org.junit.rules.RuleChain = org.junit.rules.RuleChain.outerRule(ComposeDispatcherCleanup()).around(rule)

    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        var history: JSONArray = JSONArray()
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.history = history; this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider-session-secret\"}}") }
        override fun send(json: String): Boolean { sends += json; return true }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() { closed = true }
        fun transcript(input: Boolean, text: String, start: Long, end: Long, id: String = "transcript-event-${ids++}") = event?.invoke(JSONObject()
            .put("type", if (input) "session.input_transcript.delta" else "session.output_transcript.delta").put("event_id", id).put("delta", text).put("start_ms", start).put("end_ms", end).toString())
    }

    private val media = ArrayList<Media>()
    private val sent: MutableList<Triple<String, String, ByteArray>> = Collections.synchronizedList(mutableListOf())

    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
    }
    @After fun tearDown() { app.live.end(); settle(); baseTearDown() }
    override fun pump() { idle(50); rule.waitForIdle() }

    private fun showing(): PhoneViewModel {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        idle(300); settle()
        return ViewModelProvider(controller!!.get())[PhoneViewModel::class.java]
    }
    private fun tagIs(tag: String) = SemanticsMatcher("tag == $tag") { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
    private fun has(tag: String) = rule.onAllNodes(tagIs(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun textsUnder(node: SemanticsNode, out: MutableList<String> = mutableListOf()): List<String> {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out += it }
        node.children.forEach { textsUnder(it, out) }
        return out
    }
    private fun rowTexts(id: String) = textsUnder(rule.onNodeWithTag("conversation_row_$id", useUnmergedTree = true).fetchSemanticsNode()).distinct()
    private fun allTexts(): List<String> = textsUnder(rule.onRoot(useUnmergedTree = true).fetchSemanticsNode())
    private fun shows(text: String) = allTexts().any { it.contains(text) }
    private fun tap(id: String) { rule.onNodeWithTag("conversation_row_$id").performClick(); settle() }
    private fun ready(origin: VoiceOrigin = VoiceOrigin.PHONE): Media {
        assertTrue(app.live.start(origin, if (origin == VoiceOrigin.WATCH) "watch-node" else null))
        assertTrue(await { app.live.state.value.ready })
        return media.last()
    }
    private fun router(id: String = "router-1"): String {
        fake.addForeignRow(id, AppSources.ROUTER, title = "Hermes Voice router")
        fake.setCreatedSource(id, AppSources.ROUTER)
        app.wiring().core.sessions.registry.put(OwnedSession(id, OwnedRole.ROUTER, "Hermes Voice router", "", "", false, 1L, RoutingContract.VERSION))
        return id
    }
    private fun rpc(method: String) = fake.rpcLog.toList().filter { it.optString("method") == method }
    private fun transcriptFiles(): List<File> = File(app.noBackupFilesDir, "live_transcripts_v1").walkTopDown().filter { it.isFile }.toList()
    private fun savedWithin(needle: String) = await(10_000) { transcriptFiles().any { it.readText().contains(needle) } }

    @Test fun P01_bothFixedEntriesAreTitleOnlyCardsAboveOneDividerThenOrdinarySessions() {
        val alpha = conversation("alpha")
        showing()
        assertTrue(await { has("conversation_row_$alpha") })
        assertEquals("title only", listOf("Routing"), rowTexts("reader_routing"))
        assertEquals("title only", listOf("Live"), rowTexts("reader_live"))
        assertEquals("exactly one divider", 1, rule.onAllNodes(tagIs("fixed_reader_divider"), useUnmergedTree = true).fetchSemanticsNodes().size)
        val top = { tag: String -> rule.onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot().top.value }
        assertTrue("order", top("conversation_row_reader_routing") < top("conversation_row_reader_live"))
        assertTrue("divider below both", top("conversation_row_reader_live") < top("fixed_reader_divider"))
        assertTrue("ordinary sessions below the divider", top("fixed_reader_divider") < top("conversation_row_$alpha"))
        val height = { tag: String -> rule.onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot().let { it.bottom.value - it.top.value } }
        assertEquals("the same card metrics as an ordinary session", height("conversation_row_$alpha"), height("conversation_row_reader_live"), 0.5f)
        assertEquals(height("conversation_row_$alpha"), height("conversation_row_reader_routing"), 0.5f)
    }

    @Test fun P02_fixedEntriesTakeNoOrdinarySlotAndHaveNoArchiveAction() {
        val alpha = conversation("alpha")
        val model = showing()
        assertTrue(await { has("conversation_row_$alpha") })
        assertEquals("the fixed entries are not ordinary destinations", listOf(alpha), model.state.value.conversations.map { it.owned.storedSessionId })
        assertEquals(1, app.wiring().core.sessions.registry.all().size)
        assertEquals(listOf(alpha), app.wiring().core.sessions.allowlist(null).entries.map { it.storedSessionId })
        for (id in listOf("reader_routing", "reader_live")) {
            val actions = rule.onNodeWithTag("conversation_row_$id").fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.CustomActions).orEmpty()
            assertTrue("no archive/rename/delete action", actions.isEmpty())
        }
    }

    @Test fun P03_openingEitherReaderCreatesSelectsSubmitsAndCapturesNothing() {
        val alpha = conversation("alpha")
        val model = showing()
        val createsBefore = rpc("session.create").size
        for (id in listOf("reader_routing", "reader_live")) {
            tap(id)
            assertFalse("read-only: no composer", has("composer_row") || has("composer") || has("send") || has("attach"))
            assertTrue("the one Talk control stays", has("talk"))
            assertNull("no work destination is selected", model.state.value.selected)
            assertNull(app.selectedConversationId)
            assertFalse("no capture or call", app.live.active || model.state.value.recording)
            rule.onNodeWithTag("back_button").performClick(); settle()
            assertTrue("back is the list", has("conversation_row_$alpha"))
        }
        assertEquals("no session is created", createsBefore, rpc("session.create").size)
        assertTrue("nothing is submitted", fake.prompts.isEmpty() && rpc("prompt.submit").isEmpty())
        assertNull("no router is ensured", app.wiring().core.sessions.registry.router())
        assertEquals(0, fake.speakRequests.get())
    }

    @Test fun P04_routingReaderShowsTheRegisteredRouterSessionWithoutPromptScaffolding() {
        val id = router()
        val destinations = DestinationAllowlist.create(listOf(DestinationEntry("alpha", "alpha-id", "description-scaffold")), id)
        fake.injectRow(id, "system", "seed", hiddenKind = true)
        fake.injectRow(id, "user", RoutingContract.buildRoutingPrompt("회의록 요약해 줘", destinations))
        fake.injectRow(id, "assistant", "{\"action\":\"route\",\"destination\":\"alpha\",\"ack\":\"알파로 보낼게요\"}")
        fake.injectRow(id, "user", "\"[Hermes Voice routing request v2]\" 라고 적힌 진짜 인용문")
        showing()
        tap("reader_routing")
        assertTrue("the actual router rows", await { shows("회의록 요약해 줘") && shows("알파로 보낼게요") })
        assertTrue("a genuine quotation stays", shows("라고 적힌 진짜 인용문"))
        assertFalse("no routing scaffolding", shows("Decide where the voice message") || shows("description-scaffold") || shows("Allowed destinations") || shows("TRANSCRIPT") || shows("\"action\""))
        assertFalse("no composer on the router", has("composer"))
        assertTrue("read-only", fake.prompts.isEmpty())
    }

    @Test fun P05_routingReaderWithoutARouterIsTruthfulAndCreatesNone() {
        showing()
        tap("reader_routing")
        assertTrue(await { shows("No routing conversation yet") })
        assertTrue("no ensure/create to open history", rpc("session.create").isEmpty())
        assertNull(app.wiring().core.sessions.registry.router())
    }

    @Test fun P06_aRegisteredIdWithoutTheRouterMarkerIsRefusedAndItsBodyIsNeverRead() {
        val id = router()
        fake.injectRow(id, "user", "foreign-body")
        fake.setCreatedSource(id, "discord")
        showing()
        tap("reader_routing")
        assertTrue("an honest read failure, not an empty history", await { shows("Routing conversation couldn't be read") })
        assertFalse(shows("foreign-body"))
        assertTrue("the marker is checked before any body read", fake.restLog.toList().none { it.contains("/api/sessions/$id/messages") })
    }

    @Test fun P07_liveSpeechStreamsIntoIndependentBubblesWhileTheCallIsActive() {
        showing()
        val m = ready()
        tap("reader_live")
        assertTrue(await { shows("No Live transcript yet") })
        m.transcript(true, "I'd like", 1000, 1200)
        assertTrue("the caller's bubble appears while speaking", await { shows("I'd like") })
        m.transcript(false, "Sure", 1250, 1400)
        m.transcript(true, " to change my booking", 1300, 1800)
        assertTrue("overlapping speech: the caller's bubble keeps growing", await { shows("I'd like to change my booking") })
        assertTrue("the acknowledgement stays separate", allTexts().any { it == "Sure" })
        assertEquals("two speakers, two bubbles", 2, rule.onAllNodes(SemanticsMatcher("message row") { it.config.getOrNull(SemanticsProperties.TestTag)?.matches(Regex("message_\\d+")) == true }).fetchSemanticsNodes().size)
        m.transcript(true, " the the", 1800, 1900)
        m.transcript(true, " the the", 1800, 1900, "another-event")
        assertTrue("genuine repeated words survive", await { shows("my booking the the the the") })
        m.transcript(true, " NOPE", 1900, 2000, "dup")
        m.transcript(true, " NOPE", 1900, 2000, "dup")
        assertTrue(await { shows("the the NOPE") })
        assertFalse("an exact redelivered provider event is shown once", shows("NOPE NOPE"))
        assertTrue("reading changes nothing about the call", app.live.active && !m.closed && media.size == 1)
    }

    @Test fun P08_alateFragmentUpdatesTheEarlierBubbleInTimelineOrder() {
        showing()
        val m = ready()
        tap("reader_live")
        m.transcript(true, "first ", 1000, 1100)
        m.transcript(true, "third", 1300, 1400)
        m.transcript(false, "assistant-answer", 1500, 1700)
        m.transcript(true, "second ", 1150, 1250)
        assertTrue("timeline order, not arrival order", await { shows("first second third") })
        assertFalse(shows("first third"))
    }

    @Test fun P09_aLongPauseBySpeakerStartsANewBubbleWithoutFinalizingAlternatingArrivals() {
        showing()
        val m = ready()
        tap("reader_live")
        m.transcript(true, "one", 1000, 1100)
        m.transcript(false, "a", 1100, 1150)
        m.transcript(true, " two", 1150, 1250)
        m.transcript(false, "b", 1250, 1300)
        assertTrue("alternating arrivals are not finalized turns", await { shows("one two") && allTexts().any { it == "ab" } })
        m.transcript(true, "later turn", 60_000, 60_100)
        assertTrue(await { allTexts().any { it == "later turn" } })
        assertFalse(shows("one two later turn"))
    }

    @Test fun P10_followsOnlyWhenAlreadyAtTheNewestEdge() {
        showing()
        val m = ready()
        tap("reader_live")
        for (i in 0 until 120) m.transcript(i % 2 == 0, "row-$i", i * 10_000L, i * 10_000L + 100)
        assertTrue("pinned at the newest edge", await { allTexts().any { it == "row-119" } })
        repeat(4) { rule.onNodeWithTag("chat_list").performTouchInput { swipeDown() }; settle() }
        assertFalse("older browsing", allTexts().any { it == "row-119" })
        val anchor = { rule.onAllNodesWithText("row-20", useUnmergedTree = true).onFirst().getBoundsInRoot().top.value }
        val browsing = anchor()
        m.transcript(true, "row-120", 2_000_000, 2_000_100)
        settle()
        assertEquals("a new bubble never yanks older browsing", browsing, anchor(), 0.5f)
        assertFalse(allTexts().any { it == "row-120" })
        repeat(12) { rule.onNodeWithTag("chat_list").performTouchInput { swipeUp() }; settle() }
        assertTrue("the user returned to the edge", allTexts().any { it == "row-120" })
        m.transcript(true, " grows", 2_000_100, 2_000_200)
        assertTrue("back at the edge it follows the growing bubble again", await { allTexts().any { it == "row-120 grows" } })
    }

    @Test fun P11_onlyRealTranscriptIsShownNeverContextReplayOrBackendText() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("backend-final-words")) }
        showing()
        val m = ready()
        assertTrue("startup input exists but is not a transcript", m.history.length() >= 1)
        tap("reader_live")
        m.transcript(true, "alpha 대화에 요약 부탁해", 1000, 1200)
        m.event?.invoke(JSONObject().put("type", "session.delegation.created").put("offset_ms", 1300).put("delegation", JSONObject().put("id", "delegation-secret").put("type", "delegation").put("target", "client")).toString())
        assertTrue("the routed reply reached the same Live", await { m.sends.any { it.contains("backend-final-words") } })
        settle()
        assertTrue(shows("alpha 대화에 요약 부탁해"))
        assertFalse("raw backend text is not presented as spoken", shows("backend-final-words"))
        assertFalse("no front desk, catalog or instruction text", shows("front desk") || shows("Available conversation") || shows("Session user") || shows("준비됐습니다"))
        m.transcript(false, "요약이 끝났어요", 2000, 2300)
        assertTrue("only a real output delta is shown", await { shows("요약이 끝났어요") })
    }

    @Test fun P12_savedTranscriptReloadsAfterRecreationWithoutAnyRemoteReadAndHoldsNoIdentifiers() {
        showing()
        val m = ready()
        m.transcript(true, "saved-words", 1000, 1200)
        m.transcript(false, " answer-words", 1200, 1400)
        app.live.end(); settle()
        assertTrue("durable private no-backup record", savedWithin("saved-words"))
        val saved = transcriptFiles().joinToString("\n") { it.readText() }
        assertFalse("no provider, event or delegation identifiers", saved.contains("provider-session-secret") || saved.contains("transcript-event") || saved.contains("delegation"))
        assertTrue(saved.contains("answer-words"))
        assertTrue("under no-backup files", transcriptFiles().all { it.canonicalPath.startsWith(app.noBackupFilesDir.canonicalPath) })
        controller!!.pause().stop().destroy(); controller = null
        idle(100)
        showing()
        readsSettled()
        val reads = fake.restLog.size
        tap("reader_live")
        assertTrue("reloaded", await { shows("saved-words") && shows("answer-words") })
        assertEquals("a saved transcript needs no dashboard read", reads, fake.restLog.size)
    }

    @Test fun P13_theReplayCacheBudgetIsUnchangedAndNeverFeedsTheViewer() {
        val alpha = conversation("alpha")
        val model = showing()
        val owned = app.wiring().core.sessions.activeConversation(alpha)!!
        model.open(owned); assertTrue(await { app.selectedConversationId == alpha })
        val m = ready()
        val long = "가나다라마바사아자차".repeat(40)
        for (i in 0 until 40) m.transcript(true, "$i:$long ", i * 100L, i * 100L + 100)
        settle()
        app.live.end(); settle()
        val replay = File(app.noBackupFilesDir, LiveTextHistory.NAME)
        assertTrue(replay.exists())
        val json = JSONObject(replay.readText())
        val bytes = (0 until json.getJSONArray("messages").length()).sumOf { json.getJSONArray("messages").getJSONObject(it).getString("text").toByteArray().size }
        assertTrue("the 8192-byte replay budget is unchanged", bytes <= LiveTextHistory.MAX_TEXT_BYTES)
        assertTrue("the full transcript is stored apart from it", savedWithin("39:"))
        assertTrue(transcriptFiles().sumOf { it.length() } > LiveTextHistory.MAX_TEXT_BYTES)
        val next = ready()
        val startup = (0 until next.history.length()).joinToString("\n") { next.history.getJSONObject(it).toString() }
        assertFalse("no replay of the archive into the next call", startup.contains("0:가나다"))
    }

    @Test fun P14_signOutClearsTheRecordAndALateCallbackIsNeverRevived() {
        val model = showing()
        val m = ready()
        tap("reader_live")
        m.transcript(true, "before-logout", 1000, 1200)
        assertTrue(savedWithin("before-logout"))
        model.signOut(); settle()
        m.transcript(true, "late-after-logout", 1200, 1400)
        settle()
        // R124 (R121 F08, Owner94/95) contract migration: a sign-out ends access to the record at once, it is not its deletion. The earlier
        // assertion here was "the durable record is cleared" (transcriptFiles().isEmpty()) and, after the same account signed in again,
        // "No Live transcript yet". The record now stays for its own account and comes back to it; a late callback is still never revived.
        assertFalse("signed out, nothing of the record is shown", shows("before-logout"))
        assertTrue("the durable record stays for its own account", await(10_000) { transcriptFiles().any { it.readText().contains("before-logout") } })
        assertFalse(app.live.active)
        app.tokens.save(com.rumi.hermesvoice.core.auth.HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun"))
        controller!!.pause().stop().destroy(); controller = null
        showing()
        tap("reader_live")
        assertTrue("the same account signed in again finds its record", await { shows("before-logout") })
        assertFalse("a late callback of the ended sign-in was never revived", shows("late-after-logout"))
        assertTrue(transcriptFiles().none { it.readText().contains("late-after-logout") })
    }

    @Test fun P15_aStorageFailureIsHonestAndNeverTouchesTheCall() {
        showing()
        File(app.noBackupFilesDir, "live_transcripts_v1").deleteRecursively()
        assertTrue("a private path that cannot hold the record", File(app.noBackupFilesDir, "live_transcripts_v1").createNewFile())
        val m = ready()
        tap("reader_live")
        m.transcript(true, "unsaved-words", 1000, 1200)
        assertTrue("still shown while speaking", await { shows("unsaved-words") })
        assertTrue("the save failure is said", await(10_000) { shows("could not be saved") })
        assertTrue("the call goes on", app.live.active && !m.closed && media.size == 1)
        m.transcript(false, "more", 1200, 1300)
        assertTrue(await { shows("more") })
        assertTrue(app.live.active)
    }

    private fun answer(request: JSONObject): JSONObject {
        every { Wearable.getMessageClient(app).sendMessage(any(), any(), any()) } answers {
            sent += Triple(firstArg<String>(), secondArg<String>(), thirdArg<ByteArray>()); Tasks.forResult(1)
        }
        val service = Robolectric.buildService(PhoneWatchListenerService::class.java).create()
        val event = mockk<MessageEvent>()
        every { event.path } returns WatchLinkPaths.READER_REQUEST
        every { event.sourceNodeId } returns "watch-node"
        every { event.data } returns request.toString().toByteArray()
        service.get().onMessageReceived(event)
        var found: JSONObject? = null
        assertTrue("the Phone answers the Watch's fixed read", await {
            found = sent.toList().filter { it.second == WatchLinkPaths.READER_RESPONSE && it.first == "watch-node" }.map { JSONObject(String(it.third)) }.lastOrNull { it.getString("req_id") == request.getString("req_id") }
            found != null
        })
        return found!!
    }
    private fun read(kind: String, reqId: String, offset: Int = 0) = answer(JSONObject().put("v", 1).put("req_id", reqId).put("kind", kind).put("offset", offset).put("limit", 20))
    private fun texts(response: JSONObject): List<String> = response.getJSONArray("messages").let { rows -> (0 until rows.length()).map { rows.getJSONObject(it).getString("text") } }

    @Test fun P16_theWatchReceivesTheSamePhoneOwnedTranscriptForAWatchCall() {
        showing()
        val m = ready(VoiceOrigin.WATCH)
        m.transcript(true, "watch-origin words", 1000, 1200)
        m.transcript(false, "reply", 1200, 1400)
        settle()
        val first = read("live", "rd-live-1")
        assertTrue(first.getBoolean("ok"))
        assertEquals(listOf("watch-origin words", "reply"), texts(first))
        assertEquals("account/login namespace travels with it", app.sessionListScope(), first.getString("scope"))
        tap("reader_live")
        assertTrue("one shared record: the Phone shows the same rows", await { shows("watch-origin words") })
        m.transcript(true, " continue", 1400, 1500)
        val second = read("live", "rd-live-2")
        assertEquals("the same bubble grows on both, not a fork", listOf("watch-origin words continue", "reply"), texts(second))
        assertEquals("a stable bubble identity", first.getJSONArray("messages").getJSONObject(0).getLong("row_id"), second.getJSONArray("messages").getJSONObject(0).getLong("row_id"))
        assertFalse("no private identifiers", second.toString().contains("transcript-event") || second.toString().contains("provider-session-secret"))
        assertTrue(app.live.active && !m.closed)
    }

    @Test fun P17_theWatchReadsTheRouterThroughTheSameAuthorityAndAnAbsentRouterIsNotCreated() {
        val empty = read("routing", "rd-routing-0")
        assertTrue(empty.getBoolean("ok")); assertEquals(0, empty.getJSONArray("messages").length())
        assertTrue(rpc("session.create").isEmpty()); assertNull(app.wiring().core.sessions.registry.router())
        val id = router()
        fake.injectRow(id, "user", RoutingContract.buildRoutingPrompt("워치에서 보낸 말", DestinationAllowlist.create(emptyList(), id)))
        val answered = read("routing", "rd-routing-1")
        assertEquals(listOf("워치에서 보낸 말"), texts(answered))
        assertFalse("the router's id is not a Watch destination", answered.toString().contains(id))
        fake.setCreatedSource(id, "discord")
        val refused = read("routing", "rd-routing-2")
        assertFalse(refused.getBoolean("ok")); assertEquals("not_owned", refused.getString("error"))
    }

    @Test fun P18_aWatchLiveReadTouchesNoDashboardAndNoLifetime() {
        showing()
        val m = ready()
        m.transcript(true, "words", 1000, 1200)
        settle()
        val reads = fake.restLog.size
        read("live", "rd-live-idle")
        settle()
        assertEquals("a reader poll is not a reconciliation or dashboard read", reads, fake.restLog.size)
        assertTrue(app.live.active)
    }
}
