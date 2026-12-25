package com.rumi.hermesvoice.watch

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnStage
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderHistory
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.ReaderSessionsState
import com.rumi.hermesvoice.core.watchlink.VoiceOutcomeText
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import com.rumi.hermesvoice.core.watchlink.WatchTalkState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * What the Phone says of a request that was not sent, or that Hermes may already have, is readable to its last word on either Watch screen:
 * every character is laid out and inside the round screen, at the owner's Watch's size, the emulator's and the smallest, at a normal and a
 * large font. The production surfaces with real fonts; synthetic rows, no device.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w203dp-h203dp-round-340dpi", shadows = [RecordingVibratorShadow::class])
class WatchNoticeFitsRoboTest {
    private val rule = createComposeRule()
    private val host = org.junit.rules.TestRule { base, _ -> object : org.junit.runners.model.Statement() {
        override fun evaluate() {
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(android.content.ComponentName(app.packageName, androidx.activity.ComponentActivity::class.java.name))
            base.evaluate()
        }
    } }
    @get:Rule val chain: org.junit.rules.RuleChain = org.junit.rules.RuleChain.outerRule(host).around(rule)
    @After fun drain() {
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        val companion = Class.forName("androidx.compose.ui.platform.AndroidUiDispatcher").getDeclaredField("Companion").also { it.isAccessible = true }.get(null)
        val context = companion.javaClass.getMethod("getMain").invoke(companion) as kotlin.coroutines.CoroutineContext
        val dispatcher = context[kotlin.coroutines.ContinuationInterceptor]!!
        for (name in listOf("scheduledTrampolineDispatch", "scheduledFrameDispatch")) {
            dispatcher.javaClass.getDeclaredField(name).also { it.isAccessible = true }.setBoolean(dispatcher, false)
        }
    }

    private fun refused(stage: VoiceTurnStage, sent: Boolean = false, cause: DiagCause? = null) =
        VoiceOutcomeText.describe(VoiceTurnOutcome.NotDelivered(stage, "synthetic", possiblySent = sent).apply { diagCause = cause })
    private val restarting = refused(VoiceTurnStage.ROUTING, cause = DiagCause.GATEWAY_UNAVAILABLE)
    private val uncertain = refused(VoiceTurnStage.DELIVERING, sent = true)
    /** The longest of the fixed ones. */
    private val speech = refused(VoiceTurnStage.TRANSCRIBING, cause = DiagCause.STT_UNAVAILABLE)

    private var talk by mutableStateOf(WatchTalkState())
    private var owed by mutableStateOf<String?>(null)
    private var chat by mutableStateOf(false)
    private var fontScale by mutableStateOf(1f)
    private val rows = (1..6).map { ReaderSessionRow("s$it", "Conversation $it", "c$it", "", it.toDouble()) }
    private val history = ReaderHistory("s1", (1L..12L).map { ReaderMessageRow(it, if (it % 2 == 0L) "assistant" else "user", "Message $it", false) }, status = LoadStatus.READY)

    private fun show() {
        rule.setContent {
            val screen = LocalConfiguration.current
            assertTrue(screen.isScreenRound)
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                MaterialTheme {
                    Box(Modifier.requiredSize(screen.screenWidthDp.dp, screen.screenHeightDp.dp).testTag("screen")) {
                        val status = @androidx.compose.runtime.Composable { TalkStatusLine(talk, wakeListening = false, failure = owed) }
                        if (chat) ChatSurface("Synthetic", history, remember { FocusRequester() }, {}, {}, {}, status)
                        else SessionsSurface(ReaderSessionsState(rows = rows, status = LoadStatus.READY), "s1", remember { FocusRequester() }, {}, {}, {}, talkStatus = status)
                    }
                }
            }
        }
    }

    private fun layout(): Pair<TextLayoutResult, Rect> {
        rule.waitForIdle()
        val node = rule.onNodeWithTag("talk_status", useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        rule.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts) }
        return layouts.single() to Rect(node.positionInRoot, androidx.compose.ui.geometry.Size(node.size.width.toFloat(), node.size.height.toFloat()))
    }
    private fun screen() = rule.onNodeWithTag("screen").fetchSemanticsNode().let { Rect(it.positionInRoot, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }

    private fun assertWhole(text: String, where: String) {
        val (layout, at) = layout()
        assertEquals(where, text, layout.layoutInput.text.text)
        assertFalse("$where: a line is dropped", layout.hasVisualOverflow)
        assertEquals("$where: laid out to its last word", text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        val screen = screen()
        for (i in text.indices) if (!text[i].isWhitespace()) {
            val box = layout.getBoundingBox(i).translate(at.topLeft)
            for (corner in listOf(box.topLeft, box.topRight, box.bottomLeft, box.bottomRight))
                assertTrue("$where: '${text[i]}' at $i is past the round edge ($box in $screen)", (corner - screen.center).getDistance() <= screen.width / 2)
        }
    }

    private fun everyNoticeIsWhole() {
        show()
        for (scale in listOf(1f, 1.3f)) for (inChat in listOf(false, true)) for (text in listOf(restarting, uncertain, speech)) {
            fontScale = scale; chat = inChat
            // Owed to the person, then kept on the line after it was shown.
            owed = text; talk = WatchTalkState()
            assertWhole(text, "owed, font $scale, chat $inChat")
            owed = null; talk = WatchTalkState(line = text)
            assertWhole(text, "shown, font $scale, chat $inChat")
        }
    }

    @Test fun N01_everyNoticeIsWholeOnTheOwnersWatch() = everyNoticeIsWhole()

    @Test @Config(qualifiers = "w227dp-h227dp-round-320dpi") fun N02_everyNoticeIsWholeOnALargeRoundScreen() = everyNoticeIsWhole()

    @Test @Config(qualifiers = "w192dp-h192dp-round-320dpi") fun N03_everyNoticeIsWholeOnTheSmallestRoundScreen() = everyNoticeIsWhole()

    @Test fun N04_theLastMessageCanBeScrolledClearOfTheNotice() {
        chat = true; owed = uncertain
        show()
        rule.onNodeWithTag("chat_list").performScrollToIndex(history.messages.size)
        repeat(3) { rule.onNodeWithTag("chat_list").performTouchInput { swipeUp() } }
        val top = layout().second.top
        val last = rule.onNodeWithText("Message 12", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("the last message ($last) ends above the notice ($top)", last.height > 0 && last.bottom <= top)
    }

    @Test fun N05_anyOtherStatusKeepsItsTwoLinesAndItsPlace() {
        talk = WatchTalkState(phase = WatchPhase.RECORDING, turnId = "turn-1", line = "Listening…", notice = restarting)
        show()
        val gap = { layout().second.let { (screen().bottom - it.bottom) / rule.density.density } }
        assertEquals("● Recording · hold 1 s to send", layout().first.layoutInput.text.text)
        assertEquals("the recording line stays at the bottom", 10f, gap(), 1f)
        talk = WatchTalkState(line = "Synthetic other status " + "that goes on ".repeat(12))
        assertEquals(2, layout().first.lineCount)
        assertEquals(10f, gap(), 1f)
    }
}
