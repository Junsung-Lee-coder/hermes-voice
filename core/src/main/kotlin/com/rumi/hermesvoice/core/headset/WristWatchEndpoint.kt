package com.rumi.hermesvoice.core.headset

import java.util.Locale

object WristWatchEndpoint {
    enum class Basis { CLASS, NODE, BOTH }

    private val bluetoothAddress = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")

    /** [isWristWatch] returns false when the platform cannot read the Bluetooth class. Node names are cached and trimmed. */
    fun basis(endpoint: AudioEndpoint, nodeNames: Set<String>, isWristWatch: (String) -> Boolean): Basis? {
        if (endpoint.type != EndpointType.BLUETOOTH_SCO && endpoint.type != EndpointType.BLUETOOTH_A2DP &&
            endpoint.type != EndpointType.BLE_HEADSET) return null
        val address = endpoint.address.uppercase(Locale.ROOT)
        val byClass = address != "02:00:00:00:00:00" && address != "00:00:00:00:00:00" &&
            bluetoothAddress.matches(address) && isWristWatch(address)
        val name = endpoint.name.trim()
        val byNode = name.isNotEmpty() && name in nodeNames
        return when {
            byClass && byNode -> Basis.BOTH
            byClass -> Basis.CLASS
            byNode -> Basis.NODE
            else -> null
        }
    }
}
