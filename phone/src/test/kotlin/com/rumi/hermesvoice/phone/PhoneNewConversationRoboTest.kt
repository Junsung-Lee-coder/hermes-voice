package com.rumi.hermesvoice.phone

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * SCRATCH HARNESS (never packaged). The plus button's New conversation control through the real MainActivity, PhoneViewModel and
 * AppSessionRepository. Source81 (Owner65/66): New no longer opens a title dialog (it opens the same chat with no destination, see
 * PhoneProvisionalChatR81RoboTest), so the dialog-driving cases W02-W08, W10 and W11 are superseded and removed; the list shows no creation
 * form, nothing is offered while signed out, and the model's own createConversation stays single-flight.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneNewConversationRoboTest : PhoneNavRoboBase() {

    private fun textCount(exact: String) = rule.onAllNodes(SemanticsMatcher("text == $exact") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == exact } == true
    }).fetchSemanticsNodes().size

    private fun descriptionCount(exact: String) = rule.onAllNodes(SemanticsMatcher("description == $exact") { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == exact } == true
    }).fetchSemanticsNodes().size

    @Test fun W01_noCreationFormIsShownUntilThePlusIsTapped() {
        val alpha = titled("Synthetic alpha", "alpha")
        showWith(alpha)
        for (tag in listOf("create_dialog", "create_title", "create_alias", "create_description", "create_submit")) assertEquals("$tag hidden", 0, count(tag))
        assertEquals("no Create button on the list", 0, textCount("Create"))
        assertEquals("no 'New conversation' heading or CTA text on the list", 0, textCount("New conversation"))
        assertEquals("a single New conversation control", 1, descriptionCount("New conversation"))
    }

    @Test fun W09_theDialogIsNotOfferedWhileSignedOut() {
        val model = showing()
        model.signOut()
        waitFor("signed out") { !model.state.value.signedIn }
        settle()
        assertFalse(exists("new_conversation_button"))
        assertFalse(exists("create_dialog"))
    }

    private fun createRequests() = fake.rpcLog.toList().count { it.optString("method") == "session.create" }

    @Test fun W12_aCreateWhileAnotherIsInFlightIsRefusedAtOnceAndItsCallbackIsSettled() {
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        val rows = fake.rows.size
        val requests = createRequests()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        fake.createBehavior = { arrived.countDown(); release.await(30, TimeUnit.SECONDS); "ok" }
        val first = AtomicReference<Boolean?>(null)
        val second = AtomicReference<Boolean?>(null)
        model.createConversation("One", "one", "words") { first.set(it) }
        waitFor("the first create reached the server") { arrived.count == 0L }
        model.createConversation("Two", "two", "words") { second.set(it) }
        waitFor("the second call is settled") { second.get() != null }
        assertEquals("the second call was refused", false, second.get())
        release.countDown()
        waitFor("the first create completed") { first.get() == true }
        settle()
        assertEquals("exactly one session was created", rows + 1, fake.rows.size)
        assertEquals(requests + 1, createRequests())
        waitFor("it is open") { model.state.value.selected?.alias == "one" }
    }
}
