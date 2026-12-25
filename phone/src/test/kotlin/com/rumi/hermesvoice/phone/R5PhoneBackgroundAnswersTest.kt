package com.rumi.hermesvoice.phone

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ServiceCompat
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.voice.UnplayedReplyStore
import io.mockk.every
import io.mockk.mockkStatic
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/** Background answers remain an explicit Settings action. A failed Watch reply has no chat controls. */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class R5PhoneBackgroundAnswersTest : PhoneRoboBase() {
    val rule = createComposeRule()
    @get:Rule val cleanupThenCompose: org.junit.rules.RuleChain = org.junit.rules.RuleChain.outerRule(ComposeDispatcherCleanup()).around(rule)

    override fun pump() { idle(50); rule.waitForIdle() }

    @Before fun setUp() {
        baseSetUp()
        app.askNotificationsOnce()
    }

    @After fun tearDown() {
        runCatching { app.stopRelay() }
        baseTearDown()
    }

    private fun deliverStart(): org.robolectric.android.controller.ServiceController<PhoneRelayService> {
        val intent = shadowOf(app).nextStartedService
        assertNotNull("the app asked Android to start the relay service", intent)
        assertEquals(PhoneRelayService::class.java.name, intent.component?.className)
        return Robolectric.buildService(PhoneRelayService::class.java, intent).create().startCommand(0, 1)
    }

    private fun settingsContent(model: PhoneViewModel) = rule.setContent {
        val state by model.state.collectAsState()
        MaterialTheme { SettingsTab(state.copy(androidSdk = 35), model, false) }
    }

    @Test fun settingsTapAsksForTheRelayOnlyAndAdmissionIsAReportedSeparately() {
        val model = PhoneViewModel(app)
        model.setUseHeadset(true)
        app.onActivityStarted()
        val settingsBefore = app.settings.watchSettings()
        settingsContent(model)
        rule.onNodeWithTag("headset_background_status", useUnmergedTree = true).performScrollTo().assertTextEquals("Background answers: off · Turn on below")
        rule.onNodeWithTag("headset_background_action").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue("the relay was asked for", app.relay.status.wanted && app.relay.status.running)
        assertFalse("asked for is not admitted", app.relayForeground.value)
        assertFalse("no microphone", app.relay.status.microphone)
        assertEquals("no wake, listen-on or other option changed", settingsBefore, app.settings.watchSettings())
        rule.onNodeWithTag("headset_background_status").assertTextContains("waiting for Android", substring = true)
        rule.onNodeWithTag("headset_background_action").assertDoesNotExist()

        val service = deliverStart()
        assertTrue("Android admitted the foreground service", await { app.relayForeground.value })
        rule.waitForIdle()
        rule.onNodeWithTag("headset_background_status").assertTextEquals("Background answers: relay running")
        rule.onNodeWithTag("headset_background_action").assertDoesNotExist()

        service.destroy()
        assertTrue("an ended service no longer counts", await { !app.relayForeground.value })
        rule.waitForIdle()
        rule.onNodeWithTag("headset_background_action").assertExists()
    }

    @Test fun aTapWhileTheAppIsNotVisibleIsRefusedStartsNothingAndOffersTryAgain() {
        val model = PhoneViewModel(app)
        model.setUseHeadset(true)
        app.onActivityStopped()
        settingsContent(model)
        rule.onNodeWithTag("headset_background_action").performScrollTo().performClick()
        rule.waitForIdle()
        assertNull("no service start was requested from a hidden app", shadowOf(app).nextStartedService)
        assertFalse(app.relayForeground.value)
        assertFalse(app.relay.status.running)
        rule.onNodeWithTag("headset_background_status").assertTextContains("try again", substring = true, ignoreCase = true)
        rule.onNodeWithTag("headset_background_action").assertExists()
    }

    @Test fun aPlatformRefusalOfTheForegroundServiceIsShownAndNeverCountedAsAdmitted() {
        val model = PhoneViewModel(app)
        model.setUseHeadset(true)
        app.onActivityStarted()
        mockkStatic(ServiceCompat::class)
        every { ServiceCompat.startForeground(any(), any(), any(), any()) } throws SecurityException("not allowed")
        settingsContent(model)
        rule.onNodeWithTag("headset_background_action").performScrollTo().performClick()
        rule.waitForIdle()
        deliverStart()
        settle()
        rule.waitForIdle()
        assertFalse(app.relayForeground.value)
        assertFalse(PhoneRelayService.foregroundActive)
        rule.onNodeWithTag("headset_background_action").assertExists()
        rule.onNodeWithTag("headset_background_status").assertTextEquals("Background answers: blocked · Try again with this app open")
    }

    private fun storeKey(): String {
        val endpoint = HermesDashboardEndpoint.parse(app.settings.dashboardUrl)
        val digest = MessageDigest.getInstance("SHA-256").digest("$endpoint|${app.settings.profile}".toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        return UnplayedReplyStore.KEY + "_" + digest
    }

    private fun seedPrivateWatchReply(session: String): String {
        val prefs = app.getSharedPreferences(UnplayedReplyStore.PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
        val identity = com.rumi.hermesvoice.core.notify.ReplyAlert.identityOf("turn-s", "final")
        UnplayedReplyStore(SharedPreferencesKeyValueStore(prefs), key = storeKey()).put(
            UnplayedReplyStore.Entry(identity, "turn-s", VoiceOrigin.WATCH, "watch-node", session, true, "Stored private answer.", System.currentTimeMillis()))
        return identity
    }

    @Test fun aRestoredWatchPlaybackFailureDrawsNoWarningReplayOrBackgroundSetup() {
        val identity = seedPrivateWatchReply("stored-conversation")
        app.settings.useHeadset = true
        val cached = app.wiring().core.orchestrator.unplayedReplies.value.single { it.identity == identity }
        assertTrue(cached.playableHere)
        assertEquals(VoiceOrigin.WATCH, cached.origin)
        val conversation = requireNotNull(app.wiring().core.sessions.activeConversation(conversation("chat")))
            .copy(storedSessionId = cached.storedSessionId)
        val model = PhoneViewModel(app)
        rule.setContent {
            val state by model.state.collectAsState()
            MaterialTheme {
                ConversationVoiceActions(state.copy(androidSdk = 35, useHeadset = true), conversation, model::stopPending)
            }
        }
        settle()
        for (tag in listOf("unplayed_replies", "unplayed_0", "unplayed_play_0", "unplayed_unavailable_0",
                "unplayed_background_status", "unplayed_background_action", "pending_requests"))
            rule.onNodeWithTag(tag).assertDoesNotExist()
        for (line in listOf("Play again", "Play it again from the Watch", "reply was not played"))
            rule.onNodeWithText(line, substring = true).assertDoesNotExist()
        assertFalse(app.relayForeground.value)
        assertTrue(fake.rawPrompts.isEmpty())
    }
}
