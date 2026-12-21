package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeAdmission
import com.rumi.hermesvoice.core.wake.WakeClaim
import com.rumi.hermesvoice.core.wake.WakeContract
import org.junit.Assert.*
import org.junit.Test

class WakeLiveStartHoldTest {
    private var now = 1_000L
    private var wall = 100_000L
    private var settings = WatchSettings(WakeLocation.BOTH, "루미", revision = 7)
    private val diagnostics = mutableListOf<String>()
    private val admission = WakeAdmission({ now }, { settings },
        diagnostic = { diagnostics.add(it) }, wallClock = { wall })
    private val phone = WakeClaim("phone-start", VoiceOrigin.PHONE, "", 7, 0)
    private val watch = WakeClaim("watch-start", VoiceOrigin.WATCH, "watch-node", 7, 0)

    private fun grant(claim: WakeClaim) = assertEquals(ClaimVerdict.GRANTED, admission.claim(claim))
    private fun hold(claim: WakeClaim) = requireNotNull(admission.holdForLiveStart(claim.claimId, claim.origin, claim.nodeId))
    private fun consume(claim: WakeClaim, handle: WakeAdmission.LiveStartHold? = null) =
        admission.admitTurn(true, claim.origin, claim.nodeId, claim.claimId, claim.settingsRevision, handle)

    @Test fun ordinaryExpiryIsUnchangedAndCannotBeRevived() {
        grant(phone)
        now += WakeContract.CLAIM_TTL_MS
        assertNull(admission.holdForLiveStart(phone.claimId, phone.origin, phone.nodeId))
        assertEquals("wake_claim_invalid", consume(phone))
        grant(watch)
    }

    @Test fun bothOriginsCanConsumeAfterOrdinaryExpiryAndPeerIsRefused() {
        for ((winner, peer) in listOf(phone to watch, watch to phone)) {
            val current = winner.copy(epoch = admission.epoch)
            val competing = peer.copy(epoch = admission.epoch)
            grant(current)
            hold(current).use {
                now += WakeContract.CLAIM_TTL_MS + 1
                assertEquals(ClaimVerdict.HELD_BY_OTHER, admission.claim(competing))
                assertNull(consume(current, it))
                assertEquals(ClaimVerdict.USED, admission.renew(current.claimId, current.origin, current.nodeId))
            }
        }
        assertEquals(2L, admission.epoch)
    }

    @Test fun holdIsBoundedAndCannotBeExtendedByDuplicateStart() {
        grant(phone)
        hold(phone).use {
            now += WakeContract.LIVE_START_HOLD_MS - 1
            assertEquals(VoiceOrigin.PHONE, admission.holder())
            assertNull(admission.holdForLiveStart(phone.claimId, phone.origin, phone.nodeId))
            now++
            assertEquals("wake_claim_invalid", consume(phone, it))
            grant(watch)
        }
        assertEquals(VoiceOrigin.WATCH, admission.holder())
    }

    @Test fun closeRestoresOrdinaryExpiryEvenOnException() {
        grant(phone)
        val handle = hold(phone)
        now += 1_000
        handle.close()
        assertEquals(VoiceOrigin.PHONE, admission.holder())
        now += WakeContract.CLAIM_TTL_MS - 1_000
        assertNull(admission.holder())
        grant(phone)
        try {
            hold(phone).use {
                now += WakeContract.CLAIM_TTL_MS + 1
                throw IllegalStateException("synthetic setup failure")
            }
        } catch (_: IllegalStateException) {}
        assertNull(admission.holder())
        grant(watch)
    }

    @Test fun releaseAndSameDeviceReplacementRevokeOnlyTheMatchingLease() {
        grant(phone)
        val first = hold(phone)
        now += WakeContract.CLAIM_TTL_MS + 1
        val replacement = phone.copy(claimId = "phone-replacement")
        grant(replacement)
        val second = hold(replacement)
        first.close()
        first.revoke()
        assertEquals("wake_claim_invalid", consume(phone, first))
        admission.release(phone.claimId, phone.origin, phone.nodeId)
        now += WakeContract.CLAIM_TTL_MS + 1
        assertEquals(ClaimVerdict.HELD_BY_OTHER, admission.claim(watch))
        admission.release(replacement.claimId, replacement.origin, replacement.nodeId)
        grant(watch)
        second.close()
        assertEquals(VoiceOrigin.WATCH, admission.holder())
    }

    @Test fun renewKeepsOrdinaryTtlAndClosingHoldDoesNotUndoRenewal() {
        grant(watch)
        val handle = hold(watch)
        now += WakeContract.LIVE_START_HOLD_MS - 1
        assertEquals(ClaimVerdict.GRANTED, admission.renew(watch.claimId, watch.origin, watch.nodeId))
        handle.close()
        now += WakeContract.CLAIM_TTL_MS - 1
        assertEquals(VoiceOrigin.WATCH, admission.holder())
        now++
        assertNull(admission.holder())
    }

    @Test fun settingsRefusalDoesNotConsumeAndClosingHoldRestoresExpiry() {
        grant(phone)
        hold(phone).use {
            now += WakeContract.CLAIM_TTL_MS + 1
            settings = settings.copy(revision = 8)
            assertEquals("wake_settings_changed", consume(phone, it))
        }
        assertEquals(0L, admission.epoch)
        grant(watch.copy(settingsRevision = 8))
    }

    @Test fun revokingLiveHoldReleasesTheBaseClaimBeforeItsTtlAndCannotConsumeAfterward() {
        grant(watch)
        val handle = hold(watch)
        now += 5_000
        handle.revoke()
        assertNull(admission.holder())
        grant(phone)
        now += 7_000
        assertEquals("wake_claim_invalid", consume(watch, handle))
        assertEquals(0L, admission.epoch)
        handle.close()
        handle.revoke()
        assertEquals(VoiceOrigin.PHONE, admission.holder())
    }

    @Test fun revokedHandleCannotConsumeOrReleaseARegrantedClaimWithTheSameId() {
        grant(watch)
        val revoked = hold(watch)
        revoked.revoke()
        grant(watch)
        hold(watch).use { replacement ->
            revoked.revoke()
            revoked.close()
            assertEquals("wake_claim_invalid", consume(watch, revoked))
            assertEquals(0L, admission.epoch)
            assertNull(consume(watch, replacement))
            assertEquals(1L, admission.epoch)
        }
    }

    @Test fun newRevisionPeerGetsOrdinaryTtlVerdictBeforeOldLiveAdmission() {
        grant(phone)
        val handle = hold(phone)
        now += 5_000
        val before = settings
        settings = settings.copy(revision = 8, liveIdleSeconds = 11)
        admission.settingsChanged(before, settings)
        assertTrue(diagnostics.last().contains("op=start_hold_release result=STALE_SETTINGS"))
        val peer = watch.copy(settingsRevision = 8)
        assertEquals(ClaimVerdict.HELD_BY_OTHER, admission.claim(peer))
        assertNull(admission.holdForLiveStart(phone.claimId, phone.origin, phone.nodeId))
        now += 7_000
        grant(peer)
        assertEquals("wake_settings_changed", consume(phone, handle))
        assertEquals(0L, admission.epoch)
        handle.close()
        assertEquals(VoiceOrigin.WATCH, admission.holder())
    }

    @Test fun staleExtensionCannotBlockNewRevisionPeerBeforeSettingsCallback() {
        grant(phone)
        hold(phone).use {
            now += 12_000
            settings = settings.copy(revision = 8)
            // The saved snapshot is visible even if settingsChanged is waiting for the lock.
            grant(watch.copy(settingsRevision = 8))
            assertEquals(0L, admission.epoch)
        }
    }

    @Test fun onlyExactLiveHandleCanSpendTheExtensionAfterOrdinaryExpiry() {
        grant(watch)
        hold(watch).use { handle ->
            now += 12_000
            assertEquals("wake_claim_invalid", admission.admitTurn(true, watch.origin, watch.nodeId, watch.claimId))
            assertEquals("wake_claim_invalid", consume(watch))
            assertEquals(0L, admission.epoch)
            assertEquals(VoiceOrigin.WATCH, admission.holder())
            assertNull(consume(watch, handle))
            assertEquals(1L, admission.epoch)
        }
    }

    @Test fun ordinaryIntakeCanStillConsumeWithinItsBaseTtlWhileLiveIsHeld() {
        grant(watch)
        hold(watch).use { handle ->
            now += 5_000
            assertNull(admission.admitTurn(true, watch.origin, watch.nodeId, watch.claimId))
            assertEquals("wake_claim_invalid", consume(watch, handle))
            assertEquals(1L, admission.epoch)
        }
    }

    @Test fun wallClockJumpsDoNotAffectLocalLeaseOrStartDeadline() {
        grant(phone)
        wall += 1_000_000
        assertEquals(VoiceOrigin.PHONE, admission.holder())
        hold(phone).use {
            assertTrue(diagnostics.last().contains("ttl_after_ms=${WakeContract.LIVE_START_HOLD_MS} wall_ms=$wall mono_ms=$now"))
            wall -= 2_000_000
            now += WakeContract.LIVE_START_HOLD_MS
            assertNull(admission.holder())
            assertTrue(diagnostics.last().contains("ttl_before_ms=0 ttl_after_ms=- wall_ms=$wall mono_ms=$now"))
        }
        grant(watch)
        wall += 4_000_000
        now += WakeContract.CLAIM_TTL_MS
        assertNull(admission.holder())
    }

    @Test fun acceptedAloneGraceUsesTheSameLocalInterval() {
        val before = settings.copy(wakeLocation = WakeLocation.PHONE, revision = 6)
        admission.settingsChanged(before, settings)
        wall += 1_000_000
        now += WakeContract.ACCEPTED_ALONE_GRACE_MS - 1
        assertNull(admission.admitTurn(true, VoiceOrigin.PHONE, "", null))
        assertEquals("wake_claim_missing", admission.admitTurn(true, VoiceOrigin.PHONE, "", null))
        admission.settingsChanged(before, settings)
        wall -= 2_000_000
        now += WakeContract.ACCEPTED_ALONE_GRACE_MS
        assertEquals("wake_claim_missing", admission.admitTurn(true, VoiceOrigin.PHONE, "", null))
    }
}
