package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.headset.*
import com.rumi.hermesvoice.core.settings.AppSettings
import org.junit.Assert.*
import org.junit.Test

class VoiceOutputTest {
    private val device = VoiceOutput.Device(Gear.a2dp.outputKey())
    private val choices = listOf(VoiceOutput.None, VoiceOutput.Phone, VoiceOutput.Watch, VoiceOutput.Headset, device, VoiceOutput.Default)

    @Test fun choiceIsLocalAndTheLiveProjectionNeverReplacesEitherPreference() {
        val store = InMemoryKeyValueStore()
        val settings = AppSettings(store)
        assertEquals(VoiceOutput.Default, settings.voiceOutput)
        for (raw in listOf("newer", "", "{", "{}", """{"kind":"USB","address":"","name":7}""")) {
            store.putString("voice_output", raw)
            assertEquals(VoiceOutput.Default, settings.voiceOutput)
        }
        for (phone in listOf(false,true)) for (watch in listOf(false,true)) {
            settings.saveWatchSettings(settings.watchSettings().copy(phoneLiveEnabled = phone, watchLiveEnabled = watch))
            for (choice in choices) {
                val before = settings.watchSettingsRevision
                settings.voiceOutput = choice
                assertEquals(choice, AppSettings(store).voiceOutput)
                val effective = settings.effectiveWatchSettings()
                assertTrue(effective.revision > before)
                assertFalse(effective.toJson().contains(device.key.address))
                assertEquals(phone && choice !in listOf(VoiceOutput.None, VoiceOutput.Watch), effective.phoneLiveEnabled)
                assertEquals(watch && choice !in listOf(VoiceOutput.None, VoiceOutput.Phone), effective.watchLiveEnabled)
                settings.savePrivateAudio(false)
                settings.saveWatchSettings(settings.watchSettings().copy(wakePatterns = "hey"))
                assertEquals(phone, settings.watchSettings().phoneLiveEnabled)
                assertEquals(watch, settings.watchSettings().watchLiveEnabled)
            }
        }
    }

    @Test fun aTransferredSettingsStoreCannotSelectAnOutputOnAnotherPhone() {
        val shared = InMemoryKeyValueStore()
        val local = InMemoryKeyValueStore()
        AppSettings(shared, local).voiceOutput = device
        assertEquals(device, AppSettings(shared, local).voiceOutput)
        assertEquals(VoiceOutput.Default, AppSettings(shared, InMemoryKeyValueStore()).voiceOutput)
        assertNull(shared.getString("voice_output"))
    }

    @Test fun identicalMaskedAddressesAreNotProofOfOnePhysicalDevice() {
        val masked = Gear.a2dp.copy(address = "XX:XX:XX:XX:00:01")
        val devices = FakeDevices(listOf(masked, masked.copy(id = 77)))
        val policy = HeadsetPolicy({ true }, devices) { device }
        assertEquals(2, policy.mediaOutputs().size)
        assertTrue(policy.route() is VoiceRoute.Blocked)
    }

    @Test fun bluetoothIdentitySurvivesReattachmentAndMaskingButRejectsAmbiguity() {
        val key = device.key
        val other = Gear.a2dp.copy(id = 9, address = "11:22:33:44:00:01")
        val current = Gear.a2dp.copy(id = 123, name = "renamed")
        val masked = Gear.a2dp.copy(id = 82, address = "XX:XX:XX:XX:00:01")
        assertEquals(current, key.resolve(listOf(current, other)))
        assertEquals(masked, key.resolve(listOf(masked)))
        assertNull(key.resolve(listOf(other)))
        assertNull(masked.outputKey().resolve(listOf(current, other)))
        assertNull(key.resolve(listOf(masked, current)))
        assertEquals(other, key.copy(address = "").resolve(listOf(other)))
        assertNull(key.copy(address = "").resolve(listOf(other, Gear.a2dp)))
        assertNull(key.resolve(listOf(other.copy(address = "XX:XX:XX:XX:00:02"))))
    }

    @Test fun connectedA2dpProfilesDoNotMakeInactiveDevicesRoutable() {
        val first = Gear.a2dp
        val second = first.copy(id = 72, address = "11:22:33:44:55:66")
        val devices = FakeDevices(listOf(first))
        val selected = VoiceOutput.Device(second.outputKey())
        val policy = HeadsetPolicy({ true }, devices) { selected }
        val profiles = listOf(first.outputKey(), second.outputKey(), second.outputKey())
        assertEquals(listOf(second.outputKey()), policy.inactiveA2dp(policy.mediaOutputs(), profiles))
        assertEquals(VoiceRoute.Blocked(HeadsetText.OUTPUT_MISSING), policy.route())
        assertTrue(policy.speaksExtra())
        devices.connect(second)
        assertEquals(listOf(first.outputKey()), policy.inactiveA2dp(policy.mediaOutputs(), profiles))
        assertEquals(VoiceRoute.Bound(second), policy.route())
    }

    @Test fun ambiguousActiveMatchesAndWearPeersNeverAddProfileRows() {
        val first = Gear.a2dp.outputKey()
        val second = first.copy(address = "11:22:33:44:00:01")
        val peer = first.copy(address = "01:22:33:44:55:66", name = "Wear")
        val speaker = first.copy(address = "00:11:22:33:44:55", name = "Speaker")
        val profiles = listOf(first, second, peer, speaker)
        val devices = object : HeadsetDevices by FakeDevices() {
            override fun isWearPeer(key: OutputKey) = key == peer
        }
        val policy = HeadsetPolicy({ false }, devices)
        for (active in listOf(Gear.a2dp.copy(address = "XX:XX:XX:XX:00:01", name = "renamed"), Gear.a2dp.copy(address = ""))) {
            assertEquals(listOf(speaker), policy.inactiveA2dp(listOf(active), profiles))
        }
        assertEquals(listOf(first, second, speaker), policy.inactiveA2dp(emptyList(), profiles))
        assertTrue(policy.inactiveA2dp(listOf(Gear.a2dp), listOf(first.copy(address = ""))).isEmpty())
    }

    @Test fun mediaListExcludesWearAndScoAndGroupsProfilesAndWiredJacks() {
        val usb = Gear.usbOut.copy(id = 6, type = EndpointType.USB_DEVICE, address = "new")
        val peer = Gear.a2dp.copy(id = 42, address = "watch")
        val second = Gear.a2dp.copy(id = 78, address = "other")
        val expected = listOf(Gear.a2dp, second, Gear.bleSpeaker, Gear.hearingAid, Gear.wiredHeadphones, usb, Gear.carA2dp)
        val devices = object : HeadsetDevices by FakeDevices(expected + listOf(Gear.speaker, Gear.scoOut, peer,
            Gear.wiredHeadset, Gear.a2dp.copy(id = 8, type = EndpointType.BLE_HEADSET))) {
            override fun isWearPeer(key: OutputKey) = key == peer.outputKey()
        }
        val media = HeadsetPolicy({ false }, devices).mediaOutputs()
        assertEquals(expected, media)
        assertEquals(usb, Gear.usbOut.outputKey().resolve(media))
        assertNull(usb.outputKey().resolve(media + Gear.usbOut))
        assertEquals(Gear.wiredHeadphones, Gear.wiredHeadset.outputKey().resolve(media))
    }

    @Test fun earphonesNeverMeansABluetoothSpeakerButItsNameAndTheOldDefaultStillReachIt() {
        val speaker = Gear.a2dp.copy(id = 81, address = "00:11:22:33:44:55", name = "Speaker")
        val raw = FakeDevices(listOf(Gear.speaker, speaker))
        val devices = object : HeadsetDevices by raw { override fun isSpeaker(key: OutputKey) = key == speaker.outputKey() }
        fun policy(headset: Boolean, choice: VoiceOutput) = HeadsetPolicy({ headset }, devices) { choice }
        for (headset in listOf(false, true)) {
            assertEquals(VoiceRoute.Blocked(HeadsetText.OUTPUT_MISSING), policy(headset, VoiceOutput.Headset).route())
            assertEquals(VoiceRoute.Bound(speaker), policy(headset, VoiceOutput.Device(speaker.outputKey())).route())
        }
        assertEquals("Use headset with Default is unchanged", VoiceRoute.Bound(speaker), policy(true, VoiceOutput.Default).route())
        raw.connect(speaker, Gear.a2dp)
        assertEquals(VoiceRoute.Bound(Gear.a2dp), policy(false, VoiceOutput.Headset).route())
        assertTrue(policy(false, VoiceOutput.Headset).isSpeaker(speaker.outputKey()))
        assertFalse(policy(false, VoiceOutput.Headset).isSpeaker(Gear.a2dp.outputKey()))
    }

    @Test fun routeAndConsentAreIndependentForEveryChoice() {
        val devices = FakeDevices()
        for (enabled in listOf(false,true)) for (connected in listOf(false,true)) for (choice in choices) {
            if (connected) devices.connect(Gear.a2dp, Gear.wiredHeadset) else devices.disconnectAll()
            val p = HeadsetPolicy({ enabled }, devices) { choice }
            val expected = when (choice) {
                VoiceOutput.Default -> if (enabled && connected) VoiceRoute.Bound(Gear.wiredHeadset) else VoiceRoute.LastDevice
                VoiceOutput.None -> VoiceRoute.Blocked(HeadsetText.PLAYBACK_OFF)
                VoiceOutput.Phone -> VoiceRoute.Bound(Gear.speaker)
                VoiceOutput.Watch -> VoiceRoute.Watch
                else -> if (connected) VoiceRoute.Bound(if (choice == device) Gear.a2dp else Gear.wiredHeadset)
                    else VoiceRoute.Blocked(HeadsetText.OUTPUT_MISSING)
            }
            assertEquals(expected, p.route())
            val explicit = choice !in listOf(VoiceOutput.Default, VoiceOutput.None)
            assertEquals(explicit, choice.explicit)
            assertEquals(explicit, p.speaksTyped())
            assertEquals(explicit || (choice == VoiceOutput.Default && enabled && connected), p.speaksExtra())
            for (later in listOf(false, true)) {
                assertEquals(explicit || (choice == VoiceOutput.Default && (later || enabled && connected)), p.speaksLater(later))
            }
            if (connected && enabled && choice == device) assertEquals(Gear.a2dp, p.unit()?.output)
        }
    }

    @Test fun aNamedSpeakerEnablesRepliesWithoutBecomingTheMicrophone() {
        val p = HeadsetPolicy({ true }, FakeDevices(listOf(Gear.a2dp, Gear.bleSpeaker))) { VoiceOutput.Device(Gear.bleSpeaker.outputKey()) }
        assertEquals(Gear.bleSpeaker, p.route().privateEndpoint)
        assertEquals(Gear.a2dp, p.output())
        assertTrue(p.speaksExtra())
    }
}
