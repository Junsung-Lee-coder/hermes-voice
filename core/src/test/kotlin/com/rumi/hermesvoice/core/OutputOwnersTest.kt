package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.voice.OutputActivation
import com.rumi.hermesvoice.core.voice.OutputOwners
import org.junit.Assert.*
import org.junit.Test

class OutputOwnersTest {
    @Test fun admissionsReportTheirKindOnlyWhenTheDeviceOrWatchChanges() {
        val owners = OutputOwners(InMemoryKeyValueStore()) { "scope" }
        val changes = mutableListOf<OutputActivation>()
        assertNull(owners.current())
        for ((index, kind) in OutputActivation.values().withIndex()) {
            val device = if (index % 2 == 0) VoiceOrigin.PHONE else VoiceOrigin.WATCH
            owners.activated(device, "watch", kind) { _, activation -> changes += activation }
            assertEquals(device, owners.current()?.device)
            owners.activated(device, "watch", kind) { _, activation -> changes += activation }
        }
        assertEquals(OutputActivation.values().toList(), changes)
        assertNull(owners.activated(VoiceOrigin.WATCH, null, OutputActivation.TURN))
        assertTrue(owners.current()!!.matches("watch"))
    }

    @Test fun restoreRetainsOnlyTheExactWatchForTheSameScope() {
        val store = InMemoryKeyValueStore()
        val before = OutputOwners(store) { "first" }
        before.activated(VoiceOrigin.WATCH, "paired-watch", OutputActivation.LIVE_WAKE)
        val restored = OutputOwners(store) { "first" }
        assertEquals(before.current(), restored.current())
        assertTrue(restored.current()!!.matches("paired-watch"))
        assertFalse(restored.current()!!.matches("another-watch"))
        assertFalse(store.getString("voice_output_owner_v1")!!.contains("paired-watch"))
    }

    @Test fun scopeChangeAndSignOutClearTheStoredOwner() {
        var scope: String? = "first"
        val store = InMemoryKeyValueStore()
        val owners = OutputOwners(store) { scope }
        owners.activated(VoiceOrigin.PHONE, null, OutputActivation.TURN)
        scope = "second"
        assertNull(owners.current())
        scope = "first"
        assertNull(owners.current())
        owners.activated(VoiceOrigin.PHONE, null, OutputActivation.LIVE_MANUAL)
        scope = null
        owners.clear() // Sign-out clears the record even when the account is unavailable.
        assertNull(owners.current())
        scope = "first"
        assertNull(owners.current())
    }

    @Test fun transientMissingScopeKeepsTheStoredOwner() {
        var scope: String? = "first"
        val store = InMemoryKeyValueStore()
        val owners = OutputOwners(store) { scope }
        val saved = owners.activated(VoiceOrigin.WATCH, "watch", OutputActivation.TURN)
        scope = null
        assertNull(owners.current())
        scope = "first"
        assertEquals(saved, OutputOwners(store) { scope }.current())
    }
}
