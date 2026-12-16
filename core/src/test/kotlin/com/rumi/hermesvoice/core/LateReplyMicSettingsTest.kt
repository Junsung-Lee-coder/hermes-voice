package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.settings.WatchSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The opt-in's own wire: default and migrated OFF, never inferred, and it crosses to the Watch's replica. Uses the new field, so it could not run on the predecessor. */
class LateReplyMicSettingsTest {
    @Test fun newIsOff() = assertFalse(WatchSettings().lateReplyLiveMic)
    @Test fun anOlderSnapshotWithoutTheFieldIsOffWhateverElseIsOn() {
        val old = JSONObject(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, revision = 7).toJson()).apply { remove("late_reply_live_mic") }
        assertFalse(WatchSettings.parse(old.toString())!!.lateReplyLiveMic)
    }
    @Test fun itRoundTripsWithItsRevision() {
        val parsed = WatchSettings.parse(WatchSettings(lateReplyLiveMic = true, revision = 9).toJson())!!
        assertTrue(parsed.lateReplyLiveMic); assertEquals(9L, parsed.revision)
    }
    @Test fun aValueOfAnotherTypeRejectsTheWholeSnapshot() = assertNull(WatchSettings.parse(JSONObject(WatchSettings().toJson()).put("late_reply_live_mic", "true").toString()))
}
