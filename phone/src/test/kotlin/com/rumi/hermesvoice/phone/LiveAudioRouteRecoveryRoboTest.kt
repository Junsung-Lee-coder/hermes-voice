package com.rumi.hermesvoice.phone

import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Looper
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.HeadsetDevices
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.live.LiveRouteRecovery
import com.rumi.hermesvoice.phone.live.LiveAudioRoute
import io.mockk.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class LiveAudioRouteRecoveryRoboTest {
    private lateinit var app: PhoneApp
    private lateinit var audio: AudioManager
    private lateinit var speaker: AudioDeviceInfo
    private lateinit var route: LiveAudioRoute
    private var current: AudioDeviceInfo? = null
    private var comm: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var devices: AudioDeviceCallback? = null
    private var headsetEnabled = true
    private var personal: AudioEndpoint? = null
    private var otherHeadset: AudioEndpoint? = null
    private var losses = 0
    private val requests = ArrayList<AudioDeviceInfo>()
    private val states = ArrayList<Boolean>()

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication() as PhoneApp
        val headset = HeadsetPolicy({ headsetEnabled }, object : HeadsetDevices {
            override fun outputs() = listOfNotNull(personal, otherHeadset)
            override fun inputs() = emptyList<AudioEndpoint>()
            override fun watch(onChange: () -> Unit) = AutoCloseable {}
        })
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }.set(app, lazyOf(headset))
        audio = app.getSystemService(AudioManager::class.java)
        mockkObject(audio)
        speaker = mockk<AudioDeviceInfo>(relaxed = true)
        every { speaker.id } returns 5
        every { speaker.type } returns AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        every { speaker.address } returns ""
        current = speaker
        every { audio.availableCommunicationDevices } returns listOf(speaker)
        every { audio.communicationDevice } answers { current }
        every { audio.setCommunicationDevice(any()) } answers { requests += firstArg<AudioDeviceInfo>(); true }
        every { audio.clearCommunicationDevice() } just Runs
        every { audio.addOnCommunicationDeviceChangedListener(any(), any()) } answers { comm = secondArg() }
        every { audio.removeOnCommunicationDeviceChangedListener(any()) } just Runs
        every { audio.registerAudioDeviceCallback(any(), any()) } answers { devices = firstArg() }
        every { audio.unregisterAudioDeviceCallback(any()) } just Runs
        every { audio.requestAudioFocus(any<AudioFocusRequest>()) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        every { audio.abandonAudioFocusRequest(any()) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @After fun cleanup() {
        if (::route.isInitialized) route.close()
        unmockkAll()
    }

    private fun open() {
        route = LiveAudioRoute(app, { losses++ })
        assertTrue(route.open())
        assertTrue(route.valid())
        route.observeFocus { states += it }
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test fun communicationChurnReassertsAndResumesOnReadback() {
        open(); advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        current = null; comm!!.onCommunicationDeviceChanged(null)
        assertEquals(listOf(false), states); assertTrue(route.focusHold().paused()); assertFalse(route.focusHold().held())
        assertEquals(listOf(speaker, speaker), requests)
        verifyOrder { audio.clearCommunicationDevice(); audio.setCommunicationDevice(speaker) }
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS); assertEquals(3, requests.size)
        current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(listOf(false, true), states); assertTrue(route.valid()); assertEquals(0, losses)
    }

    @Test fun callbacksWhileWaitingForReadbackCannotTriggerAnEarlySecondReassertion() {
        open()
        current = null; comm!!.onCommunicationDeviceChanged(null)
        assertEquals(listOf(speaker), requests)
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        assertEquals(listOf(speaker, speaker), requests)
        advance(1_000)
        comm!!.onCommunicationDeviceChanged(null); devices!!.onAudioDevicesAdded(arrayOf(speaker))
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1_001)
        comm!!.onCommunicationDeviceChanged(null); devices!!.onAudioDevicesRemoved(emptyArray())
        assertEquals(listOf(speaker, speaker), requests)
        verify(exactly = 1) { audio.clearCommunicationDevice() }

        advance(1)
        assertEquals(listOf(speaker, speaker, speaker), requests)
        verify(exactly = 2) { audio.clearCommunicationDevice() }
    }

    @Test fun resumingThenFlappingDoesNotResetRequestPacing() {
        open(); advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        current = null; comm!!.onCommunicationDeviceChanged(null)
        current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        assertEquals(listOf(false, true), states)

        advance(400)
        current = null; comm!!.onCommunicationDeviceChanged(null)
        assertEquals(listOf(false, true, false), states)
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 401)
        assertEquals(listOf(speaker, speaker), requests)
        verify(exactly = 1) { audio.clearCommunicationDevice() }
        advance(1)
        assertEquals(listOf(speaker, speaker, speaker), requests)
        verify(exactly = 2) { audio.clearCommunicationDevice() }
    }

    @Test fun existingEnd_routeRecoveryExpiresOnceAndCannotResumeOnLateReadback() {
        open(); current = null; comm!!.onCommunicationDeviceChanged(null)
        advance(LiveRouteRecovery.RECOVERY_MS - 1); assertEquals(0, losses)
        advance(1); assertEquals(1, losses)
        current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(1, losses); assertEquals(listOf(false), states); assertFalse(route.valid())
    }

    @Test fun noisyBroadcastDoesNotInterruptTheSpeaker() {
        open(); app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); advance(50)
        assertTrue(route.valid()); assertTrue(states.isEmpty()); assertEquals(0, losses)
        assertEquals(listOf(speaker), requests)
    }

    @Test fun removedPrivateHeadsetEndsImmediatelyAndCannotResumeOnReattachment() {
        val original = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        personal = original
        open()
        personal = null
        devices!!.onAudioDevicesRemoved(emptyArray())
        assertEquals(1, losses)
        assertFalse(route.valid())

        personal = original.copy(id = 71)
        devices!!.onAudioDevicesAdded(emptyArray())
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(1, losses)
        assertFalse(route.valid())
        assertTrue(states.isEmpty())
        assertTrue(requests.isEmpty())
        verify(exactly = 0) { audio.clearCommunicationDevice() }
    }

    @Test fun removalDuringThePrivateNoisyHoldEndsImmediately() {
        personal = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        open()
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(false), states)
        assertTrue(route.focusHold().paused())
        assertEquals(0, losses)

        personal = null
        devices!!.onAudioDevicesRemoved(emptyArray())
        assertEquals(1, losses)
        assertFalse(route.valid())
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(1, losses)
        assertEquals(listOf(false), states)
    }

    @Test fun noisyWithThePrivateOutputAlreadyGoneEndsImmediately() {
        personal = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        open()
        personal = null
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, losses)
        assertFalse(route.valid())
        assertTrue(states.isEmpty())
    }

    @Test fun privateHeadsetWithANewIdStillMatchesByTypeAndAddressWhileSelected() {
        val original = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        personal = original
        open()
        personal = original.copy(id = 71)
        devices!!.onAudioDevicesAdded(emptyArray())
        assertTrue(route.valid())
        assertEquals(0, losses)
        assertTrue(states.isEmpty())
        assertTrue(requests.isEmpty())
        verify(exactly = 0) { audio.clearCommunicationDevice() }
    }

    @Test fun anotherProfileOfTheSamePrivateHeadsetIsReadyWhenCommunicationReadbackMatches() {
        val original = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        personal = original; open()
        val sco = mockk<AudioDeviceInfo>()
        every { sco.id } returns 71
        current = sco
        personal = original.copy(id = sco.id, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        devices!!.onAudioDevicesAdded(arrayOf(sco))
        assertTrue(route.valid()); assertTrue(states.isEmpty()); assertEquals(0, losses)
        assertTrue(requests.isEmpty()); verify(exactly = 0) { audio.clearCommunicationDevice() }
    }

    @Test fun anotherProfileOfTheSamePrivateHeadsetWaitsForMatchingCommunicationReadback() {
        val original = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        personal = original; open()
        val sco = mockk<AudioDeviceInfo>()
        every { sco.id } returns 71
        personal = original.copy(id = sco.id, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        devices!!.onAudioDevicesAdded(arrayOf(sco))
        assertFalse(route.valid()); assertEquals(listOf(false), states); assertEquals(0, losses)
        assertTrue(route.focusHold().paused()); assertFalse(route.focusHold().held())
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        assertFalse(route.valid()); assertEquals(0, losses)
        current = sco
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        assertTrue(route.valid()); assertEquals(listOf(false, true), states); assertEquals(0, losses)
        assertTrue(requests.isEmpty()); verify(exactly = 0) { audio.clearCommunicationDevice() }
    }

    @Test fun appearance_phoneSpeakerKeepsItsRouteAndRecoversIfAndroidMovesToTheHeadset() {
        val headset = mockk<AudioDeviceInfo>()
        every { headset.id } returns 70
        every { headset.type } returns AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        every { headset.address } returns "01:23:45:67:89:AB"
        open()
        personal = AudioEndpoint(headset.id, headset.type, headset.address)
        every { audio.availableCommunicationDevices } returns listOf(headset, speaker)
        devices!!.onAudioDevicesAdded(arrayOf(headset))
        assertTrue(route.valid()); assertTrue(states.isEmpty()); assertEquals(listOf(speaker), requests)

        current = headset; comm!!.onCommunicationDeviceChanged(headset)
        assertEquals(listOf(false), states); assertFalse(route.valid()); assertTrue(route.focusHold().paused())
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1)
        assertEquals(listOf(speaker), requests)
        advance(1)
        assertEquals(listOf(speaker, speaker), requests)
        current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        assertEquals(listOf(false, true), states); assertTrue(route.valid()); assertEquals(0, losses)
    }

    @Test fun existingEnd_enablingHeadsetWithOneAlreadyAttachedEndsTheSpeakerRoute() {
        headsetEnabled = false
        personal = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "01:23:45:67:89:AB")
        open()
        headsetEnabled = true
        devices!!.onAudioDevicesAdded(emptyArray())
        assertEquals(1, losses); assertFalse(route.valid()); assertEquals(listOf(speaker), requests)
    }

    @Test fun appearance_phonePrivateRouteStaysReadyWhenPolicyPrefersAnotherHeadset() {
        personal = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        open()
        otherHeadset = AudioEndpoint(71, AudioDeviceInfo.TYPE_BLE_HEADSET, "01:23:45:67:89:CD")
        assertEquals(otherHeadset, app.headset.output())
        devices!!.onAudioDevicesAdded(emptyArray())
        assertTrue(route.valid()); assertTrue(route.focusHold().held()); assertTrue(states.isEmpty()); assertEquals(0, losses)
        assertTrue(requests.isEmpty())
    }

    @Test fun existingEnd_removingTheBoundPrivateHeadsetWithAnotherPresentEndsImmediately() {
        personal = AudioEndpoint(70, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "01:23:45:67:89:AB")
        open()
        otherHeadset = AudioEndpoint(71, AudioDeviceInfo.TYPE_BLE_HEADSET, "01:23:45:67:89:CD")
        devices!!.onAudioDevicesAdded(emptyArray())
        personal = null
        devices!!.onAudioDevicesRemoved(emptyArray())
        assertEquals(1, losses); assertFalse(route.valid()); assertFalse(route.focusHold().held())
        assertTrue(requests.isEmpty()); assertTrue(states.isEmpty())
    }
}
