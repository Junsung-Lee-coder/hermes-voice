package com.rumi.hermesvoice.core.voice

import com.rumi.hermesvoice.core.VoiceOrigin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A device that can play spoken audio: the Phone speaker, or the Watch node a voice request came from. */
class PlaybackTarget(val device: VoiceOrigin, val sink: PlaybackSink)

/** Phone-owned playback route. The device and its sink change together, including on Live admission. */
class PlaybackRoute {
    private var latest: PlaybackTarget? = null
    private val _device = MutableStateFlow<VoiceOrigin?>(null)

    /** The current target's device, for display; null before any voice request was accepted. */
    val device: StateFlow<VoiceOrigin?> = _device

    @Synchronized
    fun accept(target: PlaybackTarget) {
        latest = target
        _device.value = target.device
    }

    @Synchronized
    fun clear() { latest = null; _device.value = null }

    /** The current target for this account. */
    @Synchronized
    fun current(): PlaybackTarget? = latest
}

data class AutomaticReply(
    val request: VoiceTurnRequest,
    val session: String,
    val rowId: Long?,
    val messageUid: String,
    val role: com.rumi.hermesvoice.core.SpokenRole,
    val sequence: Int,
    val text: String,
    val until: Long,
    val later: Boolean,
    val headsetOnly: Boolean = false,
    val liveOutputAllowed: () -> Boolean = { true },
)

enum class AutomaticReplyResult { PLAYED, OWED, DUPLICATE, SILENT, TEXT }

interface TurnOutput {
    suspend fun reachableWatch(): PlaybackTarget? = null
    fun accepted(request: VoiceTurnRequest, route: PlaybackRoute)
    fun alreadyPlayed(reply: AutomaticReply) {}
    fun canOweLaterReplyToLive(request: VoiceTurnRequest): Boolean = false
    suspend fun deliver(reply: AutomaticReply, play: suspend (followup: Boolean, current: () -> Boolean, confirmed: () -> Unit) -> Boolean): AutomaticReplyResult
}
