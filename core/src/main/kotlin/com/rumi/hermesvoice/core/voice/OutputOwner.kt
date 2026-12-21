package com.rumi.hermesvoice.core.voice

import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.VoiceOrigin
import java.security.MessageDigest

enum class OutputActivation { LIVE_MANUAL, LIVE_WAKE, TURN, TURN_WAKE }

data class OutputOwner(val device: VoiceOrigin, val watchFingerprint: String? = null) {
    fun matches(node: String) = watchFingerprint == fingerprint(node)

    companion object {
        internal fun fingerprint(node: String): String = MessageDigest.getInstance("SHA-256")
            .digest(node.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/** One local record. Only a fingerprint of the Watch node is kept on disk. */
class OutputOwners(private val store: KeyValueStore, private val scope: () -> String?) {
    @Synchronized
    fun current(): OutputOwner? {
        val saved = store.getString(KEY)?.takeIf { it.isNotEmpty() }?.split('|') ?: return null
        val account = scope() ?: return null
        if (saved.first() != account) {
            clear()
            return null
        }
        if (saved.size != 3) return null
        val device = VoiceOrigin.values().firstOrNull { it.name == saved[1] } ?: return null
        return OutputOwner(device, saved[2].ifEmpty { null })
    }

    @Synchronized
    fun activated(device: VoiceOrigin, node: String?, kind: OutputActivation,
                  changed: (OutputOwner, OutputActivation) -> Unit = { _, _ -> }): OutputOwner? {
        val account = scope() ?: return null
        val fingerprint = if (device == VoiceOrigin.WATCH) {
            OutputOwner.fingerprint(node?.takeIf { it.isNotBlank() } ?: return null)
        } else null
        val next = OutputOwner(device, fingerprint)
        if (current() != next) {
            store.putString(KEY, "$account|${device.name}|${fingerprint.orEmpty()}")
            changed(next, kind)
        }
        return next
    }

    @Synchronized
    fun clear() = store.putString(KEY, "")
    private companion object { const val KEY = "voice_output_owner_v1" }
}
