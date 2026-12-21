package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.WatchLiveSelection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchLiveSelectionTest {
    private val account = "a".repeat(64)
    private val selected = WatchLiveSelection("owned-chat", Int.MAX_VALUE.toLong() + 1, account)

    @Test fun startRoundTripsAnOrdinarySelectionOrExplicitNone() {
        for (value in listOf(selected, selected.copy(target = null), WatchLiveSelection(null, 0, null))) {
            val wire = value.writeTo(control("start"))
            assertTrue(wire.has("target"))
            assertEquals(value.target == null, wire.isNull("target"))
            val decoded = JSONObject(wire.toString())
            assertEquals("start", decoded.getString("op"))
            assertEquals(value, WatchLiveSelection.read(decoded))
        }
    }

    @Test fun updateRetainsTheControlIdAndNewerRevision() {
        val cleared = selected.copy(target = null, revision = selected.revision + 1)
        val decoded = JSONObject(cleared.writeTo(control(WatchLiveSelection.UPDATE)).toString())
        assertEquals("control-id", decoded.getString("id"))
        assertEquals(1, decoded.getInt("v"))
        assertEquals(WatchLiveSelection.UPDATE, decoded.getString("op"))
        assertEquals(cleared, WatchLiveSelection.read(decoded))
    }

    @Test fun legacyAbsentAndMalformedEnvelopesNeverSupplySelection() {
        assertNull(WatchLiveSelection.read(control("start")))
        assertFalse(WatchLiveSelection.hasEnvelope(control("start")))
        assertTrue(WatchLiveSelection.hasEnvelope(selected.writeTo(control("start"))))
        for (key in listOf("target", "sel_gen", "capture_account")) {
            val wire = selected.writeTo(control("start"))
            wire.remove(key)
            assertNull(key, WatchLiveSelection.read(wire))
            assertTrue(key, WatchLiveSelection.hasEnvelope(wire))
            val lone = control("start").put(key, selected.writeTo(JSONObject()).get(key))
            assertNull(key, WatchLiveSelection.read(lone))
            assertTrue(key, WatchLiveSelection.hasEnvelope(lone))
        }
        for ((key, value) in listOf("target" to "not a session", "target" to 5,
            "sel_gen" to -1, "sel_gen" to 1.5, "sel_gen" to "1", "capture_account" to account.uppercase(),
            "capture_account" to false)) {
            val wire = selected.writeTo(control("start")).put(key, value)
            assertNull(key, WatchLiveSelection.read(wire))
            assertTrue(key, WatchLiveSelection.hasEnvelope(wire))
        }
    }

    @Test fun selectedStartConflictIncludesAccountAndSameRevisionChanges() {
        assertFalse(selected.conflictsWithStart(selected))
        assertFalse(selected.conflictsWithStart(selected.copy(target = null, revision = selected.revision - 1)))
        assertTrue(selected.conflictsWithStart(selected.copy(target = null)))
        assertTrue(selected.conflictsWithStart(selected.copy(revision = selected.revision + 1)))
        assertTrue(selected.conflictsWithStart(selected.copy(account = null, revision = 0)))
    }

    private fun control(op: String) = JSONObject().put("v", 1).put("id", "control-id").put("op", op)
}
