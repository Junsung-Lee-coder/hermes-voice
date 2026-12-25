package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.EndpointType
import com.rumi.hermesvoice.core.headset.HeadsetDevices
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.MicChoice
import com.rumi.hermesvoice.core.headset.BluetoothHeadset
import com.rumi.hermesvoice.core.headset.BluetoothHeadset.DeviceClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WristWatchHeadsetPolicyTest {
    private val watchAddress = "AA:BB:CC:00:00:07"
    private val watchOutput = AudioEndpoint(7, EndpointType.BLUETOOTH_A2DP, watchAddress, "Galaxy Watch")
    private val watchInput = watchOutput.copy(id = 8, type = EndpointType.BLUETOOTH_SCO)

    private fun policy(
        outputs: List<AudioEndpoint> = listOf(watchOutput),
        inputs: List<AudioEndpoint> = listOf(watchInput),
        nodes: Set<String> = emptySet(),
        enabled: Boolean = true,
        isWristWatch: (String) -> Boolean = { false }
    ): HeadsetPolicy = HeadsetPolicy({ enabled }, object : HeadsetDevices {
        override fun outputs() = outputs
        override fun inputs() = inputs
        override fun watch(onChange: () -> Unit) = AutoCloseable {}
        override fun headsetExclusions(endpoints: List<AudioEndpoint>) = endpoints
            .filter { endpoint ->
                BluetoothHeadset.classify(endpoint, nodes) { if (isWristWatch(it)) DeviceClass.WRIST_WATCH else DeviceClass.UNKNOWN }?.excluded == true
            }.toSet()
    })

    @Test fun wristWatchClassExcludesItsOutputAndItsMicrophone() {
        val p = policy { it == watchAddress }
        assertNull(p.unit())
        assertNull(p.output())
        assertEquals(MicChoice.Normal, p.micChoice())
        val earbuds = Gear.a2dp.copy(address = "")
        assertEquals(MicChoice.NoHeadsetMic(earbuds), policy(outputs = listOf(earbuds)) { it == watchAddress }.micChoice())
    }

    @Test fun exactTrimmedWearNodeNameExcludesBluetoothButKeepsWiredOutput() {
        val nodes = setOf("Galaxy Watch")
        val ble = watchOutput.copy(type = EndpointType.BLE_HEADSET, name = " Galaxy Watch ")
        assertNull(policy(outputs = listOf(ble), nodes = nodes).output())
        val wired = Gear.wiredHeadset.copy(name = ble.name)
        assertEquals(wired, policy(outputs = listOf(wired), nodes = nodes).output())
        val similar = ble.copy(name = "galaxy watch")
        assertEquals(similar, policy(outputs = listOf(similar), nodes = nodes).output())
    }

    @Test fun realEarbudsKeepTheirOutputAndMicrophone() {
        val p = policy(listOf(Gear.a2dp, Gear.scoOut), listOf(Gear.scoIn)) { it == watchAddress }
        assertEquals(Gear.a2dp, p.output())
        assertEquals(MicChoice.Headset(Gear.scoIn, Gear.a2dp), p.micChoice())
    }

    @Test fun earbudsWinWhenTheWatchWouldOtherwiseSortFirst() {
        val p = policy(listOf(watchOutput, Gear.a2dp), listOf(watchInput, Gear.scoIn), setOf("Galaxy Watch"))
        assertEquals(Gear.a2dp, p.output())
        assertEquals(MicChoice.Headset(Gear.scoIn, Gear.a2dp), p.micChoice())
    }

    @Test fun unknownBluetoothClassLeavesTheEndpointEligibleWithoutNodeEvidence() {
        assertEquals(watchOutput, policy().output())
        assertEquals(MicChoice.Headset(watchInput, watchOutput), policy().micChoice())
    }

    @Test fun hiddenOrInvalidAddressesCanOnlyMatchByNodeName() {
        for (address in listOf("", "02:00:00:00:00:00", "00:00:00:00:00:00", "redacted")) {
            val masked = watchOutput.copy(address = address)
            assertNull(BluetoothHeadset.classify(masked, emptySet()) { error("Bluetooth class lookup") }?.watch)
            assertEquals(BluetoothHeadset.WatchBasis.NODE, BluetoothHeadset.classify(masked, setOf("Galaxy Watch")) { error("Bluetooth class lookup") }?.watch)
        }
        assertNull(BluetoothHeadset.classify(watchOutput.copy(name = " "), setOf("")) { DeviceClass.OTHER }?.watch)
    }

    @Test fun useHeadsetOffReturnsNormalEvenWithEligibleEarbuds() {
        val p = policy(outputs = listOf(watchOutput, Gear.a2dp), enabled = false) { error("Classification with Use headset off") }
        assertNull(p.unit())
        assertNull(p.output())
        assertEquals(MicChoice.Normal, p.micChoice())
    }
}
