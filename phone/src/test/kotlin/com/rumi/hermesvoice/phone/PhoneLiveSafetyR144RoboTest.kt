package com.rumi.hermesvoice.phone

import android.media.AudioManager
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Adjacent boundaries on the exact same real controller/route/PCM fixture as the preserved
 * Phase-A witness. These are implementation-stage supplements, not retroactive pre-edit RED. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneLiveSafetyR144RoboTest {
    private lateinit var f: PhoneLiveContinuityR144RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private val r56: LiveFocusOwnershipR56RoboTest get() = field(f, "r56")
    private val w: WatchPhoneRelayDefaultRoboTest get() = field(r56, "w")
    private val arbiter: R56FocusArbiter get() = field(r56, "arbiter")
    private fun call(name: String) = f.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(f)
    private fun phone(held: Boolean = false) { call("nonzeroCapture"); f.javaClass.getDeclaredMethod("phone", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(f, held) }
    private fun input() = call("inputFrame") as ByteArray
    @Before fun setup() { f = PhoneLiveContinuityR144RoboTest(); f.setup() }
    @After fun cleanup() { f.cleanup() }
    @Test fun S01_userMuteDuringInterruptionSurvivesGainWithoutReplacingTheCallOrRoute() {
        phone(); val callId = w.app.live.callIdentity(); val hold = w.app.live.callFocus(callId)
        val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.settle()
        w.app.live.setMuted(true); arbiter.abandon(other); w.settle()
        assertTrue(w.app.live.active); assertTrue(w.app.live.state.value.muted); assertFalse(w.app.live.state.value.inputActive)
        assertTrue(input().all { it == 0.toByte() }); assertSame(hold, w.app.live.callFocus(callId))
        w.app.live.setMuted(false)
        assertArrayEquals(ByteArray(960), input())
        assertTrue(w.await { w.app.live.state.value.inputActive }); assertTrue(input().any { it != 0.toByte() })
        assertEquals(callId, w.app.live.callIdentity()); call("noSubmissionOrFallback")
    }
    private fun revoked(action: () -> Unit) {
        phone(); val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.settle()
        action(); arbiter.abandon(other); w.settle()
        assertFalse(w.app.live.active); assertFalse(w.app.phoneMic.occupied)
        assertTrue(input().all { it == 0.toByte() }); call("frame"); call("noSubmissionOrFallback")
    }
    @Test fun S02_liveOffDuringInterruptionCannotBeUndoneByGain() = revoked {
        w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(phoneLiveEnabled = false)); w.app.live.settingsChanged()
    }
    @Test fun S03_accountRevocationDuringInterruptionCannotBeUndoneByGain() = revoked { w.app.tokens.clear() }
    @Test fun S04_aPausedCallStillReachesItsExistingIdleLimitAndLateGainDoesNotRestartIt() {
        phone(); w.app.settings.saveWatchSettings(w.app.settings.watchSettings().copy(liveIdleSeconds = 1)); w.app.live.settingsChanged()
        val other = arbiter.foreign(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT); w.settle(); w.idle(1500); w.settle()
        assertFalse(w.app.live.active); assertEquals("idle", w.app.live.state.value.endReason)
        arbiter.abandon(other); w.settle(); assertFalse(w.app.live.active); assertTrue(input().all { it == 0.toByte() })
        call("noSubmissionOrFallback")
    }
    private fun provider(j: JSONObject) {
        field<DataChannel.Observer>(w, "eventObserver").onMessage(DataChannel.Buffer(ByteBuffer.wrap(j.toString().toByteArray()), false)); w.settle()
    }
    private fun delegation(id: String) = provider(JSONObject().put("type", "session.delegation.created").put("offset_ms", 101)
        .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")))
    @Test fun S05_pendingAndNewDelegationCannotUseUnavailableCatalogueOrRetryItsScan() {
        call("holdSecondCataloguePage"); phone(true)
        provider(JSONObject().put("type", "session.input_transcript.delta").put("delta", "phone-alpha 에 작업 부탁해").put("start_ms", 0).put("end_ms", 100).put("event_id", "r144-safe"))
        delegation("before-catalogue")
        assertTrue(w.await { w.app.live.state.value.pending != null })
        w.fake.failListFromOffset = 100; field<CountDownLatch>(f, "release").countDown()
        assertTrue(w.await { w.app.live.state.value.catalogueUnavailable }); assertTrue(w.app.live.active)
        assertNull(w.app.live.state.value.pending); assertTrue(w.fake.prompts.isEmpty())
        val scans = field<AtomicInteger>(f, "catalogueReads").get()
        delegation("after-catalogue"); delegation("after-catalogue"); w.idle(1000); w.settle()
        assertEquals(scans, field<AtomicInteger>(f, "catalogueReads").get())
        assertNull(w.app.live.state.value.pending); call("noCatalogueAuthority"); assertTrue(w.app.live.active)
        w.app.live.end(kind = "hangup"); w.settle(); w.idle(1000); w.settle()
        assertTrue("a later Hangup grants no authority to the unavailable pending request", w.fake.prompts.isEmpty())
        assertEquals(scans, field<AtomicInteger>(f, "catalogueReads").get()); call("noSubmissionOrFallback")
    }
    @Test fun S06_actualCatalogueAuthRevocationIsTerminalNotANonfatalPreparationFailure() {
        call("holdSecondCataloguePage")
        // The held second request was already authenticated before FakeHermesDashboard's
        // hook. A third page exercises a real post-revocation 401 and refresh rejection.
        for (i in 121..240) w.fake.addForeignRow("r144-auth-noise-$i", "cron")
        phone(true)
        w.fake.rejectAccessTokens = setOf(w.fake.accessToken)
        w.fake.refreshAccepted = false // otherwise this fixture issues AT-2 and legitimately recovers
        field<CountDownLatch>(f, "release").countDown()
        assertTrue("real catalogue 401/refreshed rejection remains terminal", w.await { !w.app.live.active })
        assertTrue(input().all { it == 0.toByte() }); assertFalse(w.app.phoneMic.occupied)
        call("noSubmissionOrFallback")
    }
}
