package com.rumi.hermesvoice.phone

import android.Manifest
import android.media.*
import com.rumi.hermesvoice.core.VoiceOrigin
import io.mockk.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * R144 tests-only successor contract. The unchanged R56 fixture supplies the real Phone controller,
 * LiveAudioRoute, PhoneDeviceLiveTransport, LiveCaptureInput, WebRTC adapter and PhonePrivateLivePcm.
 * As in R85, reflection accesses only that existing test fixture's private leaves, not production
 * state. Android audio, focus arbitration and the provider/HTTP peer are synthetic; no real call.
 *
 * A01/A02/B01/B02 are expected behavioral RED on v44, NOT_RUN until parent native admission.
 * C01-C04 and the separately selected existing safety nodes are preservation controls. In v44 a
 * transient loss can already end media before C02/C03 revoke it; their PASS would not prove pause.
 * Old R29/V26/R56 tests asserting catalogue/transient teardown remain untouched, not reclassified.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneLiveContinuityR144RoboTest {
    private lateinit var r56: LiveFocusOwnershipR56RoboTest
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val catalogueReads = AtomicInteger()

    @Suppress("UNCHECKED_CAST")
    private fun <T> fixture(name: String): T = r56.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(r56) as T
    private val w: WatchPhoneRelayDefaultRoboTest get() = fixture("w")
    private val arbiter: R56FocusArbiter get() = fixture("arbiter")
    private val record: AudioRecord get() = fixture("record")
    private val track: AudioTrack get() = fixture("track")
    private val audio: AudioManager get() = fixture("audio")
    private fun existing(name: String) { r56.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(r56) }
    private fun frame() = existing("frame")
    private fun factories() = (w.javaClass.getDeclaredField("factories").apply { isAccessible = true }.get(w) as AtomicInteger).get()
    private fun played() = fixture<AtomicInteger>("played").get()

    @Before fun setup() { r56 = LiveFocusOwnershipR56RoboTest(); r56.setup() }
    @After fun cleanup() {
        // Always unblock our own fake HTTP worker, including when the intended RED assertion fails.
        release.countDown()
        w.fake.sessionsReadHook = null
        w.fake.failListFromOffset = -1
        r56.cleanup()
    }

    /** Reuse LiveDeviceInputRoboTest's nonzero recorder and actual pinned external ADM callback. */
    private fun nonzeroCapture(): AtomicInteger {
        val reads = AtomicInteger()
        val input = fixture<ByteArray>("pcm")
        every { record.read(any<ByteArray>(), any(), any(), any()) } answers {
            reads.incrementAndGet()
            val bytes = firstArg<ByteArray>(); val offset = secondArg<Int>(); val count = thirdArg<Int>()
            for (i in 0 until count) bytes[offset + i] = input[i % input.size]
            count
        }
        return reads
    }
    private fun inputFrame(): ByteArray {
        val callback = w.javaClass.getDeclaredField("inputCallback").apply { isAccessible = true }.get(w) as? JavaAudioDeviceModule.AudioBufferCallback
        check(callback != null) { "R144 fixture: real external ADM callback was not installed" }
        val rate = w.javaClass.getDeclaredField("inputRate").apply { isAccessible = true }.getInt(w)
        check(rate == 48000) { "R144 fixture: Phone headset input must be 48 kHz" }
        val buffer = ByteBuffer.allocateDirect(960)
        callback.onBuffer(buffer, AudioFormat.ENCODING_PCM_16BIT, 1, rate, 0, 0)
        return ByteArray(buffer.capacity()).also { buffer.duplicate().apply { clear(); get(it) } }
    }
    private fun phone(catalogueHeld: Boolean = false) {
        existing("phoneCall") // public app.live.start(), not an internal media-start shortcut
        check(w.await { w.app.live.state.value.listening }) { "R144 fixture: verified Phone capture never began listening" }
        if (catalogueHeld) {
            check(w.await { entered.count == 0L }) { "R144 fixture: second catalogue page was not held" }
            check(catalogueReads.get() == 2) { "R144 fixture: one page must have arrived before the held second page" }
        } else check(w.await { w.app.live.state.value.ready }) { "R144 fixture: complete catalogue never arrived" }
        frame()
        check(played() == 1 && inputFrame().any { it != 0.toByte() }) { "R144 fixture: started media needs both real PCM consumers" }
    }
    private fun noSubmissionOrFallback() {
        assertTrue("no backend destination submission", w.fake.prompts.isEmpty())
        assertEquals("no legacy synthesized speech request", 0, w.fake.speakRequests.get())
        assertEquals("one provider peer only", 1, factories())
        verify(exactly = 0) { audio.isSpeakerphoneOn = true }
    }
    private fun noCatalogueAuthority() {
        val live = w.app.live
        assertFalse("media start is not catalogue authority", live.state.value.ready)
        assertTrue("no partial/stale conversation choices", live.state.value.choices.isEmpty())
        val target = w.app.wiring().core.sessions.registry.all().single { it.alias == "phone-alpha" }.storedSessionId
        live.bindSession(target)
        w.settle()
        assertNull("even the locally registered destination cannot bind without the complete list", live.state.value.boundSessionId)
        noSubmissionOrFallback()
    }
    private fun holdSecondCataloguePage() {
        // The real scan has received a page containing the app's new Alpha, not merely an empty list.
        for (i in 1..120) w.fake.addForeignRow("r144-noise-$i", "cron")
        w.fake.sessionsReadHook = { label ->
            if (label == "list:created" && catalogueReads.incrementAndGet() == 2) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "R144 fixture: catalogue latch not released" }
            }
        }
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(liveIdleSeconds = 60))
    }

    @Test fun A01_startedPcmSurvivesTheHeldCatalogueDeadlineWithoutPartialAuthorityOrRetry() {
        nonzeroCapture(); holdSecondCataloguePage(); phone(catalogueHeld = true)
        val call = w.app.live.callIdentity()
        val hold = w.app.live.callFocus(call)
        check(hold?.held() == true) { "R144 fixture: the call must own its route focus" }
        noCatalogueAuthority()
        // Decoded frames renew idle while the catalogue remains held for the 240 s setup budget.
        repeat(7) { w.idle(30_000); frame() }
        assertFalse(w.app.live.state.value.catalogueUnavailable)
        check(w.app.live.active) { "R144 fixture: media ended before the catalogue deadline" }
        w.idle(30_000); w.settle()
        assertTrue("R144 A01: a catalogue deadline alone must not end already-started PCM", w.app.live.active)
        assertEquals(call, w.app.live.callIdentity()); assertSame(hold, w.app.live.callFocus(call))
        noCatalogueAuthority()
        assertTrue("the bounded catalogue failure is honestly visible", w.app.live.state.value.status.contains("catalog", ignoreCase = true))
        val before = played(); frame()
        assertEquals("the same call still plays", before + 1, played())
        assertTrue("the same call still captures", inputFrame().any { it != 0.toByte() })
        release.countDown(); w.settle(); w.idle(1_000); w.settle()
        assertTrue(w.app.live.active)
        noCatalogueAuthority() // a late result of the expired scan cannot silently confer authority
        assertEquals("no catalogue retry loop", 2, catalogueReads.get())
    }

    @Test fun A02_aLateCatalogue503DoesNotSilenceAnAlreadyStartedPcmConversation() {
        nonzeroCapture(); holdSecondCataloguePage(); phone(catalogueHeld = true)
        val call = w.app.live.callIdentity()
        noCatalogueAuthority()
        w.fake.failListFromOffset = 100
        release.countDown()
        check(w.await { w.app.live.state.value.status.contains("catalog", ignoreCase = true) }) {
            "R144 fixture: the late catalogue refusal was not surfaced"
        }
        assertTrue("R144 A02: a late catalogue failure alone must not end started PCM", w.app.live.active)
        assertEquals(call, w.app.live.callIdentity())
        noCatalogueAuthority()
        val before = played(); frame()
        assertEquals(before + 1, played())
        assertTrue(inputFrame().any { it != 0.toByte() })
        w.idle(1_000); w.settle()
        assertEquals("no automatic catalogue retry", 2, catalogueReads.get())
        noSubmissionOrFallback()
    }

    private fun transientThenGain(gain: Int, rawLoss: Int, node: String) {
        val reads = nonzeroCapture(); phone()
        val live = w.app.live
        val call = live.callIdentity()
        val scope = w.app.bodyScope()
        val hold = checkNotNull(live.callFocus(call)) { "R144 fixture: initial route has no focus loan" }
        check(hold.held()) { "R144 fixture: initial focus is not held" }
        // Observe quieting AFTER initial playback: initial zero-level route probing cannot satisfy it.
        val quieted = AtomicInteger()
        every { track.pause() } answers { quieted.incrementAndGet(); Unit }
        every { track.setVolume(any()) } answers { if (firstArg<Float>() == 0f) quieted.incrementAndGet(); 0 }
        val other = arbiter.foreign(gain); w.settle()
        check(arbiter.changes("route") == listOf("change route $rawLoss")) { "R144 fixture: wrong platform loss was delivered" }
        assertTrue("R144 $node: transient $rawLoss must pause, not end, the existing call", live.active)
        assertEquals(call, live.callIdentity()); assertFalse("focus is not ignored", hold.held())
        assertTrue("queued private output was paused or muted", quieted.get() > 0)
        assertFalse("capture truthfully pauses", live.state.value.inputActive)
        val beforeReads = reads.get(); val beforePlayed = played()
        repeat(3) {
            assertTrue("no PCM capture while focus is absent", inputFrame().all { it == 0.toByte() })
            frame() // real decoded-output path: safe gating must also prevent PCM refusal escalation
        }
        assertEquals("no AudioRecord reads during interruption", beforeReads, reads.get())
        assertEquals("no decoded output during interruption", beforePlayed, played())
        assertTrue("a held-focus write must not escalate to terminal PCM refusal", live.active)
        arbiter.abandon(other); w.settle()
        assertArrayEquals(ByteArray(960), inputFrame())
        assertTrue("the same authorized call resumes capture after gain", w.await { live.active && live.state.value.inputActive && hold.held() })
        assertEquals(call, live.callIdentity()); assertEquals(scope, w.app.bodyScope())
        assertSame("the same route's focus loan", hold, live.callFocus(call))
        assertTrue("capture resumes through the original ADM callback", inputFrame().any { it != 0.toByte() })
        val resumed = played(); frame()
        assertEquals("one decoded frame, one resumed playback", resumed + 1, played())
        assertEquals(listOf("change route $rawLoss", "change route 1"), arbiter.changes("route"))
        assertEquals("no second focus owner or re-request", listOf("request route 2 granted", "request foreign $gain granted"), arbiter.requests())
        verify(atLeast = 1) { track.setPreferredDevice(match { it.id == fixture<AudioDeviceInfo>("comm").id }) }
        assertEquals(VoiceOrigin.PHONE, live.state.value.origin)
        noSubmissionOrFallback()
    }
    @Test fun B01_transientMinus2PausesBothPcmDirectionsThenResumesTheSameCallAndRoute() =
        transientThenGain(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, "B01")
    @Test fun B02_canDuckMinus3PausesBothPcmDirectionsThenResumesTheSameCallAndRoute() =
        transientThenGain(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, "B02")

    @Test fun C01_unstartedMediaStillEndsAtTheTransportDeadlineAndLateSdpCannotReviveIt() {
        val reads = nonzeroCapture()
        val original = w.fake.server.dispatcher
        w.fake.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/audio/voice-live/session") {
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS)) { "R144 fixture: SDP latch not released" }
                }
                return original.dispatch(request)
            }
        }
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(phoneLiveEnabled = true, liveIdleSeconds = 60))
        w.conversation("phone-alpha"); assertTrue(w.app.live.start())
        check(w.await { entered.count == 0L }) { "R144 fixture: the real provider SDP request was not held" }
        check(!w.app.live.state.value.started && factories() == 1) { "R144 fixture: SDP hold must precede media start" }
        w.idle(179_000); assertTrue(w.app.live.active)
        w.idle(1_000); w.settle()
        assertFalse("unstarted media still has a finite setup deadline", w.app.live.active)
        assertTrue(w.app.live.state.value.endFailed)
        assertEquals(0, played())
        release.countDown(); w.settle(); w.idle(1_000); w.settle()
        val beforeReads = reads.get()
        assertTrue("late SDP cannot restart capture", inputFrame().all { it == 0.toByte() })
        assertEquals(beforeReads, reads.get()); assertFalse(w.app.live.active)
        assertFalse(w.app.phoneMic.occupied)
        assertEquals("no route retry", 1, arbiter.requests().count { it.startsWith("request route ") })
        noSubmissionOrFallback()
    }

    @Test fun C02_stopDuringTransientLossFencesLateGainAndBothOldPcmCallbacks() {
        val reads = nonzeroCapture(); phone()
        val call = w.app.live.callIdentity()
        val listener = arbiter.lastListener("route")!!
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.settle()
        w.app.live.end() // explicit Stop revokes, unlike hang-up/idle continuity
        w.settle(); listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        val beforeReads = reads.get(); val beforePlayed = played()
        assertFalse(w.app.live.active); assertFalse(w.app.phoneMic.occupied)
        assertNull(w.app.live.callFocus(call))
        assertTrue(inputFrame().all { it == 0.toByte() }); frame()
        assertEquals(beforeReads, reads.get()); assertEquals(beforePlayed, played())
        assertEquals("never a second route owner", 1, arbiter.requests().count { it.startsWith("request route ") })
        noSubmissionOrFallback()
    }

    @Test fun C03_permissionRevokedDuringInterruptionCannotBeResumedByGain() {
        val reads = nonzeroCapture(); phone()
        val listener = arbiter.lastListener("route")!!
        val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK); w.settle()
        shadowOf(w.app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        arbiter.abandon(other); listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertTrue("revocation remains terminal", w.await { !w.app.live.active })
        val beforeReads = reads.get(); val beforePlayed = played()
        assertTrue(inputFrame().all { it == 0.toByte() }); frame()
        assertEquals(beforeReads, reads.get()); assertEquals(beforePlayed, played())
        assertFalse(w.app.phoneMic.occupied)
        noSubmissionOrFallback()
    }

    @Test fun C04_permanentMinus1StillEndsAndALateGainCannotRevivePrivatePcm() {
        val reads = nonzeroCapture(); phone()
        val listener = arbiter.lastListener("route")!!
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertTrue("permanent focus loss remains terminal", w.await { !w.app.live.active })
        assertTrue(w.app.live.state.value.endFailed)
        assertEquals(listOf("change route -1"), arbiter.changes("route"))
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        val beforeReads = reads.get(); val beforePlayed = played()
        assertTrue(inputFrame().all { it == 0.toByte() }); frame()
        assertEquals(beforeReads, reads.get()); assertEquals(beforePlayed, played())
        assertFalse(w.app.live.active)
        assertEquals(listOf("abandon route"), arbiter.abandons())
        noSubmissionOrFallback()
    }
}
