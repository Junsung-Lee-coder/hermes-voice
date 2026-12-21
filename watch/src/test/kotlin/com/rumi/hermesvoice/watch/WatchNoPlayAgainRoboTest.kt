package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.wear.compose.material.MaterialTheme
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItemBuffer
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.watchlink.TurnStateMessage
import com.rumi.hermesvoice.core.watchlink.TurnTrigger
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchTalkState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

private const val TURN_ID = "fixture-watch-turn"
private const val PHONE_NODE = "fixture-phone-node"
private const val PLAYBACK_FAILURE = "Delivered to Assistant; reply playback failed"

private fun ComposeTestRule.assertNoPlayAgain() {
    onNodeWithTag("play_again", useUnmergedTree = true).assertDoesNotExist()
    onNodeWithText("Play again", useUnmergedTree = true).assertDoesNotExist()
}

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchNoPlayAgainRoboTest {
    private val compose = createComposeRule()
    private val registerHostActivity = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
                base.evaluate()
            }
        }
    }

    @get:Rule val chain: RuleChain = RuleChain.outerRule(registerHostActivity).around(compose)

    @After fun drain() {
        // Match the existing composable harnesses so pending callbacks do not leak between tests.
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        val companion = Class.forName("androidx.compose.ui.platform.AndroidUiDispatcher")
            .getDeclaredField("Companion").also { it.isAccessible = true }.get(null)
        val context = companion.javaClass.getMethod("getMain").invoke(companion) as CoroutineContext
        val dispatcher = checkNotNull(context[ContinuationInterceptor])
        for (name in listOf("scheduledTrampolineDispatch", "scheduledFrameDispatch")) {
            dispatcher.javaClass.getDeclaredField(name).also { it.isAccessible = true }.setBoolean(dispatcher, false)
        }
    }

    private fun show(talk: WatchTalkState) = compose.setContent {
        MaterialTheme {
            Box(Modifier.fillMaxSize().testTag("status_host")) {
                TalkStatusLine(talk, wakeListening = false)
            }
        }
    }

    @Test fun replayFlagAloneDrawsNoStatusOrControl() {
        show(WatchTalkState(replayTurnId = TURN_ID))
        compose.onNodeWithTag("status_host").assertExists()
        compose.onNodeWithTag("talk_status", useUnmergedTree = true).assertDoesNotExist()
        compose.assertNoPlayAgain()
    }

    @Test fun playbackFailureStillDrawsTheStatusLine() {
        show(WatchTalkState(line = PLAYBACK_FAILURE, replayTurnId = TURN_ID))
        compose.onNodeWithTag("talk_status").assertTextEquals(PLAYBACK_FAILURE)
        compose.assertNoPlayAgain()
    }

    @Test fun recordingStillDrawsTheStatusLine() {
        show(WatchTalkState().startRecording(TURN_ID, TurnTrigger.PUSH_TO_TALK))
        compose.onNodeWithTag("talk_status").assertTextEquals("● Recording · hold 1 s to send")
    }
}

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchNoPlayAgainActivityRoboTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val sentPaths = ConcurrentLinkedQueue<String>()

    private fun stubWearable() {
        mockkStatic(Wearable::class)
        val node = mockk<Node>()
        every { node.id } returns PHONE_NODE
        every { node.isNearby } returns true
        every { node.displayName } returns "Fixture phone"
        val info = mockk<CapabilityInfo>()
        every { info.nodes } returns setOf(node)
        every { info.name } returns WatchLinkPaths.CAPABILITY_PHONE
        val capability = mockk<CapabilityClient>()
        every { capability.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            sentPaths.add(secondArg<String>())
            Tasks.forResult(1)
        }
        val data = mockk<DataClient>()
        every { data.getDataItems(any<Uri>()) } returns Tasks.forException<DataItemBuffer>(IllegalStateException("No fixture data item"))
        every { Wearable.getCapabilityClient(any<Context>()) } returns capability
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        every { Wearable.getChannelClient(any<Context>()) } returns mockk<ChannelClient>(relaxed = true)
        every { Wearable.getDataClient(any<Context>()) } returns data
        every { Wearable.getDataClient(any<Activity>()) } returns data
    }

    @After fun tearDown() {
        WatchVoiceService.running?.finish()
        unmockkAll()
    }

    @Test fun phoneTerminalStateShowsTheFailureWithoutOfferingOrSendingReplay() {
        val app = RuntimeEnvironment.getApplication() as WatchApp
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        stubWearable()
        ActivityScenario.launch(WatchActivity::class.java).use {
            compose.onNodeWithTag("session_list").assertExists()
            val turnId = compose.runOnIdle { checkNotNull(app.newTurn(TurnTrigger.PUSH_TO_TALK)) }
            val service = Robolectric.setupService(WatchListenerService::class.java)
            val event = mockk<MessageEvent>()
            every { event.path } returns WatchLinkPaths.STATE
            every { event.sourceNodeId } returns PHONE_NODE
            every { event.data } returns TurnStateMessage(turnId, "done", PLAYBACK_FAILURE, terminal = true, replay = true).encode()
            service.onMessageReceived(event)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(turnId, app.talk.value.replayTurnId)
            compose.onNodeWithTag("talk_status").assertTextEquals(PLAYBACK_FAILURE)
            compose.assertNoPlayAgain()
            assertTrue("The Watch sent replay: $sentPaths", WatchLinkPaths.REPLAY !in sentPaths)
        }
    }
}
