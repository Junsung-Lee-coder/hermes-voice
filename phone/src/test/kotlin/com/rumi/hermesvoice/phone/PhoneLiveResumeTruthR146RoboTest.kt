package com.rumi.hermesvoice.phone

import android.Manifest
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.rumi.hermesvoice.phone.live.LiveMediaCounters
import com.rumi.hermesvoice.phone.live.LiveTransport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * R146 F2/F3/F5/F6 on the exact real controller / LiveAudioRoute / PhoneDeviceLiveTransport / LiveCaptureInput / WebRTC adapter /
 * PhonePrivateLivePcm fixture of the frozen Phase-A witness (PhoneLiveContinuityR144RoboTest over R56). As there, reflection reads
 * only that existing test fixture's leaves, never production state. [Recorder] wraps the controller's existing transportFactory
 * product and forwards EVERY member to it explicitly, recording only what the controller handed to the provider send path.
 * Android audio, focus arbitration and the provider/HTTP peer are synthetic: no real call, audibility or provider evidence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneLiveResumeTruthR146RoboTest {
    private class Setup(message: String) : IllegalStateException(message)
    private lateinit var f: PhoneLiveContinuityR144RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private fun set(owner: Any, name: String, value: Any?) { owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value) }
    private val r56: LiveFocusOwnershipR56RoboTest get() = field(f, "r56")
    private val w: WatchPhoneRelayDefaultRoboTest get() = field(r56, "w")
    private val arbiter: R56FocusArbiter get() = field(r56, "arbiter")
    private fun call(name: String): Any? = f.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(f)
    private fun phone(held: Boolean = false) { call("nonzeroCapture"); f.javaClass.getDeclaredMethod("phone", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(f, held) }
    private fun input() = call("inputFrame") as ByteArray
    private val live get() = w.app.live
    private fun status() = live.state.value.status
    private val sends = CopyOnWriteArrayList<String>()

    private class Recorder(private val inner: LiveTransport, private val sends: MutableList<String>) : LiveTransport {
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) = inner.connect(history, event)
        override fun send(json: String): Boolean { val ok = inner.send(json); sends += json; return ok }
        override fun mute(muted: Boolean) = inner.mute(muted)
        override fun silence() = inner.silence()
        override fun output(enabled: Boolean) = inner.output(enabled)
        override fun focusPaused(paused: Boolean) = inner.focusPaused(paused)
        override fun observeActivity(listener: (Boolean) -> Unit) = inner.observeActivity(listener)
        override fun observeMicrophone(listener: (Boolean) -> Unit) = inner.observeMicrophone(listener)
        override suspend fun counters(): LiveMediaCounters? = inner.counters()
        override fun outputReady(): Boolean = inner.outputReady()
        override fun dropMicrophone() = inner.dropMicrophone()
        override fun close() = inner.close()
    }
    @Before fun setup() {
        f = PhoneLiveContinuityR144RoboTest(); f.setup()
        val original = live.transportFactory
        live.transportFactory = { wiring -> Recorder(original(wiring), sends) }
    }
    @After fun cleanup() { f.cleanup() }

    private fun pause(): AudioFocusRequest {
        val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.settle()
        if (!live.active || !live.state.value.focusPaused) throw Setup("the transient loss did not pause the call")
        return other
    }
    private fun resume(other: AudioFocusRequest) {
        arbiter.abandon(other); w.settle()
        if (!live.active || live.state.value.focusPaused) throw Setup("the matching gain did not resume the same call: ${status()}")
    }
    private fun provider(j: JSONObject) {
        field<DataChannel.Observer>(w, "eventObserver").onMessage(DataChannel.Buffer(ByteBuffer.wrap(j.toString().toByteArray()), false)); w.settle()
    }
    private fun words(text: String, event: String) = provider(JSONObject().put("type", "session.input_transcript.delta").put("delta", text).put("start_ms", 0).put("end_ms", 100).put("event_id", event))
    private fun delegation(id: String) = provider(JSONObject().put("type", "session.delegation.created").put("offset_ms", 101)
        .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")))
    private fun alpha() = w.app.wiring().core.sessions.registry.all().single { it.alias == "phone-alpha" }.storedSessionId

    // ── F2: truthful visible state after a resume with no microphone callback ─────────────────────────────────────────

    @Test fun F2_01_aCallMutedDuringTheInterruptionResumesToItsMutedStatusNotInterrupted() {
        phone(); val other = pause()
        live.setMuted(true); resume(other)
        assertNotEquals("R146 F2: a resumed user-muted call must not keep claiming its audio is interrupted", INTERRUPTED, status())
        assertTrue(status(), status().contains("muted", ignoreCase = true))
        assertTrue(live.state.value.muted); assertFalse(live.state.value.inputActive)
        assertTrue("muted: no capture after the gain", input().all { it == 0.toByte() })
        call("noSubmissionOrFallback")
    }
    @Test fun F2_02_theCatalogueUnavailableNoticeIsRestoredAfterAResumeWithNoMicrophoneCallback() {
        call("holdSecondCataloguePage"); phone(true)
        w.fake.failListFromOffset = 100; field<CountDownLatch>(f, "release").countDown()
        if (!w.await { live.state.value.catalogueUnavailable }) throw Setup("the catalogue did not become unavailable")
        live.setMuted(true); w.settle()
        val before = status()
        if (!before.contains("catalogue unavailable", ignoreCase = true)) throw Setup("the unavailable notice is not shown: $before")
        resume(pause())
        assertEquals("R146 F2: the resumed call states its still-true catalogue notice", before, status())
        assertTrue(live.state.value.catalogueUnavailable); call("noCatalogueAuthority")
    }
    @Test fun F2_03_aListenOnlyLateReplyResumesToItsOwnPlaybackStatus() {
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(phoneLiveEnabled = true, lateReplyLiveMic = false))
        live.backgroundMicAdmitted = { true }
        w.conversation("phone-alpha"); if (!live.resumeFromIdle(null)) throw Setup("the automatic late playback did not start")
        if (!w.await { live.state.value.started && live.state.value.listenOnly }) throw Setup("the listen-only call did not start")
        set(r56, "routed", field<Any>(r56, "out")); call("frame") // output only: the private sink is the selected headset output (R09)
        val before = status()
        resume(pause())
        assertNotEquals("R146 F2: a resumed listen-only call must not keep claiming its audio is interrupted", INTERRUPTED, status())
        assertEquals("R146 F2: the resumed listen-only call states its own playback status", before, status())
        assertTrue(live.state.value.listenOnly)
    }

    // ── F3: a fixed, content-free, delegation-bound answer while the catalogue is unavailable ─────────────────────────

    private fun notices(id: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.instructions.append" && it.optString("delegation_id") == id }
    @Test fun F3_01_eachDelegationAfterCatalogueLossGetsOneFixedContentFreeNothingSubmittedAnswer() {
        call("holdSecondCataloguePage"); phone(true)
        words("phone-alpha 에 작업 부탁해", "r146-f3")
        delegation("before-catalogue")
        if (!w.await { live.state.value.pending != null }) throw Setup("the delegation did not wait for the catalogue")
        w.fake.failListFromOffset = 100; field<CountDownLatch>(f, "release").countDown()
        if (!w.await { live.state.value.catalogueUnavailable }) throw Setup("the catalogue did not become unavailable")
        val scans = field<AtomicInteger>(f, "catalogueReads").get()
        assertTrue("R146 F3: the pending delegation gets its own bound nothing-submitted answer", w.await { notices("before-catalogue").isNotEmpty() })
        delegation("after-catalogue"); delegation("after-catalogue"); w.idle(1000); w.settle()
        assertEquals("R146 F3: one bound answer per delegation id, never retried or repeated", 1, notices("after-catalogue").size)
        assertEquals(1, notices("before-catalogue").size)
        val texts = (notices("before-catalogue") + notices("after-catalogue")).map { it.getString("content") }
        assertEquals("one fixed text for every delegation", 1, texts.toSet().size)
        assertTrue(texts.first(), texts.first().contains("Nothing was submitted"))
        assertFalse("content-free: no destination name", texts.first().contains("phone-alpha"))
        assertFalse("content-free: none of the user's words", texts.first().contains("작업"))
        assertEquals("no catalogue retry", scans, field<AtomicInteger>(f, "catalogueReads").get())
        assertNull(live.state.value.pending); assertTrue(live.active)
        call("noCatalogueAuthority")
        live.end(kind = "hangup"); w.settle(); w.idle(1000); w.settle()
        assertTrue("a later Hangup grants no authority to the unavailable requests", w.fake.prompts.isEmpty())
    }

    // ── F5: the transient-loss publication order seen by the call's PCM borrower; genuine losses still close media ───

    @Test fun F5_01_aTransientLossNeverShowsTheBorrowerANotHeldNotPausedFocus() {
        phone(); val hold = live.callFocus(live.callIdentity()) ?: throw Setup("the call has no focus loan")
        val loss = AtomicBoolean(false); val running = AtomicBoolean(true); val torn = AtomicInteger(); val samples = LongArray(1)
        // The borrower's own read order (PhonePrivateLivePcm.write: allowed() reads held(), then withheld() reads paused() and held() again,
        // for a gain between the first two).
        val monitor = Thread {
            var n = 0L
            while (running.get()) if (loss.get()) { if (!hold.held() && !hold.paused() && !hold.held() && loss.get()) torn.incrementAndGet(); n++ }
            samples[0] = n
        }.apply { isDaemon = true; start() }
        try {
            repeat(CYCLES) {
                loss.set(true); val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.idle(1)
                if (hold.held() || !hold.paused()) throw Setup("the transient loss was not applied")
                loss.set(false); arbiter.abandon(other); w.idle(1)
                if (!hold.held()) throw Setup("the matching gain did not resume")
            }
        } finally { running.set(false); monitor.join(2000) }
        if (samples[0] == 0L) throw Setup("the borrower-order monitor never sampled a loss edge")
        assertTrue(live.active)
        assertEquals("R146 F5: a borrower that sees the focus not held must see it paused ($CYCLES transient edges)", 0, torn.get())
    }
    @Test fun F5_02_aRealPrivateRouteLossDuringTheInterruptionStillEndsTheCallAndAGainCannotRevive() {
        phone(); val other = pause()
        set(r56, "headsetOutputs", emptyList<Any>()); set(r56, "routed", field<Any>(r56, "speaker"))
        val removed = arrayOf(field<AudioDeviceInfo>(r56, "comm"), field<AudioDeviceInfo>(r56, "out"))
        field<List<AudioDeviceCallback>>(r56, "deviceCallbacks").toList().forEach { it.onAudioDevicesRemoved(removed) }; w.settle()
        assertTrue("a genuine private-route loss during an interruption still closes media", w.await { !live.active })
        assertTrue(live.state.value.endFailed)
        arbiter.abandon(other); w.settle()
        assertFalse("a late gain cannot revive it", live.active)
        assertTrue(input().all { it == 0.toByte() }); assertFalse(w.app.phoneMic.occupied)
        call("noSubmissionOrFallback")
    }
    @Test fun F5_03_aPermanentLossDuringTheInterruptionStillEndsAndALateGainCannotRevive() {
        phone(); val listener = arbiter.lastListener("route") ?: throw Setup("no route focus listener"); pause()
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertTrue("permanent -1 during an interruption remains terminal", w.await { !live.active })
        assertTrue(live.state.value.endFailed)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertFalse(live.active); assertTrue(input().all { it == 0.toByte() })
        call("noSubmissionOrFallback")
    }

    // ── F6: the resume refusal keeps its true cause and the work a plain route loss keeps ─────────────────────────────

    private fun heldRouting(): String {
        w.fake.liveRouterBehavior = "hold"
        words("phone-alpha 에 작업 부탁해", "r146-f6"); delegation("f6-work")
        if (!w.await { w.fake.liveRouterPrompts.toList().lastOrNull()?.first?.let { w.fake.heldTurns.containsKey(it) } == true }) throw Setup("the routing turn is not pending")
        return w.fake.liveRouterPrompts.toList().last().first
    }
    @Test fun F6_01_aRouteFirstFoundInvalidAtGainIsARouteFailureThatKeepsTheWorkBeingRouted() {
        phone(); val router = heldRouting(); val other = pause()
        val admitted = field<List<Any>>(r56, "headsetOutputs")
        set(r56, "headsetOutputs", emptyList<Any>()) // noticed first at the gain: no device callback is delivered
        arbiter.abandon(other); w.settle()
        assertTrue("an invalid route at gain still ends the call", w.await { !live.active })
        assertEquals("R146 F6: a route found invalid at gain ends as a route failure, not a privacy revocation", "failure", live.state.value.endReason)
        assertTrue(live.state.value.endFailed)
        // R146 (gp1 triage): the send's own v44 headset binding (authorisedNow: the admitted private output) refuses a send while that headset is
        // gone, after this end or any route loss alike. The same headset returns before the decision, so only the end's revocation can stop it.
        set(r56, "headsetOutputs", admitted)
        w.fake.liveRouterBehavior = "start_first"; w.fake.finishHeldTurn(router)
        val alpha = alpha()
        assertTrue("R146 F6: the request being routed stays authorised, as after any route loss", w.await { w.fake.prompts.any { it.first == alpha } })
        assertEquals("one provider peer only", 1, (w.javaClass.getDeclaredField("factories").apply { isAccessible = true }.get(w) as AtomicInteger).get())
    }
    @Test fun F6_02_aPermissionRevokedDuringTheInterruptionIsStillAPrivacyEndThatTakesTheRoutedWorkBack() {
        phone(); val router = heldRouting(); val other = pause()
        shadowOf(w.app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        arbiter.abandon(other); w.settle()
        assertTrue(w.await { !live.active })
        assertEquals("a permission revocation at gain stays a privacy end", "privacy", live.state.value.endReason)
        w.fake.liveRouterBehavior = "start_first"; w.fake.finishHeldTurn(router); w.settle(); w.idle(1000); w.settle()
        val alpha = alpha()
        assertTrue("a privacy revocation submits nothing", w.fake.prompts.none { it.first == alpha })
        assertFalse(w.app.phoneMic.occupied)
    }

    companion object {
        const val INTERRUPTED = "Live audio temporarily interrupted"
        const val CYCLES = 300
    }
}
