package com.rumi.hermesvoice.phone

import android.Manifest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.LocalStoreException
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.coEvery
import io.mockk.mockkObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * SCRATCH HARNESS (never packaged). Source85: what becomes of a New chat request whose outcome arrives after the user left that New chat
 * (R83-M01), and the New chat test gaps R83 named, through the real MainActivity, PhoneViewModel, NewChatSends, PhoneApp wiring and
 * repository against the Hermes dashboard contract double. The routing agent is a synthetic stand-in answering the decision a test scripts;
 * a held routing turn, a held routing-session create or a scripted gateway refusal fixes WHEN the outcome arrives. The Live media and route of
 * G08 are synthetic adapters. No device, provider or real network.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneNewChatCustodyR85RoboTest : PhoneNavRoboBase() {

    /** The routing stand-in's next decision, given the reference the routing prompt asked it to carry. */
    @Volatile private var decide: (String) -> String = { ref -> noWork(ref) }
    /** When set, the routing turn's events instead of one decision (e.g. a turn that fails before any decision). */
    @Volatile private var routerEvents: ((String) -> List<Pair<String, JSONObject?>>)? = null
    private val latches = CopyOnWriteArrayList<CountDownLatch>()

    private fun refOf(prompt: String) = Regex("\"ref\":\"([^\"]+)\"").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun isRouter(stored: String) = fake.rows[stored]?.source == AppSources.ROUTER
    private fun routerId() = fake.rows.values.first { it.source == AppSources.ROUTER }.id
    private fun routerPrompts() = fake.rawPrompts.toList().filter { isRouter(it.first) }.map { it.second }
    private fun promptsTo(stored: String) = fake.rawPrompts.toList().filter { it.first == stored }.map { it.second }
    private fun conversationCreates() = fake.rpcLog.toList().count {
        it.optString("method") == "session.create" && !it.getJSONObject("params").getBoolean("hidden")
    }
    private fun create(title: String, alias: String, request: String): (String) -> String = { ref ->
        JSONObject().put("ref", ref).put("action", "create").put("title", title).put("alias", alias).put("description", "$alias things")
            .put("request", request).toString()
    }
    private fun route(alias: String, request: String): (String) -> String = { ref ->
        JSONObject().put("ref", ref).put("action", "route").put("destination", alias).put("request", request).toString()
    }
    private fun clarify(question: String): (String) -> String = { ref -> JSONObject().put("ref", ref).put("action", "clarify").put("question", question).toString() }
    private fun noWork(ref: String) = JSONObject().put("ref", ref).put("action", "no_work").toString()

    @Before fun routerStandIn() {
        // The first text send would otherwise ask for the notification permission before sending.
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        fake.sourceScripts[AppSources.ROUTER] = { _ ->
            val ref = refOf(routerPrompts().last())
            routerEvents?.invoke(ref) ?: listOf(FakeHermesDashboard.complete(decide(ref)))
        }
    }

    @After fun releaseHeld() { latches.forEach { it.countDown() } }

    private fun tagged(prefix: String) = rule.onAllNodes(SemanticsMatcher("tag starts with $prefix") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }).fetchSemanticsNodes().size

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun fieldText(tag: String) =
        rule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun openNew(model: PhoneViewModel) {
        rule.onNodeWithTag("new_conversation_button").performClick()
        settle()
        waitFor("New shows the existing chat surface with its composer") { exists("chat_list") && exists("composer") && exists("send") }
        assertNull("a New chat is bound to no conversation", model.state.value.selected)
    }

    private fun sendTyped(text: String) {
        rule.onNodeWithTag("composer").performTextInput(text)
        rule.onNodeWithTag("send").performClick()
    }

    private fun leave() {
        rule.onNodeWithTag("back_button").performClick()
        waitFor("the list is shown") { exists("new_conversation_button") && !exists("chat_list") }
    }

    /** The existing line beside Talk ([ActionFailure]) says [part] now. */
    private fun saidBesideTalk(model: PhoneViewModel, part: String) = model.state.value.failure.orEmpty().contains(part) && exists("action_failure")

    private fun holdRouter() { fake.turnBehavior = { stored -> if (isRouter(stored)) "hold" else "start_first" } }

    /** The routing session's own create waits (before any routing prompt): the request is still before its acceptance boundary. */
    private fun holdRouterCreation(): Pair<CountDownLatch, CountDownLatch> {
        val arrived = CountDownLatch(1); val release = CountDownLatch(1); latches += release
        fake.createBehavior = { params ->
            if (params.getBoolean("hidden")) { arrived.countDown(); release.await(30, TimeUnit.SECONDS) }
            "ok"
        }
        return arrived to release
    }

    private fun tapRetry() = rule.onAllNodes(SemanticsMatcher("retry") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("retry_") == true
    })[0].performClick()

    // ---- R83-M01: an outcome arriving after the user left the New chat ----

    @Test fun C01_aDefinitivelyUnsentRequestEndingAfterTheUserLeftIsSaidBesideTalkAndKeptWithItsBodyAndRetryForTheNextNewChat() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("plan the tomato beds")
        waitFor("the routing session is still being prepared") { arrived.count == 0L }
        rule.onNodeWithTag("composer").performTextInput("a newer draft")
        leave()
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        release.countDown()
        waitFor("the unsent outcome is said beside Talk after the New chat ended") { saidBesideTalk(model, "wasn't sent") }
        assertEquals("nothing reached the router", 0, routerPrompts().size)
        assertFalse("a definitively unsent submit holds no automatic audio", app.replyInput.state().pending)
        fake.turnBehavior = { "start_first" }
        decide = create("Garden plans", "garden", "Plan the tomato beds for spring")
        openNew(model)
        assertEquals("the newer draft is back in the composer, not overwritten", "a newer draft", fieldText("composer"))
        waitFor("the unsent request is offered with its body and an explicit Retry") {
            tagged("failed_send_") == 1 && tagged("retry_") == 1 && textShown("plan the tomato beds")
        }
        settle()
        assertEquals("never sent again on its own", 0, routerPrompts().size)
        assertEquals(creates, conversationCreates())
        tapRetry()
        waitFor("the user's Retry is routed and creates the conversation once") { model.state.value.selected?.alias == "garden" }
        assertEquals(1, routerPrompts().size)
        assertTrue(routerPrompts().single().contains("plan the tomato beds"))
        assertEquals(creates + 1, conversationCreates())
    }

    @Test fun C02_aRequestThatMayHaveBeenReceivedAfterTheUserLeftIsSaidButNeverOfferedOrSentAgain() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("plan the tomato beds")
        waitFor("the routing session is still being prepared") { arrived.count == 0L }
        leave()
        fake.turnBehavior = { stored -> if (isRouter(stored)) "session_limit" else "start_first" }
        release.countDown()
        waitFor("the possibly-received outcome is said beside Talk") { saidBesideTalk(model, "may have received") }
        idle(1_500); settle()
        assertEquals("sent once, never again", 1, routerPrompts().size)
        assertTrue("an unresolved typed submit still holds automatic audio", app.replyInput.state().pending)
        openNew(model)
        settle()
        assertEquals("no Retry for a request that may have been received", 0, tagged("retry_"))
        assertEquals(creates, conversationCreates())
    }

    @Test fun C03_aClarificationArrivingAfterTheUserLeftIsSaidBesideTalkAndCreatesNothing() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = clarify("Which garden do you mean?")
        holdRouter()
        openNew(model)
        sendTyped("my garden")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        leave()
        fake.finishHeldTurn(routerId())
        waitFor("the router's question is said beside Talk") { saidBesideTalk(model, "Which garden do you mean?") }
        settle()
        assertEquals("nothing was created", creates, conversationCreates())
        assertTrue("nothing went to a conversation", promptsTo(alpha).isEmpty())
        assertNull("the screen did not move", model.state.value.selected)
        assertFalse(exists("chat_list"))
        assertTrue("the router accepted the typed input: typed is the last input", app.replyInput.state().text)
    }

    @Test fun C04_noWorkArrivingAfterTheUserLeftIsSaidBesideTalk() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = { ref -> noWork(ref) }
        holdRouter()
        openNew(model)
        sendTyped("thanks, that is all")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        leave()
        fake.finishHeldTurn(routerId())
        waitFor("the router's no-work answer is said beside Talk") { saidBesideTalk(model, "found nothing") }
        settle()
        assertEquals(creates, conversationCreates())
        assertNull(model.state.value.selected)
    }

    @Test fun C05_anUnusableDecisionArrivingAfterTheUserLeftIsSaidAndNothingIsCreatedOrSent() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = route("nowhere", "do the thing")
        holdRouter()
        openNew(model)
        sendTyped("do the thing")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        leave()
        fake.finishHeldTurn(routerId())
        waitFor("the unusable decision is said beside Talk") { saidBesideTalk(model, "couldn't choose") }
        settle()
        assertEquals(creates, conversationCreates())
        assertTrue(promptsTo(alpha).isEmpty())
        assertEquals("never asked again", 1, routerPrompts().size)
    }

    @Test fun C06_aDecisionThatNeverArrivesAfterTheUserLeftIsSaidAndTheRouterIsNotAskedAgain() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        routerEvents = { _ -> listOf("error" to JSONObject().put("message", "synthetic routing turn failure")) }
        holdRouter()
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        leave()
        fake.finishHeldTurn(routerId())
        waitFor("the missing decision is said beside Talk") { saidBesideTalk(model, "didn't arrive") }
        idle(1_500); settle()
        assertEquals("never asked again", 1, routerPrompts().size)
        assertEquals(creates, conversationCreates())
        openNew(model)
        settle()
        assertEquals("no Retry for a request the router accepted", 0, tagged("retry_"))
    }

    @Test fun C07_aConversationCreatedForARequestThatCouldNotBeSentAfterTheUserLeftIsSaidAndNeverCreatedOrSentAgain() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        holdRouter()
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        leave()
        val sessions = app.wiring().core.sessions
        mockkObject(sessions)
        coEvery { sessions.markTurnSubmitted(any()) } throws LocalStoreException("store_write_failed", "synthetic store refusal")
        fake.finishHeldTurn(routerId())
        waitFor("the created-but-not-sent outcome is said beside Talk") { saidBesideTalk(model, "was created") }
        idle(1_500); settle()
        assertEquals("created once", creates + 1, conversationCreates())
        val garden = sessions.allowlist(null).entries.first { it.alias == "garden" }.storedSessionId
        assertTrue("nothing was sent to it", promptsTo(garden).isEmpty())
        assertNull("the screen did not move", model.state.value.selected)
        openNew(model)
        settle()
        assertEquals("a request after a server create is never offered for Retry", 0, tagged("retry_"))
        assertEquals(creates + 1, conversationCreates())
    }

    @Test fun C08_aCreateThatMayHaveHappenedAfterTheUserLeftIsSaidAndNeverRetried() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        holdRouter()
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        leave()
        fake.createBehavior = { params -> if (!params.getBoolean("hidden")) "drop_after_create" else "ok" }
        fake.finishHeldTurn(routerId())
        waitFor("the possibly-created outcome is said beside Talk") { saidBesideTalk(model, "may have been created") }
        idle(1_500); settle()
        assertEquals("one create request in all", creates + 1, conversationCreates())
        openNew(model)
        settle()
        assertEquals("never offered for Retry", 0, tagged("retry_"))
        assertEquals(creates + 1, conversationCreates())
    }

    @Test fun C09_leavingANewChatThatShowsANotSentRowKeepsItsBodyAndRetryForTheNextNewChat() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        openNew(model)
        sendTyped("summarise the notes")
        waitFor("the not-sent row with Retry is shown") { tagged("failed_send_") == 1 && tagged("retry_") == 1 }
        leave()
        fake.turnBehavior = { "start_first" }
        decide = create("Notes", "notes", "Summarise the notes")
        openNew(model)
        waitFor("the unsent request is still offered with its body and Retry") {
            tagged("failed_send_") == 1 && tagged("retry_") == 1 && textShown("summarise the notes")
        }
        assertEquals("not sent again on its own", 0, routerPrompts().size)
        tapRetry()
        waitFor("the user's Retry creates the conversation once") { model.state.value.selected?.alias == "notes" }
        assertEquals(1, routerPrompts().size)
        assertEquals(creates + 1, conversationCreates())
    }

    @Test fun C10_anOutcomeOfAnEarlierNewChatNeverChangesTheNewChatOnScreenAndWaitsForTheNextOne() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val (arrived, release) = holdRouterCreation()
        openNew(model)
        sendTyped("first message")
        waitFor("the routing session is still being prepared") { arrived.count == 0L }
        leave()
        openNew(model)
        rule.onNodeWithTag("composer").performTextInput("second chat draft")
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        release.countDown()
        waitFor("the earlier chat's unsent outcome is said beside Talk") { saidBesideTalk(model, "wasn't sent") }
        settle()
        assertEquals("the New chat on screen keeps its own draft", "second chat draft", fieldText("composer"))
        assertEquals("and gains no row of the earlier chat", 0, tagged("failed_send_"))
        assertNull(model.state.value.selected)
        leave()
        openNew(model)
        waitFor("the next New chat offers the earlier unsent request with its body and Retry") {
            tagged("failed_send_") == 1 && tagged("retry_") == 1 && textShown("first message")
        }
        assertEquals("the left chat's draft came back too", "second chat draft", fieldText("composer"))
    }

    @Test fun C11_anOutcomeArrivingAfterSignOutIsNotSaid() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        decide = clarify("Which garden do you mean?")
        holdRouter()
        openNew(model)
        sendTyped("my garden")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        val router = routerId()
        leave()
        model.signOut()
        waitFor("signed out") { !model.state.value.signedIn }
        fake.finishHeldTurn(router)
        idle(1_500); settle()
        assertFalse("nothing of the earlier sign-in is said", model.state.value.failure.orEmpty().contains("Which garden"))
    }

    // ---- R83 test gaps ----

    @Test fun G01_aRefusedCreateIsShownInTheNewChatWithNothingCreatedAndNoRetry() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val rows = fake.rows.size
        decide = create("Garden plans", "garden", "Plan the beds")
        fake.createBehavior = { params -> if (!params.getBoolean("hidden")) "rpc_error" else "ok" }
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the refused create is shown") { tagged("refused_send_") == 1 && textShown("couldn't be created") }
        settle()
        assertEquals("no Retry", 0, tagged("retry_"))
        assertEquals("nothing was created", rows + 1, fake.rows.size)  // the routing session only
        assertNull(model.state.value.selected)
        assertTrue(app.wiring().core.sessions.allowlist(null).entries.none { it.alias == "garden" })
    }

    @Test fun G02_aFullListRefusesTheRoutersCreateInTheNewChatBeforeAnyCreateRequest() {
        for (i in 1..100) marked("cap-%03d".format(i))
        val model = showing()
        waitFor("all one hundred are listed", 60_000) { shown(model).size == 100 }
        val creates = conversationCreates()
        decide = create("One too many", "extra", "Plan the beds")
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the refusal is shown") { tagged("refused_send_") == 1 && textShown("couldn't be created") }
        settle()
        assertEquals("no create request", creates, conversationCreates())
        assertEquals("no Retry", 0, tagged("retry_"))
        assertEquals(100, app.wiring().core.sessions.allowlist(null).entries.size)
    }

    @Test fun G03_aCreateWhoseAnswerIsLostIsShownAsPossiblyCreatedAndNeverCreatedAgain() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        fake.createBehavior = { params -> if (!params.getBoolean("hidden")) "drop_after_create" else "ok" }
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the possibly-created outcome is shown") { tagged("unresolved_send_") == 1 && textShown("may have been created") }
        idle(1_500); settle()
        assertEquals("no Retry", 0, tagged("retry_"))
        assertEquals("one create request", creates + 1, conversationCreates())
        assertNull(model.state.value.selected)
    }

    @Test fun G04_aCreatedSessionThatCannotBeVerifiedIsShownAsPossiblyCreatedAndNotAdopted() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        fake.createBehavior = { params -> if (!params.getBoolean("hidden")) "wrong_source" else "ok" }
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the unverified outcome is shown") { tagged("unresolved_send_") == 1 && textShown("may have been created") }
        settle()
        assertEquals("no Retry", 0, tagged("retry_"))
        assertEquals(creates + 1, conversationCreates())
        assertTrue("not adopted as a destination", app.wiring().core.sessions.allowlist(null).entries.none { it.alias == "garden" })
        assertNull(model.state.value.selected)
    }

    @Test fun G05_aDoubleTapOnSendRoutesAndCreatesOnce() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        openNew(model)
        rule.onNodeWithTag("composer").performTextInput("plan the beds")
        rule.onNodeWithTag("send").performClick()
        runCatching { rule.onNodeWithTag("send").performClick() }
        waitFor("created and open") { model.state.value.selected?.alias == "garden" }
        val garden = model.state.value.selected!!.storedSessionId
        waitFor("delivered") { promptsTo(garden).isNotEmpty() }
        idle(1_500); settle()
        assertEquals("one routing pass", 1, routerPrompts().size)
        assertEquals("one create", creates + 1, conversationCreates())
        assertEquals("delivered once", listOf("Plan the beds"), promptsTo(garden))
    }

    @Test fun G06_aCreatedConversationThatFailsToOpenIsDeliveredOnceSaidBesideTalkAndNeverCreatedAgain() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        val failOpen = AtomicBoolean(true)
        fake.messagesHook = { session, _, _ -> if (session != alpha && !isRouter(session) && failOpen.get()) 503 else 0 }
        decide = create("Garden plans", "garden", "Plan the beds")
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the conversation was created", 30_000) { app.wiring().core.sessions.allowlist(null).entries.any { it.alias == "garden" } }
        val garden = app.wiring().core.sessions.allowlist(null).entries.first { it.alias == "garden" }.storedSessionId
        waitFor("its request was delivered") { promptsTo(garden).isNotEmpty() }
        waitFor("the failed open is said beside Talk", 60_000) { model.state.value.failure != null && exists("action_failure") }
        failOpen.set(false)
        idle(1_500); settle()
        assertEquals("delivered once", listOf("Plan the beds"), promptsTo(garden))
        assertEquals("created once", creates + 1, conversationCreates())
        assertEquals("one routing pass", 1, routerPrompts().size)
    }

    @Test fun G07_withVoiceRoutingOffATypedNewChatStillUsesTheRouterAndCreatesOnce() {
        val alpha = titled("Synthetic alpha", "alpha")
        app.settings.routingEnabled = false
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        openNew(model)
        sendTyped("plan the beds")
        waitFor("created and open") { model.state.value.selected?.alias == "garden" }
        settle()
        assertEquals("one routing pass", 1, routerPrompts().size)
        assertEquals(creates + 1, conversationCreates())
        assertFalse("the voice routing switch is untouched", app.settings.routingEnabled)
        assertEquals(0, fake.speakRequests.get())
    }

    private inner class Media : LiveTransport {
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            event("{\"type\":\"session.started\",\"session\":{\"id\":\"live-new-chat\"}}")
        }
        override fun send(json: String) = true
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
    }

    @Test fun G08_talkOnTheNewChatStartsAnIndependentPhoneLiveThatNeitherBindsNorCreates() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.routeFactory = { _ -> object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.transportFactory = { Media() }
        app.live.admission = { app.live.admitted(it) }
        val alpha = titled("Synthetic alpha", "alpha")
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 5))
        val model = showWith(alpha)
        val creates = conversationCreates()
        openNew(model)
        rule.onNodeWithTag("talk").performClick(); settle()
        waitFor("a Phone Live is ready") { app.live.state.value.ready && app.live.state.value.origin == VoiceOrigin.PHONE }
        assertNull("the New chat stays unbound", model.state.value.selected)
        assertTrue("and on screen", exists("composer") && exists("chat_list"))
        assertEquals("nothing was created", creates, conversationCreates())
        assertTrue("no typed routing pass", routerPrompts().isEmpty())
        app.live.end(); settle()
        assertTrue(await { !app.live.active })
        assertNull(model.state.value.selected)
        assertTrue("the New chat is still the screen", exists("composer"))
        assertEquals(creates, conversationCreates())
    }
}
