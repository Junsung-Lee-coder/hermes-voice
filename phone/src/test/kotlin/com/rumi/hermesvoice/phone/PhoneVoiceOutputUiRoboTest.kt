package com.rumi.hermesvoice.phone

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.FakeDevices
import com.rumi.hermesvoice.core.Gear
import com.rumi.hermesvoice.core.headset.*
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.l10n.tr
import io.mockk.every
import io.mockk.mockk
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneVoiceOutputUiRoboTest : PhoneRoboBase() {
    private val compose = createComposeRule()
    @get:Rule val cleanupThenCompose: org.junit.rules.RuleChain = org.junit.rules.RuleChain.outerRule(ComposeDispatcherCleanup()).around(compose)
    @Before fun setUp() = baseSetUp()
    @After fun tearDown() = baseTearDown()

    private class Picker(override val supportsSwitcher: Boolean = true) : OutputPickerPlatform {
        var profiles = emptyList<OutputKey>()
        var changed: (() -> Unit)? = null
        var switches = 0
        var opened = true

        override fun watchA2dp(changed: () -> Unit): AutoCloseable {
            this.changed = changed
            return AutoCloseable { this.changed = null }
        }

        override fun connectedA2dp() = profiles
        override fun showOutputSwitcher(): Boolean { switches++; return opened }
    }

    @Test fun ruleTracksTheChoiceAndBothSwitchesRemainEditable() {
        val model = PhoneViewModel(app)
        val picker = Picker()
        compose.setContent {
            val state by model.state.collectAsState()
            MaterialTheme { Column { VoiceOutputMenu(state.voiceOutput, state.watch, model.outputs, null, picker, model::setVoiceOutput) } }
        }
        val rule = compose.onNodeWithTag("voice_output_rule")
        rule.assertTextEquals(app.tr("Nothing plays while your last message was typed."))
        compose.runOnIdle {
            model.setSpeakLaterReplies(true)
            model.setUseHeadset(true)
            model.setVoiceOutput(VoiceOutput.Phone)
        }
        rule.assertTextEquals(app.tr("Replies to typed messages and later replies also play here."))
        assertTrue(app.laterConsent.enabled && app.settings.useHeadset)
        compose.runOnIdle {
            model.setSpeakLaterReplies(false)
            model.setUseHeadset(false)
            model.setVoiceOutput(VoiceOutput.None)
        }
        rule.assertDoesNotExist()
        assertFalse(app.laterConsent.enabled)
        assertFalse(app.settings.useHeadset)
    }

    @Test fun dropdownUpdatesAnOpenMenuAndKeepsTheDisconnectedChoiceChecked() {
        val picker = Picker()
        val devices = FakeDevices(listOf(Gear.speaker, Gear.a2dp, Gear.scoOut))
        var choice by mutableStateOf<VoiceOutput>(VoiceOutput.Default)
        val policy = HeadsetPolicy({ false }, devices) { choice }
        compose.setContent {
            MaterialTheme {
                Column { VoiceOutputMenu(choice, WatchSettings(), policy, null, picker) { choice = it } }
            }
        }
        val field = compose.onNodeWithTag("voice_output")
        field.performClick()
        for (row in listOf("none","default","phone","watch","headset","device_0")) compose.onNodeWithTag("voice_output_$row").assertExists()
        compose.onNodeWithTag("voice_output_default").assertIsSelected()
        compose.onNodeWithTag("voice_output_device_1").assertDoesNotExist()
        compose.runOnIdle { devices.connect(Gear.a2dp, Gear.bleSpeaker) }
        compose.onNodeWithTag("voice_output_device_1").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(VoiceOutput.Device(Gear.bleSpeaker.outputKey()), choice) }
        field.performClick()
        compose.runOnIdle { devices.disconnectAll() }
        compose.onNodeWithTag("voice_output_device_0").assertIsSelected().assertTextContains(Gear.bleSpeaker.name)
        compose.runOnIdle { devices.connect(Gear.bleSpeaker.copy(id = 99)) }
        compose.onNodeWithTag("voice_output_device_0").assertIsSelected()
        compose.onNodeWithTag("voice_output_device_1").assertDoesNotExist()
    }

    @Test fun twoConnectedDevicesCanBeSelectedInEitherDirectionAsAndroidChangesTheActiveOutput() {
        val buds = Gear.a2dp
        val speaker = buds.copy(id = 78, address = "12:34:56:78:90:12", name = "Desk speaker")
        val devices = FakeDevices(listOf(buds.copy(address = "XX:XX:XX:XX:00:01")))
        val picker = Picker()
        var visible by mutableStateOf(true)
        var choice by mutableStateOf<VoiceOutput>(VoiceOutput.Default)
        val policy = HeadsetPolicy({ false }, devices) { choice }
        compose.setContent {
            if (visible) Column {
                VoiceOutputMenu(choice, WatchSettings(), policy, null, picker) {
                    app.settings.voiceOutput = it
                    choice = app.settings.voiceOutput
                }
            }
        }
        val field = compose.onNodeWithTag("voice_output")
        val active = compose.onNodeWithTag("voice_output_device_0")
        val inactive = compose.onNodeWithTag("voice_output_device_1")
        val subtitle = app.tr("Connected · Audio is going to another Bluetooth device")
        val hint = app.tr("Connected. Switch Android’s audio output to this device to hear speech.")
        val switch = compose.onNodeWithTag("voice_output_switch")
        field.performClick()
        inactive.assertDoesNotExist()
        compose.runOnIdle {
            picker.profiles = listOf(buds.outputKey(), speaker.outputKey())
            picker.changed!!.invoke()
        }
        active.assertTextContains(buds.name)
        inactive.assertTextContains(speaker.name).assertTextContains(subtitle)
        compose.onNodeWithTag("voice_output_device_2").assertDoesNotExist()
        inactive.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(VoiceOutput.Device(speaker.outputKey()), choice)
            assertEquals(VoiceRoute.Blocked(HeadsetText.OUTPUT_MISSING), policy.route())
        }
        compose.onNodeWithText(hint).assertExists()
        switch.performClick()
        compose.runOnIdle { assertEquals(1, picker.switches) }
        field.performClick()
        inactive.assertIsSelected()
        compose.runOnIdle { devices.connect(speaker) }
        active.assertIsSelected().assertTextEquals(speaker.name)
        inactive.assertIsNotSelected().assertTextContains(buds.name).assertTextContains(subtitle)
        compose.onNodeWithTag("voice_output_device_2").assertDoesNotExist()
        compose.onNodeWithText(hint).assertDoesNotExist()
        switch.assertDoesNotExist()
        compose.runOnIdle { assertEquals(VoiceRoute.Bound(speaker), policy.route()) }
        inactive.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(VoiceOutput.Device(buds.outputKey()), choice)
            assertTrue(policy.route() is VoiceRoute.Blocked)
            picker.opened = false
        }
        switch.performClick()
        switch.assertDoesNotExist()
        compose.onNodeWithText(hint).assertExists()
        compose.runOnIdle { devices.connect(buds) }
        compose.onNodeWithText(hint).assertDoesNotExist()
        field.performClick()
        active.assertIsSelected().assertTextEquals(buds.name)
        inactive.performScrollTo().assertTextContains(speaker.name)
        active.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(VoiceRoute.Bound(buds), policy.route())
            visible = false
        }
        compose.waitForIdle()
        assertNull(picker.changed)
        assertEquals(0, devices.watching)
    }

    @Test fun inactiveAndDisconnectedAreDistinctEvenWithoutASystemSwitcher() {
        val picker = Picker(supportsSwitcher = false).apply { profiles = listOf(Gear.a2dp.outputKey()) }
        val choice = VoiceOutput.Device(Gear.a2dp.outputKey())
        val policy = HeadsetPolicy({ false }, FakeDevices()) { choice }
        compose.setContent { Column { VoiceOutputMenu(choice, WatchSettings(), policy, null, picker) {} } }
        compose.onNodeWithTag("voice_output_switch").assertDoesNotExist()
        compose.onNodeWithText(app.tr("Connected. Switch Android’s audio output to this device to hear speech.")).assertExists()
        compose.onNodeWithTag("voice_output").performClick()
        compose.runOnIdle {
            picker.profiles = emptyList()
            picker.changed!!.invoke()
        }
        compose.onNodeWithTag("voice_output_device_0").assertIsSelected().assertTextContains(app.tr("Not connected"))
        compose.onNodeWithTag("voice_output_device_1").assertDoesNotExist()
        compose.onNodeWithText(app.tr("Speech stays off until the device connects.")).assertExists()
    }

    @Test fun settingsPublishesEffectiveLiveButDisplaysAndSavesBothStoredSwitches() {
        val sent = java.util.concurrent.ConcurrentLinkedQueue<WatchSettings>()
        val data = mockk<DataClient>()
        every { data.putDataItem(any()) } answers {
            val request = firstArg<PutDataRequest>()
            if (request.uri.path == WatchLinkPaths.SETTINGS)
                WatchSettings.parse(DataMap.fromByteArray(request.data!!).getString("json"))?.let(sent::add)
            Tasks.forResult(mockk<DataItem>(relaxed = true))
        }
        every { Wearable.getDataClient(any<android.content.Context>()) } returns data
        val before = app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
        val model = PhoneViewModel(app)
        compose.setContent {
            val state by model.state.collectAsState()
            MaterialTheme { SettingsTab(state, model, false) }
        }
        compose.onNodeWithTag("voice_output").performScrollTo().performClick()
        compose.onNodeWithTag("voice_output_phone").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(await { sent.any { it.revision > before.revision && it.phoneLiveEnabled && !it.watchLiveEnabled } })
        assertEquals(VoiceOutput.Phone, app.settings.voiceOutput)
        assertTrue(model.state.value.watch.watchLiveEnabled)
        model.setLateReplyLiveMic(true)
        val stored = app.settings.watchSettings()
        assertTrue(stored.watchLiveEnabled)
        assertTrue(await { sent.contains(stored.copy(watchLiveEnabled = false)) })
    }
}
