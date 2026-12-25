package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.*
import org.junit.Assert.*
import org.junit.Test

/**
 * "Both", with the Phone's segmented background window: a partial the session will not keep (its window is finishing,
 * or past its boundary) must not take the shared claim or the microphone. Simulated recognizer, real admission.
 */
class WakeFinishingClaimTest {
    private val both = WatchSettings(WakeLocation.BOTH, "루미", revision = 7)
    private var now = 0L
    private val admission = WakeAdmission({ now }, { both })

    private inner class Phone : WakeRecognizerPort, WakeTimerPort, WakeDevicePort, WakeClaimPort {
        val calls = mutableListOf<String>()
        private val verdicts = ArrayDeque<() -> Unit>()
        private var ids = 0
        val controller = WakeDeviceController(VoiceOrigin.PHONE, this, this, this, { now }, both, claims = this)
            .also { it.windowMs = WakeContract.BACKGROUND_WINDOW_MS }

        override val segmented get() = true
        override fun available() = true
        override fun start(generation: Long): Boolean { calls += "listen"; return true }
        override fun stopListening(): Boolean { calls += "stop"; return true }
        override fun release() { calls += "release" }
        override fun schedule(delayMs: Long) {}
        override fun cancel() {}
        override fun windowChanged(open: Boolean) {}
        override fun scheduleHandoff(delayMs: Long) { calls += "handoff" }
        override fun cancelHandoff() {}
        override fun startRequestCapture(silenceMs: Long) = true
        override fun cancelRequestCapture(reason: String) {}
        override fun sendRecognized(request: String) { calls += "send:$request" }
        override fun closed(reason: String) { calls += "closed:$reason" }
        override fun holdMicrophone(held: Boolean) { calls += "mic:$held" }
        override fun armInputs() = WakeArmInputs(true, true, true, false, true, false, true, true, now, 0, 0, null)

        override fun newClaimId() = "claim-phone-${++ids}"
        override fun epoch() = admission.epoch
        // As PhoneBackgroundRuntime: the admission is asked at once, its answer is posted, never re-entrant.
        override fun request(claimId: String, settingsRevision: Long, generation: Long, epoch: Long) {
            calls += "claim"
            val verdict = admission.claim(WakeClaim(claimId, VoiceOrigin.PHONE, "", settingsRevision, generation, epoch))
            verdicts += { controller.onClaimVerdict(claimId, verdict) }
        }
        override fun renew(claimId: String) { admission.renew(claimId, VoiceOrigin.PHONE, "") }
        override fun release(claimId: String) { calls += "release_claim"; admission.release(claimId, VoiceOrigin.PHONE, "") }
        override fun scheduleTimer(delayMs: Long) {}
        override fun cancelTimer() {}

        fun hears(at: Long, text: String, final: Boolean) {
            now = at
            controller.onResults(controller.generation, listOf(text), final)
        }
        fun timer(at: Long) { now = at; controller.onTimer() }
        fun answers() { while (verdicts.isNotEmpty()) verdicts.removeFirst()() }
        fun count(call: String) = calls.count { it == call }
    }

    private fun watchClaim(at: Long, id: String = "claim-watch-1"): ClaimVerdict {
        now = at
        return admission.claim(WakeClaim(id, VoiceOrigin.WATCH, "watch-a", both.revision, 1, admission.epoch))
    }

    @Test
    fun `a partial discarded while the window is finishing leaves the claim and the microphone free`() {
        val phone = Phone().also { it.controller.onResume() }
        phone.timer(30_000)
        assertEquals("one stop is requested at the boundary", 1, phone.count("stop"))
        phone.hears(30_100, "루미 불 꺼", final = false)
        phone.answers()
        assertNull("the discarded partial owns nothing", admission.holder())
        assertEquals(0, phone.count("mic:true"))
        assertFalse(phone.controller.episodePending)
        assertEquals("the Watch that heard it answers", ClaimVerdict.GRANTED, watchClaim(30_200))
        phone.timer(31_500)
        assertTrue(phone.calls.toString(), phone.calls.contains("closed:timeout"))
        assertEquals("the Watch keeps its episode", VoiceOrigin.WATCH, admission.holder())
        assertTrue(phone.calls.none { it.startsWith("send:") })
    }

    @Test
    fun `a late timer does not change which partials may claim`() {
        val phone = Phone().also { it.controller.onResume() }
        phone.hears(30_100, "루미 불 꺼", final = false)   // the boundary passed, its timer has not run yet
        phone.answers()
        assertNull(admission.holder())
        phone.timer(30_150)
        assertEquals(1, phone.count("stop"))
        assertEquals(ClaimVerdict.GRANTED, watchClaim(30_200))
    }

    @Test
    fun `a final at or after the cutoff takes no claim whichever callback runs first`() {
        for (at in listOf(31_500L, 31_600L)) {
            now = 0
            val phone = Phone().also { it.controller.onResume() }
            phone.timer(30_000)
            phone.hears(at, "루미 불 꺼", final = true)   // before the timer that closes the window
            assertEquals("at=$at", 0, phone.count("claim"))
            assertEquals("at=$at", 0, phone.count("mic:true"))
            assertNull("at=$at", admission.holder())
            assertTrue("at=$at ${phone.calls}", phone.calls.contains("closed:deadline"))
            assertTrue("at=$at", phone.calls.none { it.startsWith("send:") })
        }
    }

    @Test
    fun `accepted partials and finals inside the finishing interval still claim once`() {
        val early = Phone().also { it.controller.onResume() }
        early.hears(29_000, "루미 불", final = false)
        assertEquals("an accepted partial claims at once", VoiceOrigin.PHONE, admission.holder())
        assertEquals(ClaimVerdict.HELD_BY_OTHER, watchClaim(29_100))
        early.answers()
        early.hears(29_500, "루미 불 꺼", final = true)
        assertEquals(1, early.count("claim"))
        assertEquals(1, early.count("send:불 꺼"))
        admission.release("claim-phone-1", VoiceOrigin.PHONE, "")

        now = 0
        val late = Phone().also { it.controller.onResume() }
        late.timer(30_000)
        late.hears(30_300, "루미 불 꺼", final = true)
        assertEquals("a valid final with no partial takes the claim itself", VoiceOrigin.PHONE, admission.holder())
        assertTrue("nothing is sent before the claim is granted", late.calls.none { it.startsWith("send:") })
        late.answers()
        assertEquals(1, late.count("claim"))
        assertEquals(1, late.count("send:불 꺼"))
    }
}
