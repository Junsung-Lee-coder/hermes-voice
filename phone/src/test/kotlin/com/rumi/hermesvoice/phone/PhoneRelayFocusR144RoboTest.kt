package com.rumi.hermesvoice.phone

import android.content.Intent
import android.media.*
import android.os.Looper
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.core.live.LiveRouteRecovery
import com.rumi.hermesvoice.phone.live.PhoneMediaFailure
import com.rumi.hermesvoice.phone.live.PhonePrivateLivePcm
import io.mockk.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** The sibling real PCM consumer when a Watch relay, unlike Phone device media, has no
 * route-focus lender. R56's existing R10/R11 OS/focus fixture, not a substitute implementation.
 * Its current/selected closures model the exact authority supplied by WatchLiveTransport.
 * Android audio is synthetic, not physical private-headset playback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneRelayFocusR144RoboTest {
    private lateinit var f: LiveFocusOwnershipR56RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(name: String): T = f.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(f) as T
    private val w: WatchPhoneRelayDefaultRoboTest get() = field("w")
    private val arbiter: R56FocusArbiter get() = field("arbiter")
    private val track: AudioTrack get() = field("track")
    private var authorized = true; private var selected = true
    private val lost = AtomicInteger(); private val quiet = AtomicInteger()
    private val failures = mutableListOf<String>()
    private var output: PhonePrivateLivePcm? = null
    @Before fun setup() { f = LiveFocusOwnershipR56RoboTest(); f.setup() }
    @After fun cleanup() { output?.close(); f.cleanup() }
    private fun frame(n: Long) = LivePcmFrame(n, 48000, 1, field("pcm"))
    private fun opened(): PhonePrivateLivePcm {
        val comm: AudioDeviceInfo = field("comm")
        val p = PhonePrivateLivePcm(w.app, comm.id, { authorized }, { lost.incrementAndGet() },
            selectedPolicy = { selected }, failure = PhoneMediaFailure { failures += it })
        output = p
        check(p.write(frame(1)) && field<AtomicInteger>("played").get() == 1) { "fixture: no initial owned-focus private PCM" }
        every { track.pause() } answers { quiet.incrementAndGet(); Unit }
        every { track.setVolume(any()) } answers { if (firstArg<Float>() == 0f) quiet.incrementAndGet(); 0 }
        return p
    }
    private fun transient(gain: Int) {
        val p = opened(); val other = arbiter.foreign(gain); w.settle()
        assertEquals("R144 relay: temporary owned-output focus loss must not revoke the same private PCM", 0, lost.get())
        assertTrue("already queued output quieted", quiet.get() > 0)
        val before = field<AtomicInteger>("played").get()
        assertTrue("paused frame is safely discarded, not escalated by the relay consumer", p.write(frame(2)))
        assertEquals(before, field<AtomicInteger>("played").get())
        arbiter.abandon(other); w.settle(); assertTrue(p.write(frame(3)))
        assertEquals(before + 1, field<AtomicInteger>("played").get()); assertEquals(0, lost.get())
        assertEquals(1, field<AtomicInteger>("builds").get())
        assertEquals(listOf("request output 2 granted", "request foreign $gain granted"), arbiter.requests())
        verify(exactly = 0) { field<AudioManager>("audio").isSpeakerphoneOn = true }
    }
    @Test fun P01_ownedPrivateRelayMinus2PausesThenResumesTheSameFocusAndPcm() = transient(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
    @Test fun P02_ownedPrivateRelayMinus3PausesThenResumesTheSameFocusAndPcm() = transient(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
    @Test fun C01_revokedAuthorityBeforeGainCannotResumeOrAcquireAnotherPrivateOutput() {
        val p = opened(); val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.settle()
        authorized = false; arbiter.abandon(other); w.settle()
        val before = field<AtomicInteger>("played").get()
        assertFalse(p.write(frame(2))); w.settle()
        assertEquals(before, field<AtomicInteger>("played").get()); assertEquals(1, lost.get())
        assertEquals(1, field<AtomicInteger>("builds").get())
    }
    @Test fun C02_aFormatChangeIsStillTerminalEvenWhileOwnedOutputIsPaused() {
        // Post-implementation preservation supplement, not a retroactive pre-edit RED.
        val p = opened(); arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.settle()
        assertEquals(0, lost.get())
        assertFalse(p.write(LivePcmFrame(2, 16000, 1, field("pcm")))); w.settle()
        assertEquals(1, lost.get()); assertEquals(1, field<AtomicInteger>("played").get())
    }

    private fun dispatchPending() = shadowOf(Looper.getMainLooper()).idle()

    private fun noisy() {
        w.app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        dispatchPending()
    }

    private fun assertRefused(reason: PhoneMediaFailure.Reason) {
        assertEquals(listOf("stage=PHONE_MEDIA reason=$reason"), failures)
        assertEquals(1, lost.get())
        assertEquals(1, field<AtomicInteger>("played").get())
        assertEquals(1, field<AtomicInteger>("releases").get())
    }

    @Test fun existingEnd_noisyHoldRefusesAnUnreportedRouteMismatchAtTheCheck() {
        val p = opened()
        noisy()
        every { track.routedDevice } returns field<AudioDeviceInfo>("speaker")
        w.idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1)
        assertTrue(p.write(frame(2)))
        assertEquals(0, lost.get())
        w.idle(1)
        assertRefused(PhoneMediaFailure.Reason.OUTPUT_NOISY)
    }

    @Test fun existingEnd_noisyHoldRefusesAStalePolicyAtTheCheck() {
        opened()
        noisy()
        selected = false
        w.idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1)
        assertEquals(0, lost.get())
        w.idle(1)
        assertRefused(PhoneMediaFailure.Reason.OUTPUT_NOISY)
    }

    @Test fun existingEnd_noisyHoldChecksEnumerationEvenWithStaleRouteReadback() {
        opened()
        noisy()
        val audio = field<AudioManager>("audio")
        every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } returns arrayOf(field<AudioDeviceInfo>("speaker"))
        w.idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        assertRefused(PhoneMediaFailure.Reason.OUTPUT_NOISY)
    }

    @Test fun existingEnd_repeatedNoisyBroadcastsCannotExtendTheHoldPastTheFirstDeadline() {
        val p = opened()
        noisy()
        val repeatAfter = LiveRouteRecovery.CONVERGENCE_WAIT_MS - 500
        var elapsed = 0L
        var sequence = 1L
        while (elapsed + repeatAfter < LiveRouteRecovery.RECOVERY_MS) {
            w.idle(repeatAfter)
            elapsed += repeatAfter
            noisy()
            assertTrue(p.write(frame(++sequence)))
        }
        w.idle(LiveRouteRecovery.RECOVERY_MS - elapsed - 1)
        assertTrue(p.write(frame(++sequence)))
        assertEquals(1, field<AtomicInteger>("played").get())
        assertEquals(0, lost.get())
        w.idle(1)
        assertRefused(PhoneMediaFailure.Reason.OUTPUT_NOISY)
        noisy()
        assertEquals(1, lost.get())
        assertFalse(p.write(frame(++sequence)))
    }

    @Test fun appearance_noisyAndTransientFocusHoldsClearIndependentlyInEitherOrder() {
        val p = opened()
        val gain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        val first = arbiter.foreign(gain)
        dispatchPending()
        noisy()
        arbiter.abandon(first)
        dispatchPending()
        assertTrue(p.write(frame(2)))
        assertEquals(1, field<AtomicInteger>("played").get())
        w.idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        assertTrue(p.write(frame(3)))
        assertEquals(2, field<AtomicInteger>("played").get())

        noisy()
        val second = arbiter.foreign(gain)
        dispatchPending()
        w.idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        assertTrue(p.write(frame(4)))
        assertEquals(2, field<AtomicInteger>("played").get())
        arbiter.abandon(second)
        dispatchPending()
        assertTrue(p.write(frame(5)))
        assertEquals(3, field<AtomicInteger>("played").get())
        assertEquals(1, field<AtomicInteger>("builds").get())
        assertEquals(0, lost.get())
    }

    @Test fun existingEnd_routingCallbackStillRefusesImmediatelyDuringTheNoisyHold() {
        opened()
        noisy()
        every { track.routedDevice } returns field<AudioDeviceInfo>("speaker")
        field<AudioRouting.OnRoutingChangedListener>("routing").onRoutingChanged(track)
        dispatchPending()
        assertRefused(PhoneMediaFailure.Reason.OUTPUT_ROUTING)
    }

    @Test fun existingEnd_focusLossStillRefusesImmediatelyDuringTheNoisyHold() {
        opened()
        noisy()
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN)
        dispatchPending()
        assertRefused(PhoneMediaFailure.Reason.OUTPUT_REFUSED)
    }

    @Test fun existingEnd_noisyHoldCannotReviveAClosedOutput() {
        val p = opened()
        noisy()
        p.close()
        w.idle(LiveRouteRecovery.RECOVERY_MS)
        assertFalse(p.write(frame(2)))
        assertTrue(failures.isEmpty())
        assertEquals(0, lost.get())
        assertEquals(1, field<AtomicInteger>("played").get())
        assertEquals(1, field<AtomicInteger>("releases").get())
    }
}
