package com.rumi.hermesvoice.phone

import android.media.AudioManager
import com.rumi.hermesvoice.core.diag.DiagCode
import com.rumi.hermesvoice.phone.live.LiveAudioTrace
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * SCRATCH HARNESS (never packaged). Source85 / R83-I02: a Phone Live call's route records a foreign focus loss as the call's first cause
 * BEFORE it publishes the lost focus to the call's own private output, so an output write racing that callback can never be recorded as
 * the first cause instead. Observed deterministically at the recording itself: the existing diagnostics ring tells its listener
 * synchronously inside the route's own focus callback, and the route's focus hold is read at that instant. Uses the R56 fixture unchanged
 * (the real controller, LiveAudioRoute, PhoneDeviceLiveTransport and PhonePrivateLivePcm; only the platform leaves are synthetic). This does
 * not replay or establish the cause of any physical incident.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveFocusCauseOrderR85RoboTest {
    private lateinit var r56: LiveFocusOwnershipR56RoboTest

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(name: String): T = r56.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(r56) as T
    private fun call(name: String) { r56.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(r56) }

    @Before fun setup() { r56 = LiveFocusOwnershipR56RoboTest(); r56.setup() }
    @After fun cleanup() { r56.cleanup() }

    @Test fun I02_theRouteRecordsAForeignFocusLossAsTheCallsCauseBeforeItsOutputCanObserveTheLostFocus() {
        call("phoneCall"); call("frame")
        val w: WatchPhoneRelayDefaultRoboTest = field("w")
        val arbiter: R56FocusArbiter = field("arbiter")
        val live = w.app.live
        val callId = live.javaClass.getDeclaredField("callId").apply { isAccessible = true }.get(live) as String
        val hold = live.callFocus(callId)
        assertNotNull("the call's route lends its focus to the call's output", hold)
        assertTrue("held while the call plays", hold!!.held())
        val log = w.app.diagnostics.log
        val heldWhenCauseRecorded = CopyOnWriteArrayList<Boolean>()
        val inner = log.onChange
        log.onChange = { event ->
            if (event.code == DiagCode.LIVE_AUDIO_SIGNAL && event.n == LiveAudioTrace.Signal.ROUTE_FOCUS.ordinal && event.fail == null) {
                heldWhenCauseRecorded += hold.held()
            }
            inner?.invoke(event)
        }
        arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN); w.settle()
        assertTrue("the loss ended the call", w.await { !w.app.live.active })
        assertEquals("the route's focus loss is recorded as the cause while its output still sees the focus it has not yet been told is lost",
            listOf(true), heldWhenCauseRecorded.toList())
        val end = w.app.diagnostics.log.snapshot().single { it.code == DiagCode.LIVE_AUDIO_END }
        assertEquals("the call's first cause is the route focus loss", LiveAudioTrace.Signal.ROUTE_FOCUS.ordinal, end.n)
        assertEquals("with its raw permanent-loss platform code", -1, end.status)
    }
}
