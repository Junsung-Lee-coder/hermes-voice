package com.rumi.hermesvoice.core.headset

import java.util.Locale

/** Class evidence supplements the audio type. A missing class is never evidence of a car or a Watch. */
object BluetoothHeadset {
    enum class DeviceClass { CAR_AUDIO, HANDSFREE, WRIST_WATCH, OTHER, UNKNOWN }
    enum class WatchBasis { CLASS, NODE, BOTH }

    data class Decision(val deviceClass: DeviceClass, val watch: WatchBasis?) {
        val excluded: Boolean get() = watch != null || deviceClass == DeviceClass.CAR_AUDIO || deviceClass == DeviceClass.HANDSFREE
    }

    private val bluetoothAddress = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")

    /** Only Bluetooth audio candidates use a class lookup or the exact, trimmed Wear node fallback. */
    fun classify(endpoint: AudioEndpoint, nodeNames: Set<String>, lookup: (String) -> DeviceClass): Decision? {
        if (endpoint.type != EndpointType.BLUETOOTH_SCO && endpoint.type != EndpointType.BLUETOOTH_A2DP &&
            endpoint.type != EndpointType.BLE_HEADSET) return null
        val address = endpoint.address.uppercase(Locale.ROOT)
        val deviceClass = if (address != "02:00:00:00:00:00" && address != "00:00:00:00:00:00" &&
            bluetoothAddress.matches(address)) lookup(address) else DeviceClass.UNKNOWN
        val byClass = deviceClass == DeviceClass.WRIST_WATCH
        val name = endpoint.name.trim()
        val byNode = name.isNotEmpty() && name in nodeNames
        return Decision(deviceClass, when {
            byClass && byNode -> WatchBasis.BOTH
            byClass -> WatchBasis.CLASS
            byNode -> WatchBasis.NODE
            else -> null
        })
    }
}
