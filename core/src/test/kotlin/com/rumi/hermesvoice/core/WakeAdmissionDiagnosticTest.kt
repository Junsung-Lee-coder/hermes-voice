package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeAdmission
import com.rumi.hermesvoice.core.wake.WakeClaim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class WakeAdmissionDiagnosticTest {
    @Test
    fun `lease diagnostics correlate hashed claims and record both sides of changes`() {
        var now = 1_000L
        val lines = mutableListOf<String>()
        val admission = WakeAdmission({ now }, { WatchSettings(WakeLocation.BOTH, "루미", revision = 7) },
            diagnostic = { lines.add(it) }, wallClock = { now })
        val first = WakeClaim("claim-one", VoiceOrigin.WATCH, "watch-example", 7, 0)
        val second = first.copy(claimId = "claim-two")
        val coord = System.identityHashCode(admission)

        fun expect(op: String, result: String, tag: String, before: String, after: String,
                   ttlBefore: String, ttlAfter: String, index: Int = lines.lastIndex) {
            val line = lines[index]
            assertEquals("wake_admission op=$op result=$result origin=WATCH node=6e72721b claim_tag=$tag coord=$coord " +
                "holder_before=$before holder_after=$after ttl_before_ms=$ttlBefore ttl_after_ms=$ttlAfter wall_ms=$now",
                line.substringBefore(" mono_ms="))
            assertEquals(now, line.substringAfter(" mono_ms=").toLong())
            assertFalse(line.contains(first.claimId) || line.contains(second.claimId) || line.contains(first.nodeId))
        }

        assertEquals(ClaimVerdict.GRANTED, admission.claim(first))
        expect("claim_grant", "GRANTED", "fae4838b", "-", "fae4838b", "-", "10000")
        now += 2_000
        assertEquals(ClaimVerdict.GRANTED, admission.claim(first))
        expect("claim_refresh", "GRANTED", "fae4838b", "fae4838b", "fae4838b", "8000", "10000")
        now += 3_000
        assertEquals(ClaimVerdict.GRANTED, admission.renew(first.claimId, first.origin, first.nodeId))
        expect("renew", "GRANTED", "fae4838b", "fae4838b", "fae4838b", "7000", "10000")
        assertEquals(ClaimVerdict.GRANTED, admission.claim(second))
        expect("claim_replace", "GRANTED", "351c0cfe", "fae4838b", "351c0cfe", "10000", "10000")
        admission.release(first.claimId, first.origin, first.nodeId)
        expect("release", "IGNORED", "fae4838b", "351c0cfe", "351c0cfe", "10000", "10000")
        assertEquals("wake_claim_invalid", admission.admitTurn(true, first.origin, first.nodeId, first.claimId))
        expect("admitTurn", "wake_claim_invalid", "fae4838b", "351c0cfe", "351c0cfe", "10000", "10000")
        now += 10_001
        assertEquals("wake_claim_invalid", admission.admitTurn(true, second.origin, second.nodeId, second.claimId))
        expect("expire", "EXPIRED", "351c0cfe", "351c0cfe", "-", "-1", "-", lines.lastIndex - 1)
        expect("admitTurn", "wake_claim_invalid", "351c0cfe", "-", "-", "-", "-")
        assertEquals(ClaimVerdict.GRANTED, admission.claim(first))
        assertNull(admission.admitTurn(true, first.origin, first.nodeId, first.claimId))
        expect("admitTurn", "GRANTED", "fae4838b", "fae4838b", "-", "10000", "-")
        assertEquals(ClaimVerdict.USED, admission.renew(first.claimId, first.origin, first.nodeId))
        expect("renew", "USED", "fae4838b", "-", "-", "-", "-")
        assertEquals(ClaimVerdict.GRANTED, admission.claim(second.copy(epoch = 1)))
        admission.release(second.claimId, second.origin, second.nodeId)
        expect("release", "RELEASED", "351c0cfe", "351c0cfe", "-", "10000", "-")
        assertEquals(13, lines.size)
    }

    @Test
    fun `diagnostic failure does not change the arbitration result`() {
        val admission = WakeAdmission({ 1_000L }, { WatchSettings(WakeLocation.BOTH, "루미", revision = 7) },
            diagnostic = { error("diagnostic unavailable") })
        assertEquals(ClaimVerdict.GRANTED, admission.claim(WakeClaim("claim-one", VoiceOrigin.PHONE, "", 7, 0)))
        assertNull(admission.admitTurn(true, VoiceOrigin.PHONE, "", "claim-one"))
        assertEquals(1L, admission.epoch)
    }
}
