package com.rumi.hermesvoice.core.headset

import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import org.json.JSONObject

enum class OutputKind { BLUETOOTH, USB, WIRED }

data class OutputKey(val kind: OutputKind, val address: String, val name: String) {
    fun resolve(outputs: List<AudioEndpoint>): AudioEndpoint? = outputs.singleOrNull {
        it.outputKind == kind && matches(it.outputKey())
    }

    /** A masked address may match several devices. Only [resolve] decides whether one can play. */
    fun matches(other: OutputKey): Boolean = kind == other.kind && when (kind) {
        OutputKind.WIRED -> true
        OutputKind.USB -> name.isNotBlank() && name == other.name
        OutputKind.BLUETOOTH -> when {
            address.isBlank() || other.address.isBlank() -> name.isNotBlank() && name == other.name
            else -> matchesAddress(address, other.address)
        }
    }

    private fun matchesAddress(a: String, b: String): Boolean {
        if (a.equals(b, ignoreCase = true)) return true
        val left = a.uppercase().split(':')
        val right = b.uppercase().split(':')
        return left.size == 6 && right.size == 6 && left.zip(right).all { (x, y) ->
            x.length == 2 && y.length == 2 && (x == y || x == "XX" || y == "XX")
        }
    }
}

val AudioEndpoint.outputKind: OutputKind? get() = when (type) {
    EndpointType.BLUETOOTH_A2DP, EndpointType.BLE_HEADSET, EndpointType.BLE_SPEAKER, EndpointType.HEARING_AID -> OutputKind.BLUETOOTH
    EndpointType.USB_HEADSET, EndpointType.USB_DEVICE, EndpointType.USB_ACCESSORY -> OutputKind.USB
    EndpointType.WIRED_HEADSET, EndpointType.WIRED_HEADPHONES -> OutputKind.WIRED
    else -> null
}

fun AudioEndpoint.outputKey() = OutputKey(requireNotNull(outputKind), address, name)

sealed class VoiceOutput {
    object None : VoiceOutput()
    object Default : VoiceOutput()
    object Phone : VoiceOutput()
    object Watch : VoiceOutput()
    object Headset : VoiceOutput()
    data class Device(val key: OutputKey) : VoiceOutput()

    val explicit get() = this != Default && this != None
    val needsBluetooth get() = this == Headset || (this is Device && key.kind == OutputKind.BLUETOOTH)
    val requiresExternal get() = this == Headset || this is Device

    fun effective(settings: WatchSettings) = settings.copy(
        phoneLiveEnabled = settings.phoneLiveEnabled && this != None && this != Watch,
        watchLiveEnabled = settings.watchLiveEnabled && this != None && this != Phone,
    )

    fun encode(): String = when (this) {
        None -> "none"
        Default -> "default"
        Phone -> "phone"
        Watch -> "watch"
        Headset -> "headset"
        is Device -> JSONObject().put("kind", key.kind.name).put("address", key.address).put("name", key.name).toString()
    }

    companion object {
        fun parse(raw: String?): VoiceOutput = when (raw) {
            "none" -> None
            "phone" -> Phone
            "watch" -> Watch
            "headset" -> Headset
            null, "default" -> Default
            else -> runCatching {
                val json = JSONObject(raw)
                Device(OutputKey(OutputKind.valueOf(json.get("kind") as String), json.get("address") as String, json.get("name") as String))
            }.getOrDefault(Default)
        }
    }
}

sealed class VoiceRoute {
    object LastDevice : VoiceRoute()
    object Watch : VoiceRoute()
    data class Bound(val endpoint: AudioEndpoint) : VoiceRoute()
    data class Blocked(val note: String) : VoiceRoute()

    val privateEndpoint get() = (this as? Bound)?.endpoint?.takeUnless { it.type == EndpointType.BUILTIN_SPEAKER }
    fun device(last: VoiceOrigin?): VoiceOrigin? = when (this) {
        LastDevice -> last
        Watch -> VoiceOrigin.WATCH
        is Bound -> VoiceOrigin.PHONE
        is Blocked -> null
    }
}
