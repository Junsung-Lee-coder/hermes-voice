package com.rumi.hermesvoice.watch

import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import com.rumi.hermesvoice.core.live.LiveRouteRecovery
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

/**
 * The real WatchNativeLiveRoute with platform communication-device readback and callbacks stubbed.
 * Robolectric's audio shadow records the focus request and its main looper drives route retries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchLiveRouteLossR36RoboTest {
    private lateinit var app: WatchApp
    private lateinit var audio: AudioManager
    private lateinit var speaker: AudioDeviceInfo
    private var current: AudioDeviceInfo? = null
    private var mode = AudioManager.MODE_NORMAL
    private val outputs = ArrayList<AudioDeviceInfo>()
    private var comm: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var devices: AudioDeviceCallback? = null
    private var cleared = 0
    private var losses = 0
    private val requests = ArrayList<AudioDeviceInfo>()
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun device(id: Int, type: Int, address: String = ""): AudioDeviceInfo {
        val d = mockk<AudioDeviceInfo>(relaxed = true); every { d.id } returns id; every { d.type } returns type
        every { d.address } returns address; every { d.isSink } returns true; every { d.isSource } returns false; return d
    }
    @Before fun setup() {
        app = RuntimeEnvironment.getApplication() as WatchApp
        audio = app.getSystemService(AudioManager::class.java); mockkObject(audio)
        speaker = device(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER); outputs += speaker; current = speaker
        every { audio.getDevices(any()) } answers { if (firstArg<Int>() == AudioManager.GET_DEVICES_OUTPUTS) outputs.toTypedArray() else emptyArray() }
        every { audio.availableCommunicationDevices } answers { outputs.filter { it.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } }
        every { audio.setCommunicationDevice(any()) } answers { requests += firstArg<AudioDeviceInfo>(); true }
        every { audio.communicationDevice } answers { current }
        every { audio.clearCommunicationDevice() } answers { cleared++; Unit }
        every { audio.addOnCommunicationDeviceChangedListener(any(), any()) } answers { comm = secondArg() }
        every { audio.removeOnCommunicationDeviceChangedListener(any()) } answers { comm = null }
        every { audio.registerAudioDeviceCallback(any(), any()) } answers { devices = firstArg() }
        every { audio.unregisterAudioDeviceCallback(any()) } answers { devices = null }
        every { audio.mode } answers { mode }; every { audio.mode = any() } answers { mode = firstArg(); Unit }
    }
    @After fun cleanup() { unmockkAll() }
    private fun route() = WatchNativeLiveRoute(app) { losses++ }
    private fun opened(): WatchNativeLiveRoute { val r = route(); assertTrue("admitted at open", r.open()); assertNull(r.refusal); return r }
    private fun focus(change: Int) { shadowOf(audio).lastAudioFocusRequest.listener.onAudioFocusChange(change); idle() }

    @Test fun RT01_anImmediatelyConvergedRouteSurvivesItsOwnQueuedCallbacks() {
        val r = opened()
        devices!!.onAudioDevicesAdded(outputs.toTypedArray()) // the registration-time delivery of every connected device
        comm!!.onCommunicationDeviceChanged(speaker); idle()  // routing applied for the requested device
        assertEquals(0, losses); assertTrue(r.valid()); assertEquals(AudioManager.MODE_IN_COMMUNICATION, mode)
    }

    @Test fun RT02_anAttachedScoRouteOpensPausedAndResumesOnLateConvergence() {
        val sco = buds()
        current = speaker
        val r = opened()
        val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        assertFalse(r.valid()); assertEquals(listOf(false), states)
        assertEquals(listOf(sco), requests); assertEquals(0, cleared)

        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1)
        comm!!.onCommunicationDeviceChanged(speaker)
        devices!!.onAudioDevicesAdded(outputs.toTypedArray())
        assertEquals(listOf(sco), requests); assertEquals(0, cleared)
        current = sco; comm!!.onCommunicationDeviceChanged(sco)
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertTrue(r.valid()); assertEquals(listOf(false, true), states)
        assertEquals(listOf(sco), requests); assertEquals(0, cleared); assertEquals(0, losses)
        r.close()
    }

    @Test fun RT02_anAttachedScoRouteThatNeverConvergesReportsOneLossAtTheBound() {
        val sco = buds()
        current = speaker
        val r = opened()
        val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        advance(LiveRouteRecovery.RECOVERY_MS - 1)
        assertEquals(0, losses); assertEquals(listOf(false), states)
        assertEquals(listOf(sco, sco, sco, sco), requests); assertEquals(3, cleared)
        advance(1)
        assertEquals(1, losses); assertFalse(r.valid())
        current = sco; comm!!.onCommunicationDeviceChanged(sco); advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(1, losses); assertEquals(listOf(false), states)
        r.close()
    }

    @Test fun RT02_closingWhileWaitingForScoCancelsRecoveryAndIgnoresLateConvergence() {
        val sco = buds()
        current = speaker
        val r = opened()
        val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        val late = comm!!; val lateDevices = devices!!
        r.close(); current = sco; late.onCommunicationDeviceChanged(sco); lateDevices.onAudioDevicesAdded(outputs.toTypedArray())
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertFalse(r.valid()); assertEquals(listOf(false), states); assertEquals(listOf(sco), requests)
        assertEquals(0, losses); assertEquals(AudioManager.MODE_NORMAL, mode); assertEquals(1, cleared)
    }

    @Test fun existingEnd_RT03_permanentFocusIsTerminalWhileTransientKindsHoldThenOfferOnlyTheSameRouteAGain() {
        val permanent = opened(); focus(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, losses); permanent.close()
        for (change in listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)) {
            val before = losses; val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
            focus(change); assertEquals("focus change $change is not terminal", before, losses); assertEquals(listOf(false), states)
            focus(AudioManager.AUDIOFOCUS_GAIN); assertEquals(listOf(false, true), states); assertTrue(r.valid()); r.close()
        }
    }

    @Test fun RT04_theCommunicationDeviceMovingAwayPausesAndReassertsTheSpeaker() {
        val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        current = device(9, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE); comm!!.onCommunicationDeviceChanged(current); idle()
        assertEquals(listOf(false), states); assertEquals(0, losses); assertFalse(r.valid())
        assertEquals(listOf(speaker, speaker), requests); assertEquals(1, cleared)
        r.close()
    }

    @Test fun appearance_RT05_watchSpeakerContinuesAndRecoversIfAndroidMovesToTheHeadset() {
        val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        val earbuds = device(7, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "01:23:45:67:89:AB")
        outputs += earbuds; devices!!.onAudioDevicesAdded(arrayOf(earbuds))
        assertTrue(r.valid()); assertTrue(states.isEmpty()); assertEquals(listOf(speaker), requests)

        current = earbuds; comm!!.onCommunicationDeviceChanged(earbuds)
        assertEquals(listOf(false), states); assertFalse(r.valid())
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1)
        assertEquals(listOf(speaker), requests); assertEquals(0, cleared)
        advance(1)
        assertEquals(listOf(speaker, speaker), requests); assertEquals(1, cleared)
        current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        assertEquals(listOf(false, true), states); assertTrue(r.valid()); assertEquals(0, losses)
        r.close()
    }

    @Test fun existingEnd_privateAudioStillRefusesWatchRouteAtOpen() {
        val settings = app.settings.value
        app.applySettings(settings.copy(privateAudio = true, revision = settings.revision + 1).toJson())
        assertTrue(app.settings.value.privateAudio)
        val r = route()
        assertFalse(r.open()); assertEquals(WatchLiveSetupStep.ROUTE_PRIVATE_SELECTED, r.refusal)
        assertTrue(requests.isEmpty()); assertEquals(0, losses)
    }

    @Test fun appearance_watchRouteStaysReadyWhenPrivateAudioFlipsMidCall() {
        val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        val settings = app.settings.value
        app.applySettings(settings.copy(privateAudio = true, revision = settings.revision + 1).toJson())
        assertTrue(app.settings.value.privateAudio)
        comm!!.onCommunicationDeviceChanged(speaker)
        assertTrue(r.valid()); assertEquals(0, losses); assertTrue(states.isEmpty())
        assertEquals(listOf(speaker), requests); assertEquals(0, cleared)
        r.close()
    }

    @Test fun RT06_becomingNoisyOnTheSpeakerIsIgnored() {
        val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); idle()
        assertEquals(0, losses); assertTrue(r.valid()); assertTrue(states.isEmpty())
        r.close()
    }

    @Test fun RT06_becomingNoisyPausesAReadyHeadsetForTheFullConvergenceWait() {
        val sco = buds(); val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(false), states); assertFalse(r.valid()); assertEquals(0, losses)
        assertEquals(listOf(sco), requests); assertEquals(0, cleared)

        comm!!.onCommunicationDeviceChanged(sco)
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1)
        assertEquals(listOf(false), states); assertFalse(r.valid())
        advance(1)
        assertEquals(listOf(false, true), states); assertTrue(r.valid()); assertEquals(0, losses)
        assertEquals(listOf(sco), requests); assertEquals(0, cleared)
        r.close()
    }

    @Test fun RT06_removalAfterNoisyEndsOnceAtTheBoundFromNoisy() {
        val sco = buds(); val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        advance(1_000)
        outputs.remove(sco); current = speaker; devices!!.onAudioDevicesRemoved(arrayOf(sco))
        advance(1_000)
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()
        advance(LiveRouteRecovery.RECOVERY_MS - 2_001)
        assertEquals(listOf(false), states); assertFalse(r.valid()); assertEquals(0, losses)
        assertEquals(listOf(sco), requests); assertEquals(0, cleared)
        advance(1)
        assertEquals(1, losses)
        comm!!.onCommunicationDeviceChanged(speaker); advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(listOf(false), states); assertEquals(1, losses)
        r.close()
    }

    @Test fun RT07_aDeviceCallbackThatLeavesTheRouteValidIsNoLoss() {
        opened(); devices!!.onAudioDevicesRemoved(arrayOf(device(11, AudioDeviceInfo.TYPE_USB_DEVICE))); comm!!.onCommunicationDeviceChanged(speaker); idle()
        assertEquals(0, losses)
    }

    @Test fun RT08_afterCloseNoLateCallbackIsALossAndTheRouteIsReleased() {
        val r = opened(); val listener = shadowOf(audio).lastAudioFocusRequest.listener; val late = comm!!; val lateDevices = devices!!
        r.close()
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS); current = null; late.onCommunicationDeviceChanged(null)
        lateDevices.onAudioDevicesRemoved(arrayOf(speaker)); app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); idle()
        assertEquals(0, losses); assertEquals(AudioManager.MODE_NORMAL, mode); assertEquals(1, cleared); assertFalse(r.valid())
    }

    private fun buds() = device(27, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "01:23:45:67:89:AB").also {
        outputs += it; current = it
    }

    @Test fun a2dpListedBeforeScoUsesTheSameEarbudsAndReorderingStaysValid() {
        val sco = buds()
        val a2dp = device(28, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, sco.address)
        outputs.add(0, a2dp)
        val r = opened()
        assertEquals(listOf(sco), requests)
        outputs.reverse(); devices!!.onAudioDevicesAdded(outputs.toTypedArray()); comm!!.onCommunicationDeviceChanged(sco)
        idle(); assertTrue(r.valid()); assertEquals(0, losses); assertEquals(0, cleared)
        r.close()
    }

    @Test fun restoredCommunicationRouteResumesAfterOnePause() {
        val sco = buds(); val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        assertEquals(listOf(sco), requests)
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS); assertEquals(listOf(false), states); assertEquals(listOf(sco, sco), requests)
        current = sco; comm!!.onCommunicationDeviceChanged(sco)
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(listOf(false, true), states); assertTrue(r.valid()); assertEquals(0, losses)
        r.close()
    }

    @Test fun routeRecoveryAndTransientFocusMustBothClearBeforeResume() {
        val sco = buds(); val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        current = sco; comm!!.onCommunicationDeviceChanged(sco)
        assertEquals(listOf(false), states)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf(false, true), states); assertEquals(0, losses)
        r.close()
    }

    @Test fun churnBeyondTheBoundReportsOneLoss() {
        buds(); val r = opened(); current = speaker; comm!!.onCommunicationDeviceChanged(speaker)
        advance(LiveRouteRecovery.RECOVERY_MS - 1); assertEquals(0, losses)
        advance(1); assertEquals(1, losses)
        comm!!.onCommunicationDeviceChanged(speaker); advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(1, losses); assertFalse(r.valid()); r.close()
    }

    @Test fun removalThenSameAddressReattachmentAfterThreeSecondsReassertsImmediately() {
        val sco = buds(); val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        outputs.remove(sco); current = speaker; devices!!.onAudioDevicesRemoved(arrayOf(sco))
        advance(LiveRouteRecovery.CONVERGENCE_WAIT_MS + 1_000)
        assertEquals(listOf(false), states); assertEquals(listOf(sco), requests)
        val replacement = device(29, sco.type, sco.address)
        outputs += replacement; devices!!.onAudioDevicesAdded(arrayOf(replacement))
        assertEquals(listOf(sco, replacement), requests); assertEquals(1, cleared)
        current = replacement; comm!!.onCommunicationDeviceChanged(replacement)
        assertEquals(listOf(false, true), states); assertEquals(0, losses); assertTrue(r.valid()); r.close()
    }

    @Test fun appearance_watchHeadsetStaysOnTheChosenDeviceWithAnotherHeadsetPresent() {
        val sco = buds(); val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        val other = device(30, sco.type, "01:23:45:67:89:CD")
        outputs.add(0, other); devices!!.onAudioDevicesAdded(arrayOf(other))
        assertTrue(r.valid()); assertEquals(0, losses); assertTrue(states.isEmpty()); assertEquals(listOf(sco), requests)
        r.close()
    }

    @Test fun existingEnd_aDifferentHeadsetCannotReplaceTheRemovedHeadsetAndLossIsBounded() {
        val sco = buds(); val r = opened(); val states = ArrayList<Boolean>(); r.observeFocus { states += it }
        val other = device(30, sco.type, "01:23:45:67:89:CD")
        outputs += other; devices!!.onAudioDevicesAdded(arrayOf(other))
        outputs.remove(sco); current = other
        devices!!.onAudioDevicesRemoved(arrayOf(sco))
        assertEquals(listOf(false), states); assertFalse(r.valid())
        advance(LiveRouteRecovery.RECOVERY_MS - 1)
        assertEquals(0, losses); assertEquals(listOf(sco), requests)
        advance(1)
        assertEquals(1, losses)
        comm!!.onCommunicationDeviceChanged(other)
        advance(LiveRouteRecovery.RECOVERY_MS)
        assertEquals(1, losses); assertEquals(listOf(sco), requests); assertFalse(r.valid()); assertEquals(listOf(false), states)
        r.close()
    }
}
