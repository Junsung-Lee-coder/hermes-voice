package com.rumi.hermesvoice.core.headset

/**
 * One audio endpoint as Android reports it (an `AudioDeviceInfo`), kept as plain data so the policy is tested without a device.
 * [id] is Android's per-attachment device id, [type] its `AudioDeviceInfo.TYPE_*` constant, [address] the Bluetooth address
 * (blank for wired and USB). A device that is unplugged and plugged in again is a NEW endpoint (new [id]).
 */
data class AudioEndpoint(val id: Int, val type: Int, val address: String = "", val name: String = "") {
    /** The same attachment of the same device: what "still connected" means. The name is only for the user. */
    fun sameDevice(other: AudioEndpoint): Boolean = id == other.id && type == other.type && address == other.address

    /** Live may re-bind a new attachment when the platform still identifies the same physical endpoint. */
    fun samePhysicalDevice(other: AudioEndpoint): Boolean = sameDevice(other) ||
        (type == other.type && address.isNotBlank() && address == other.address)
}

/** `AudioDeviceInfo.TYPE_*` values this feature distinguishes (a Phone test pins them to the platform's constants). */
object EndpointType {
    const val BUILTIN_SPEAKER = 2
    const val WIRED_HEADSET = 3
    const val WIRED_HEADPHONES = 4
    const val BLUETOOTH_SCO = 7
    const val BLUETOOTH_A2DP = 8
    const val USB_DEVICE = 11
    const val USB_ACCESSORY = 12
    const val HEARING_AID = 23
    const val BLE_SPEAKER = 27
    const val USB_HEADSET = 22
    const val BLE_HEADSET = 26
}

/** A headset is one physical personal-listening device; its families are tried in this order when several are connected. */
enum class HeadsetFamily { WIRED, USB, BLE, BLUETOOTH }

/**
 * The classification boundary. Personal listening OUTPUT: wired headphones/headsets, USB headsets, Bluetooth A2DP/SCO and BLE
 * headsets are candidates. The Phone excludes known car audio, hands-free kits and Wear peers via
 * [HeadsetDevices.headsetExclusions]. With no class or peer evidence an A2DP sink still counts. BLE speakers,
 * generic USB audio devices, line out, HDMI, docks and built-in speakers do not count.
 * Paired but disconnected devices and input-only devices are not outputs.
 *
 * Personal INPUT: the microphone of a wired headset, a USB headset, a Bluetooth SCO link or a BLE headset. Wired headphones
 * without a microphone, and A2DP (a one-way media profile), have none.
 */
object HeadsetClassifier {
    fun outputFamily(type: Int): HeadsetFamily? = when (type) {
        EndpointType.WIRED_HEADSET, EndpointType.WIRED_HEADPHONES -> HeadsetFamily.WIRED
        EndpointType.USB_HEADSET -> HeadsetFamily.USB
        EndpointType.BLE_HEADSET -> HeadsetFamily.BLE
        EndpointType.BLUETOOTH_A2DP, EndpointType.BLUETOOTH_SCO -> HeadsetFamily.BLUETOOTH
        else -> null
    }

    fun inputFamily(type: Int): HeadsetFamily? = when (type) {
        EndpointType.WIRED_HEADSET -> HeadsetFamily.WIRED
        EndpointType.USB_HEADSET -> HeadsetFamily.USB
        EndpointType.BLE_HEADSET -> HeadsetFamily.BLE
        EndpointType.BLUETOOTH_SCO -> HeadsetFamily.BLUETOOTH
        else -> null
    }

    fun isPersonalOutput(endpoint: AudioEndpoint): Boolean = outputFamily(endpoint.type) != null

    fun isPersonalInput(endpoint: AudioEndpoint): Boolean = inputFamily(endpoint.type) != null

    /** Bluetooth input needs a bidirectional communication link (SCO / LE communication device), unlike A2DP media output. */
    fun needsCommunicationLink(endpoint: AudioEndpoint): Boolean =
        endpoint.type == EndpointType.BLUETOOTH_SCO || endpoint.type == EndpointType.BLE_HEADSET
}

/** The current audio endpoints and their changes (the Phone: `AudioManager.getDevices` and an `AudioDeviceCallback`). */
interface HeadsetDevices {
    fun outputs(): List<AudioEndpoint>

    fun inputs(): List<AudioEndpoint>

    fun isWearPeer(key: OutputKey): Boolean = false

    /** The device's own Bluetooth class says loudspeaker, hi-fi, portable audio or display. Unknown is false. */
    fun isSpeaker(key: OutputKey): Boolean = false

    /** Car kits and wearable peers excluded only from headset selection. */
    fun headsetExclusions(endpoints: List<AudioEndpoint>): Set<AudioEndpoint> = emptySet()

    /** [onChange] runs on any endpoint added or removed until the returned handle is closed. The caller closes the handle when it stops observing devices. */
    fun watch(onChange: () -> Unit): AutoCloseable

    /** The media volume the player will be heard at is 0 (and not fixed by the output): a clip would play without being heard. */
    fun mediaSilent(): Boolean = false
    fun mediaSilent(endpoint: AudioEndpoint): Boolean = HeadsetClassifier.isPersonalOutput(endpoint) && mediaSilent()
}

/** A headset as a unit: the output playback is bound to and, when it has one, the microphone of the SAME device. */
data class HeadsetUnit(val family: HeadsetFamily, val output: AudioEndpoint, val input: AudioEndpoint?)

/** How a new capture uses the headset, decided once when it starts (a later change of the setting never touches an accepted one). */
sealed class MicChoice {
    /** The setting is off or no headset is connected: the Phone's own microphone, no extra status. */
    object Normal : MicChoice()

    /** A headset is connected but supplies no usable microphone (output-only headphones, paired only). */
    data class NoHeadsetMic(val output: AudioEndpoint) : MicChoice()

    data class Headset(val input: AudioEndpoint, val output: AudioEndpoint) : MicChoice()
}

/**
 * The Phone's "Use headset" switch ([preference]) and voice playback [choice] over the live [devices].
 * With Default and the switch on, a connected personal headset takes spoken answers. The switch also
 * controls the headset microphone, buttons and tones, independently of an explicit playback choice.
 */
class HeadsetPolicy(
    private val preference: () -> Boolean,
    private val devices: HeadsetDevices,
    val choice: () -> VoiceOutput = { VoiceOutput.Default },
) {
    val enabled: Boolean get() = preference()

    /** The connected headset, or null when the setting is off or none is connected (read now: never cached). */
    fun unit(): HeadsetUnit? = if (enabled) personalUnit() else null

    /** [speakers]: whether a Bluetooth loudspeaker may count, as it always has for "Use headset". Earphones never means one. */
    private fun personalUnit(speakers: Boolean = true): HeadsetUnit? {
        val outputs = devices.outputs().filter { HeadsetClassifier.isPersonalOutput(it) && (speakers || !isSpeaker(it.outputKey())) }
        val inputs = devices.inputs().filter(HeadsetClassifier::isPersonalInput)
        val excluded = headsetExclusions(outputs + inputs)
        val preferred = (choice() as? VoiceOutput.Device)?.key?.resolve(mediaOutputs())?.takeIf { it in outputs && it !in excluded }
        val families = preferred?.let { listOfNotNull(HeadsetClassifier.outputFamily(it.type)) } ?: HeadsetFamily.values().toList()
        for (family in families) {
            val output = preferred ?: outputs.filter { it !in excluded && HeadsetClassifier.outputFamily(it.type) == family }
                .minWithOrNull(compareBy<AudioEndpoint> { if (it.type == EndpointType.BLUETOOTH_A2DP) 0 else 1 }.thenBy { it.id }) ?: continue
            val input = inputs.filter { candidate ->
                candidate !in excluded && HeadsetClassifier.inputFamily(candidate.type) == family &&
                    (family != HeadsetFamily.BLUETOOTH && family != HeadsetFamily.BLE || output.address.isBlank() || candidate.address.isBlank() || output.address == candidate.address)
            }.minByOrNull { it.id }
            return HeadsetUnit(family, output, input)
        }
        return null
    }

    fun output(): AudioEndpoint? = unit()?.output

    fun isSpeaker(key: OutputKey): Boolean = key.kind == OutputKind.BLUETOOTH && devices.isSpeaker(key)

    fun mediaOutputs(): List<AudioEndpoint> {
        val outputs = devices.outputs().filter { it.outputKind != null }
        // A physical Bluetooth device can advertise both classic and LE media profiles.
        return outputs.filterNot { it.outputKind == OutputKind.BLUETOOTH && devices.isWearPeer(it.outputKey()) }.distinctBy {
            when {
                it.outputKind == OutputKind.WIRED -> "wired"
                it.address.isBlank() || it.address.contains("XX", ignoreCase = true) -> "id/${it.id}"
                else -> "${it.outputKind}/${it.address.uppercase()}"
            }
        }
    }

    /** Settings only. Drop every possible duplicate of an active output, even if the match is ambiguous. */
    fun inactiveA2dp(active: List<AudioEndpoint>, connected: List<OutputKey>): List<OutputKey> {
        val activeKeys = active.filter { it.outputKind == OutputKind.BLUETOOTH }.map { it.outputKey() }
        return buildList {
            for (key in connected) {
                if (key.kind != OutputKind.BLUETOOTH || activeKeys.any(key::matches) || any(key::matches)) continue
                if (!devices.isWearPeer(key)) add(key)
            }
        }
    }

    fun route(): VoiceRoute {
        val endpoint = when (val selected = choice()) {
            VoiceOutput.None -> return VoiceRoute.Blocked(HeadsetText.PLAYBACK_OFF)
            VoiceOutput.Default -> output() ?: return VoiceRoute.LastDevice
            VoiceOutput.Phone -> devices.outputs().singleOrNull { it.type == EndpointType.BUILTIN_SPEAKER }
            VoiceOutput.Watch -> return VoiceRoute.Watch
            VoiceOutput.Headset -> personalUnit(speakers = false)?.output
            is VoiceOutput.Device -> selected.key.resolve(mediaOutputs())
        }
        return endpoint?.let { VoiceRoute.Bound(it) } ?: VoiceRoute.Blocked(HeadsetText.OUTPUT_MISSING)
    }

    fun privateDefault() = choice() == VoiceOutput.Default && route().privateEndpoint != null

    fun headsetSettingStillValid(previous: Boolean) = choice().explicit || previous == enabled

    fun speaksTyped() = choice().explicit

    fun speaksExtra() = choice().let { it.explicit || (it == VoiceOutput.Default && output() != null) }

    fun speaksLater(enabled: Boolean) = if (enabled) choice() != VoiceOutput.None else speaksExtra()

    fun headsetExclusions(endpoints: List<AudioEndpoint>): Set<AudioEndpoint> = devices.headsetExclusions(endpoints)

    /** Whether [binding], the headset output a playback was bound to, is still connected (the same device, not any output). */
    fun connected(binding: AudioEndpoint): Boolean = devices.outputs().any { it.sameDevice(binding) }

    fun inputConnected(binding: AudioEndpoint): Boolean = devices.inputs().any { it.sameDevice(binding) }

    fun micChoice(): MicChoice {
        val unit = unit() ?: return MicChoice.Normal
        return unit.input?.let { MicChoice.Headset(it, unit.output) } ?: MicChoice.NoHeadsetMic(unit.output)
    }

    fun watch(onChange: () -> Unit): AutoCloseable = devices.watch(onChange)
}

/** What the user is told about the microphone a recording uses (shown only when the setting is on and a headset is connected). */
object HeadsetText {
    const val HEADSET_MIC = "headset microphone"
    const val NO_HEADSET_MIC = "the headset has no microphone: using the Phone microphone"
    const val ROUTE_UNAVAILABLE = "headset microphone unavailable: using the Phone microphone"
    const val NOT_CONFIRMED = "Android did not confirm the headset microphone: using the Phone microphone"
    const val NOT_ROUTED = "the headset microphone was not selected by Android: using the Phone microphone"
    const val PERMISSION = "Bluetooth permission not granted: using the Phone microphone"
    const val LINK_TIMEOUT = "the headset microphone did not connect in time: using the Phone microphone"
    const val CALL_ACTIVE = "a call or other audio mode is active: using the Phone microphone"
    const val LOST = "The headset disconnected: the recording was ended here and sent as far as it got"
    const val PLAYBACK_OFF = "not played: voice playback is off"
    const val OUTPUT_MISSING = "not played: the selected playback device is not available"
    const val LIVE_MISSING = "Live unavailable: the selected playback device is not available"
    const val PLAYBACK_LOST = "not played: the headset disconnected"
    const val PLAYBACK_UNROUTED = "not played: Android did not route the speech to the headset"
    const val NO_HEADSET = "not played: the headset is no longer connected"
    const val VOLUME_ZERO = "not played: the media volume is 0 - raise it, then play the reply again"
    const val NO_PRIVATE_SINK = "not played: the Phone cannot play to the headset"
    const val BACKGROUND_FOCUS = "not played: Android does not let the Phone play while Hermes Voice is closed - open it, or turn on Background answers in the Phone's Settings (under Use headset), then play the reply again"

    /** [message] when it is one of the fixed, content-free playback phrases above (never any other exception text), else null. */
    fun fixedNote(message: String?): String? = message?.takeIf {
        it in setOf(PLAYBACK_OFF, OUTPUT_MISSING, PLAYBACK_LOST, PLAYBACK_UNROUTED, NO_HEADSET, VOLUME_ZERO, NO_PRIVATE_SINK, BACKGROUND_FOCUS)
    }
}
