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
import com.rumi.hermesvoice.core.voice.AssembledRoute
import com.rumi.hermesvoice.core.voice.DestinationEntry
import org.json.JSONObject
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
 * SCRATCH HARNESS (never packaged). Source81: the Phone's New opens the SAME chat surface (ChatTab/ChatPane, composer, Send,
 * attach, back) with empty content and no destination; nothing is created or registered until the first real request, whose
 * destination, normalization and name the existing routing session decides. Through the real MainActivity, PhoneViewModel,
 * PhoneApp wiring and repository against the Hermes dashboard contract double; the routing agent is a synthetic stand-in that
 * answers the decision a test scripts (it exercises the app's contract, not routing quality). Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneProvisionalChatR81RoboTest : PhoneNavRoboBase() {

    /** The routing stand-in's next decision, given the reference the routing prompt asked it to carry. */
    @Volatile private var decide: (String) -> String = { ref -> noWork(ref) }

    private fun refOf(prompt: String) = Regex("\"ref\":\"([^\"]+)\"").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun isRouter(stored: String) = fake.rows[stored]?.source == AppSources.ROUTER
    private fun routerId() = fake.rows.values.first { it.source == AppSources.ROUTER }.id
    private fun routerPrompts() = fake.rawPrompts.toList().filter { isRouter(it.first) }.map { it.second }
    private fun promptsTo(stored: String) = fake.rawPrompts.toList().filter { it.first == stored }.map { it.second }
    private fun conversationCreates() = fake.rpcLog.toList().count {
        it.optString("method") == "session.create" && it.optJSONObject("params")?.optString("source") == "gui"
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
        fake.sourceScripts[AppSources.ROUTER] = { _ -> listOf(FakeHermesDashboard.complete(decide(refOf(routerPrompts().last())))) }
    }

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
        assertEquals("New opens no title dialog", 0, count("create_dialog"))
        waitFor("New shows the existing chat surface with its composer") { exists("chat_list") && exists("composer") && exists("send") }
        assertNull("a New chat is bound to no conversation", model.state.value.selected)
    }

    private fun sendTyped(text: String) {
        rule.onNodeWithTag("composer").performTextInput(text)
        rule.onNodeWithTag("send").performClick()
    }

    @Test fun P01_newOpensTheExistingChatSurfaceEmptyWithoutADialogACreateOrARegistryWrite() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val rows = fake.rows.size
        val creates = conversationCreates()
        val registry = app.wiring().core.sessions.registry.all()
        openNew(model)
        assertTrue("the same chat's attach and back controls", exists("attach") && exists("back_button"))
        assertEquals("empty content: no rows and no greeting", 0, tagged("message_"))
        assertEquals("the composer starts empty", "", fieldText("composer"))
        assertEquals("no saved or shown title of its own", 0, rule.onAllNodes(SemanticsMatcher("New conversation title") { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "New conversation" } == true
        }).fetchSemanticsNodes().size)
        settle()
        assertEquals("no session was created", rows, fake.rows.size)
        assertEquals("no conversation create", creates, conversationCreates())
        assertEquals("no registry write", registry, app.wiring().core.sessions.registry.all())
        assertEquals("the existing named chat is unchanged", "Synthetic alpha", app.wiring().core.sessions.activeConversation(alpha)?.title)
    }

    @Test fun P02_theFirstTypedMessageIsRoutedOnceCreatedOnceAndAdoptedWithoutAnyVoiceEffect() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the tomato beds for spring")
        openNew(model)
        sendTyped("plan my tomato beds")
        waitFor("the router's new conversation is created and open") { model.state.value.selected?.alias == "garden" && exists("chat_list") }
        val created = model.state.value.selected!!
        waitFor("the destination received the router's request") { promptsTo(created.storedSessionId).isNotEmpty() }
        settle()
        assertEquals("one routing pass", 1, routerPrompts().size)
        assertTrue("the routing pass carried the typed words", routerPrompts().single().contains("plan my tomato beds"))
        assertEquals("one conversation created", creates + 1, conversationCreates())
        assertEquals("named by the router", "Garden plans", created.title)
        assertEquals("created with this app's conversation source", AppSources.CONVERSATION, fake.rows.getValue(created.storedSessionId).createdSource)
        assertEquals("the destination got exactly the router's request, unmarked", listOf("Plan the tomato beds for spring"), promptsTo(created.storedSessionId))
        assertTrue("it is a listed destination now", app.wiring().core.sessions.allowlist(null).entries.any { it.alias == "garden" })
        assertEquals("no acknowledgement or answer was spoken", 0, fake.speakRequests.get())
        assertTrue("typed is the last accepted input (no voice acceptance)", app.replyInput.state().text)
        assertEquals("the earlier chat is unchanged", "Synthetic alpha", app.wiring().core.sessions.activeConversation(alpha)?.title)
        assertTrue("nothing went to the earlier chat", promptsTo(alpha).isEmpty())
    }

    @Test fun P03_aRouteToAListedConversationBindsToItWithoutCreating() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = route("alpha", "Summarise the meeting notes")
        openNew(model)
        sendTyped("summarise the meeting notes please")
        waitFor("the new chat is bound to the routed conversation") { model.state.value.selected?.storedSessionId == alpha && exists("chat_list") }
        waitFor("the destination received the request") { promptsTo(alpha).isNotEmpty() }
        settle()
        assertEquals("nothing was created", creates, conversationCreates())
        assertEquals(listOf("Summarise the meeting notes"), promptsTo(alpha))
        assertEquals("its name is unchanged", "Synthetic alpha", model.state.value.selected?.title)
        assertEquals(0, fake.speakRequests.get())
    }

    @Test fun P04_aClarificationIsShownCreatesNothingAndTheAnswerIsRoutedWithIt() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = clarify("Which garden do you mean?")
        openNew(model)
        sendTyped("my garden")
        waitFor("the router's question is shown in the chat") { textShown("Which garden do you mean?") }
        settle()
        assertNull("still no destination", model.state.value.selected)
        assertEquals("nothing was created", creates, conversationCreates())
        assertTrue("nothing went to a conversation", promptsTo(alpha).isEmpty())
        assertEquals("not shown as a failure", 0, tagged("failed_send_"))
        assertTrue("the router accepted the typed input: typed is the last input", app.replyInput.state().text)
        assertFalse("no typed submit is left unresolved", app.replyInput.state().pending)
        assertTrue("the composer stays usable", exists("composer"))
        decide = create("Community garden", "community-garden", "Plan the community garden beds")
        sendTyped("the community one")
        waitFor("the answer creates and opens the conversation") { model.state.value.selected?.alias == "community-garden" }
        val second = routerPrompts().last()
        assertEquals("two routing passes in all", 2, routerPrompts().size)
        assertTrue("the second pass carries the question and the first message", second.contains("Which garden do you mean?") && second.contains("my garden"))
        assertTrue("and the answer", second.contains("the community one"))
        assertEquals(creates + 1, conversationCreates())
    }

    @Test fun P05_noWorkIsShownAsTheRoutersAnswerAndCreatesNothing() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = { ref -> noWork(ref) }
        openNew(model)
        sendTyped("thanks, that is all")
        waitFor("the router's answer is shown") { tagged("router_reply_") == 1 }
        settle()
        assertNull(model.state.value.selected)
        assertEquals(creates, conversationCreates())
        assertEquals("not a failure", 0, tagged("failed_send_"))
        assertEquals("not an unresolved send", 0, tagged("unresolved_send_"))
        assertTrue(app.replyInput.state().text)
        assertEquals("one routing pass", 1, routerPrompts().size)
    }

    @Test fun P06_aRoutingSubmitThatMayHaveBeenReceivedIsNeverResentAndHoldsAutomaticAudio() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        fake.turnBehavior = { stored -> if (isRouter(stored)) "session_limit" else "start_first" }
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the unresolved state is shown") { tagged("unresolved_send_") == 1 }
        idle(1_500); settle()
        assertEquals("never sent again", 1, routerPrompts().size)
        assertEquals("no Retry for a request that may have been received", 0, tagged("retry_"))
        assertEquals("nothing was created", creates, conversationCreates())
        assertNull(model.state.value.selected)
        assertTrue("an unresolved typed submit holds automatic audio", app.replyInput.state().pending)
    }

    @Test fun P07_aRoutingSubmitRefusedBeforeAcceptanceIsNotSentAndOnlyTheUsersRetrySendsIt() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        fake.turnBehavior = { stored -> if (isRouter(stored)) "not_owned" else "start_first" }
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the not-sent row with Retry is shown") { tagged("failed_send_") == 1 && tagged("retry_") == 1 }
        settle()
        assertEquals("nothing reached the router", 0, routerPrompts().size)
        assertEquals(creates, conversationCreates())
        assertFalse("a definitively unsent submit holds nothing", app.replyInput.state().pending)
        assertFalse("and is not a typed acceptance", app.replyInput.state().text)
        fake.turnBehavior = { "start_first" }
        rule.onAllNodes(SemanticsMatcher("retry") { node -> node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("retry_") == true })[0].performClick()
        waitFor("the user's retry is routed and creates the conversation") { model.state.value.selected?.alias == "garden" }
        assertEquals("one routing pass reached the router", 1, routerPrompts().size)
        assertEquals(creates + 1, conversationCreates())
    }

    @Test fun P08_attachmentsAreKeptAndTheUnsupportedFirstAttachmentIsSaidExplicitly() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Notes", "notes", "Summarise the notes")
        openNew(model)
        val file = java.io.File(app.cacheDir, "r81-notes.txt").apply { writeText("synthetic notes") }
        model.addAttachment(android.net.Uri.fromFile(file))
        waitFor("attached") { model.state.value.attachments.size == 1 && exists("attachment_0") }
        sendTyped("summarise the attached notes")
        settle()
        assertEquals("nothing was routed", 0, routerPrompts().size)
        assertEquals("nothing was created", creates, conversationCreates())
        assertEquals("the attachment is kept", 1, model.state.value.attachments.size)
        assertEquals("the text is kept", "summarise the attached notes", model.state.value.draft)
        assertTrue("the boundary is said explicitly", model.state.value.failure.orEmpty().contains("attach", ignoreCase = true))
        assertTrue("the existing attachment row and controls remain", exists("attachment_0") && exists("attach"))
        assertNull(model.state.value.selected)
    }

    @Test fun P09_aDecisionArrivingAfterTheUserLeftDeliversOnceButDoesNotMoveTheScreen() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        decide = create("Garden plans", "garden", "Plan the beds")
        fake.turnBehavior = { stored -> if (isRouter(stored)) "hold" else "start_first" }
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        rule.onNodeWithTag("back_button").performClick()
        waitFor("the list is shown") { exists("new_conversation_button") && !exists("chat_list") }
        fake.finishHeldTurn(routerId())
        waitFor("the conversation is created and listed") { app.wiring().core.sessions.allowlist(null).entries.any { it.alias == "garden" } }
        val garden = app.wiring().core.sessions.allowlist(null).entries.first { it.alias == "garden" }.storedSessionId
        waitFor("its request is delivered") { promptsTo(garden).isNotEmpty() }
        settle()
        assertEquals("delivered once", listOf("Plan the beds"), promptsTo(garden))
        assertNull("the user's navigation is not overridden", model.state.value.selected)
        assertFalse("still on the list", exists("chat_list"))
    }

    @Test fun P10_aDecisionArrivingAfterSignOutCreatesAndSendsNothing() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val creates = conversationCreates()
        decide = create("Garden plans", "garden", "Plan the beds")
        fake.turnBehavior = { stored -> if (isRouter(stored)) "hold" else "start_first" }
        openNew(model)
        sendTyped("plan the beds")
        waitFor("the router has the request") { routerPrompts().size == 1 }
        val router = routerId()
        model.signOut()
        waitFor("signed out") { !model.state.value.signedIn }
        fake.finishHeldTurn(router)
        idle(1_500); settle()
        assertEquals("nothing was created for the old sign-in", creates, conversationCreates())
        assertTrue("nothing was sent anywhere else", fake.rawPrompts.toList().none { !isRouter(it.first) })
        assertNull(model.state.value.selected)
    }

    @Test fun P11_aPhoneVoiceTurnAcceptedOnTheNewChatBindsItButAWatchTurnDoesNot() {
        val alpha = titled("Synthetic alpha", "alpha")
        app.settings.routingEnabled = true
        app.settings.autoNavigateToRouted = false
        val model = showWith(alpha)
        openNew(model)
        app.routedNavigation.onAccepted("r81-watch-turn", VoiceOrigin.WATCH)
        app.routedNavigation.onDelivered(AssembledRoute("r81-watch-turn", VoiceOrigin.WATCH, "words", DestinationEntry("alpha", alpha), "ack"))
        settle()
        assertNull("a Watch turn does not bind the Phone's New chat", model.state.value.selected)
        assertTrue("the New chat is still shown", exists("composer") && exists("chat_list"))
        app.routedNavigation.onAccepted("r81-phone-turn", VoiceOrigin.PHONE)
        app.routedNavigation.onDelivered(AssembledRoute("r81-phone-turn", VoiceOrigin.PHONE, "words", DestinationEntry("alpha", alpha), "ack"))
        waitFor("the Phone's routed voice turn binds the New chat to its conversation") {
            model.state.value.selected?.storedSessionId == alpha && exists("chat_list")
        }
    }
}
