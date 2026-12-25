package com.rumi.hermesvoice.phone

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.voice.PendingPhase
import com.rumi.hermesvoice.core.voice.PendingTurn
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Only pending requests have actions, scoped to their own conversation or as yet unrouted. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneConversationActionsRoboTest : PhoneNavRoboBase() {
    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun assertNoVoiceRows(where: String) {
        for (tag in listOf("pending_requests", "pending_stop_0", "unplayed_replies", "unplayed_play_0", "unplayed_background_status", "unplayed_background_action"))
            assertFalse("no $tag on $where", exists(tag))
    }
    private fun nothingWasStoppedOrPlayed(model: PhoneViewModel) {
        assertNotEquals("no request was stopped", "That request already ended", model.state.value.voiceStatus)
        assertFalse("no reply was played", shown("can't be played again"))
        assertFalse("nothing records", app.manualCapture.busy || model.state.value.recording)
        assertFalse(app.live.active); assertTrue("nothing submitted", fake.prompts.isEmpty())
    }

    @Test fun A27_01_pendingStopsAreScopedToTheirChat() {
        val alpha = titled("Alpha", "alpha"); val beta = titled("Beta", "beta")
        val model = showWith(alpha, beta)
        app.pendingTurns.value = listOf(PendingTurn("turn-alpha", VoiceOrigin.PHONE, PendingPhase.AWAITING, "alpha"),
            PendingTurn("turn-unrouted", VoiceOrigin.WATCH, PendingPhase.TRANSMITTING, null))
        waitFor("the screen knows them") { model.state.value.pending.size == 2 }
        settle()
        assertNoVoiceRows("the list")
        assertEquals("one Talk", 1, count("talk"))
        rule.onNodeWithTag("settings_button").performClick(); settle()
        assertNoVoiceRows("Settings")
        systemBack()
        openSettled(model, alpha)
        assertTrue("alpha's request and the unrouted one", exists("pending_stop_0") && exists("pending_stop_1"))
        rule.onNodeWithTag("pending_0").assertTextContains("Request to alpha", substring = true)
        assertFalse("beta's reply is not in alpha's chat", exists("unplayed_replies"))
        systemBack()
        assertNoVoiceRows("the list again")
        openSettled(model, beta)
        assertFalse("no replay", exists("unplayed_play_0"))
        assertTrue("only the unrouted request", exists("pending_stop_0") && !exists("pending_stop_1"))
        rule.onNodeWithTag("pending_0").assertTextContains("Watch request", substring = true)
        assertEquals("one Talk", 1, count("talk"))
        nothingWasStoppedOrPlayed(model)
    }

    @Test fun A27_02_theChatsStopTargetsItsOwnRequest() {
        val alpha = titled("Alpha", "alpha")
        val model = showWith(alpha)
        app.pendingTurns.value = listOf(PendingTurn("turn-alpha", VoiceOrigin.PHONE, PendingPhase.AWAITING, "alpha"))
        waitFor("the screen knows them") { model.state.value.pending.size == 1 }
        openSettled(model, alpha)
        nothingWasStoppedOrPlayed(model)
        rule.onNodeWithTag("pending_stop_0").performClick(); settle()
        waitFor("that request's own Stop ran") { model.state.value.voiceStatus == "That request already ended" }
        assertFalse(shown("Play again"))
        assertTrue("nothing submitted", fake.prompts.isEmpty())
    }
}
