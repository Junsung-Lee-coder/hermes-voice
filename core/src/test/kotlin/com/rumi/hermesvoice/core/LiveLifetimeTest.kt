package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveLifetime
import org.junit.Test
import org.junit.Assert.*

class LiveLifetimeTest {
    @Test fun idleExpiresAtDefaultTenSecondsAndPollsOrAcksCannotExtendIt() {
        val p=LiveLifetime(1000)
        assertNull(p.expired(10999));assertEquals("idle",p.expired(11000))
    }
    @Test fun actualDialogueExtendsIdleButNeverAbsoluteCostCap() {
        val p=LiveLifetime(0)
        p.dialogue(9000);assertNull(p.expired(18000));assertEquals("idle",p.expired(19000))
        val cap=LiveLifetime(0)
        for(t in 0L..1_799_000L step 1000L) cap.dialogue(t)
        assertNull(cap.expired(1_799_999))
        assertEquals("cap",cap.expired(1_800_000))
    }
    @Test fun setupCountsTowardCapButIdleBeginsAtConnection() {
        val call = LiveLifetime(100, waitingForConnection = true)
        assertNull(call.expired(1_800_099))
        call.connected(1_800_099)
        assertEquals("cap", call.expired(1_800_100))
        val pending = LiveLifetime(100, waitingForConnection = true)
        assertEquals("cap", pending.expired(1_800_100))
    }
    @Test fun backwardsClockAndBoundariesDoNotReopenAnExpiredSession() {
        val p=LiveLifetime(1000)
        p.dialogue(900);assertEquals("idle",p.expired(11000))
        p.dialogue(32000);assertEquals("idle",p.expired(32000))
    }
    @Test fun wakeHoldIsBoundedAndReleasesToOrdinaryIdleWithoutExtendingTheCap() {
        val held = LiveLifetime(0)
        held.holdWakeIdle(1_000)
        held.holdWakeIdle(20_000)
        assertNull(held.expired(150_999))
        assertEquals("idle", held.expired(151_000))
        val released = LiveLifetime(0)
        released.holdWakeIdle(1_000)
        released.releaseWakeIdle(20_000)
        assertNull(released.expired(29_999))
        assertEquals("idle", released.expired(30_000))
        val capped = LiveLifetime(0, waitingForConnection = true)
        capped.holdWakeIdle(1_799_999)
        assertEquals("cap", capped.expired(1_800_000))
    }
    @Test fun resultHoldDelaysOnlyIdleUntilItsDeadline() {
        val call = LiveLifetime(0, idleMs = 1_000, capMs = 20_000)
        call.holdResultIdle(6_500)
        assertNull(call.expired(6_499))
        assertEquals("idle", call.expired(6_500))

        val capped = LiveLifetime(0, idleMs = 1_000, capMs = 6_000)
        capped.holdResultIdle(6_500)
        assertEquals("cap", capped.expired(6_000))
    }
    @Test fun delayedReportHoldReleasesIndependentlyOfDelegationAndCap() {
        val call = LiveLifetime(0, idleMs = 1_000, capMs = 20_000)
        call.holdResultIdle(5_000)
        call.holdReportIdle(10_000)
        assertNull(call.expired(6_000))
        call.releaseReportIdle()
        assertEquals("idle", call.expired(6_000))
        val capped = LiveLifetime(0, idleMs = 1_000, capMs = 6_000)
        capped.holdReportIdle(10_000)
        assertEquals("cap", capped.expired(6_000))
    }
    @Test fun historyScanHoldIsOneWindowPerCallAndTheReplyGetsTheOrdinaryGraceOnArrival() {
        val endless = LiveLifetime(0)
        assertTrue("a hold began", endless.holdScanIdle(1_000))
        assertFalse("further pages neither begin another", endless.holdScanIdle(20_000))
        assertNull("nor move its end", endless.expired(30_999))
        assertEquals("idle", endless.expired(31_000))

        val arrived = LiveLifetime(0)
        arrived.holdScanIdle(1_000)
        assertNull(arrived.expired(19_999))
        assertTrue("the hold ended", arrived.releaseScanIdle(20_000))
        assertNull(arrived.expired(29_999))
        assertEquals("idle", arrived.expired(30_000))

        val again = LiveLifetime(0)
        again.holdScanIdle(1_000)
        again.releaseScanIdle(25_000)
        assertTrue(again.holdScanIdle(26_000))
        assertNull(again.expired(34_999))
        assertEquals("a second scan has only what is left of the same window", "idle", again.expired(35_000))
    }
    @Test fun historyScanReleaseWithoutAHoldIsNoActivityAndNeverRevivesOrOutlastsTheCap() {
        val plain = LiveLifetime(0)
        assertFalse(plain.releaseScanIdle(9_000))
        assertEquals("a finished poll is not dialogue", "idle", plain.expired(10_000))
        val late = LiveLifetime(0)
        late.holdScanIdle(1_000)
        assertTrue(late.releaseScanIdle(31_000))
        assertEquals("arriving after the window changes nothing", "idle", late.expired(31_000))
        val capped = LiveLifetime(0, idleMs = 1_000, capMs = 6_000)
        capped.holdScanIdle(500)
        assertNull(capped.expired(5_999))
        assertEquals("cap", capped.expired(6_000))
    }
}
