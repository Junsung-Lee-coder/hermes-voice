package com.rumi.hermesvoice.watch

import com.rumi.hermesvoice.core.settings.WakePhrasePatterns
import com.rumi.hermesvoice.core.wake.WakeDeviceController
import com.rumi.hermesvoice.core.wake.WakeDevicePort
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.Base64

internal enum class WatchLabHMode(val arg: String) {
    BARE("bare"), REQUEST("request");

    val cueSha get() = if (this == BARE) PUBLIC_CUE_SHA else "none"
}

internal const val PUBLIC_CUE_SHA = "bb2e15de95d80e1c06533b7c030c3c8ac9a290b8bd374889703f1d9b4c2847b9"

internal enum class WatchLabReceiptTrial(val id: String, val optIn: String) {
    H("v56-h", "watch46_public_cue_h_once"),
    J("v67-j", "watch46_public_cue_j_once"),
    M("v70-m", "watch46_public_cue_m_once"),
    P("v72-p", "watch46_public_cue_p_once"),
    Q("v84-q", "watch84_public_cue_q_once");

    val pinnedSlots get() = this == M || this == P
    val targetVersion get() = if (this == Q) 88L else 46L

    fun allows(slot: WatchLabMSlot) = this == M || (this == P && slot == WatchLabMSlot.RECALL)

    fun cacheSlot(suffix: String) = "watch-public-cue-$id-$suffix"
}

internal class WatchLabHInput private constructor(
    val mode: WatchLabHMode,
    val text: String,
    val wakeSha: String,
    private val nonce: String,
    val trial: WatchLabReceiptTrial,
    val slot: String,
    val cueSha: String,
) {
    fun expectedRequest(patterns: String?): String {
        val request = WakePhrasePatterns.leadingRequest(patterns, text)
        check(request != null && request.isBlank() == (mode == WatchLabHMode.BARE)) {
            "H transcript does not match the requested wake mode under the current settings"
        }
        return request
    }

    fun claimNonce(cache: File) {
        val root = File(cache, trial.cacheSlot("nonces"))
        root.mkdir()
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) { "H nonce storage unavailable" }
        check(File(root, nonce).createNewFile()) { "H operator nonce was already used" }
    }

    fun evidenceDirectory(cache: File): File {
        val slotDirectory = File(cache, trial.cacheSlot(slot))
        return if (trial == WatchLabReceiptTrial.Q) File(slotDirectory, nonce) else slotDirectory
    }

    companion object {
        fun authorized(
            mode: WatchLabHMode, nonce: String, encoded: String?, wakeSha: String?, approval: String?,
            trial: WatchLabReceiptTrial = WatchLabReceiptTrial.H,
            mSlot: WatchLabMSlot? = null,
        ): WatchLabHInput {
            check(nonce.matches(Regex("[0-9a-f]{32}"))) { "Operator nonce missing or malformed" }
            check(trial.pinnedSlots == (mSlot != null) && (mSlot == null || trial.allows(mSlot)))
            check(mSlot == null || (mSlot.mode == mode && mSlot.wakeSha == wakeSha)) {
                "Trial requires the pinned verified wake receipt bytes"
            }
            val slot = mSlot?.arg ?: mode.arg
            val cueSha = mSlot?.cueSha ?: mode.cueSha
            val text = labWakeText(encoded, wakeSha)
            val domain = "watch46-public-live-${trial.id}:$slot:$nonce:$cueSha:$wakeSha"
            check(approval == labSha256(domain.toByteArray(Charsets.US_ASCII)).take(24)) { "H approval hash mismatch" }
            return WatchLabHInput(mode, text, checkNotNull(wakeSha), nonce, trial, slot, cueSha)
        }
    }
}

internal fun labSha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 255) }

internal fun labWakeText(encoded: String?, sha: String?): String {
    check(encoded != null && encoded.length in 4..1_368 && sha != null && sha.matches(Regex("[0-9a-f]{64}"))) {
        "H transcript extras missing or malformed"
    }
    // Keep decoder exception text out of instrumentation output.
    val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    check(bytes != null && bytes.size in 1..1_024 && Base64.getEncoder().encodeToString(bytes) == encoded) {
        "H transcript base64 is not canonical or is out of bounds"
    }
    check(labSha256(bytes) == sha) { "H transcript digest mismatch" }
    val text = runCatching {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()
    check(text != null && text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HANGUL }) {
        "H transcript must be valid Korean UTF-8"
    }
    return text
}

/** Main-thread observer on the production port. Forward the actual handoff, including its claim. */
internal class WatchLabHHandoff(
    private val original: WakeDevicePort,
    private val mode: WatchLabHMode,
    private val expected: String,
    private val allowed: () -> Boolean,
    private val forwarded: () -> Unit,
) : WakeDevicePort by original {
    var classification: WatchLabHMode? = null
        private set
    var handoffs = 0
        private set
    var recognizedSha: String? = null
        private set
    var refused = false
        private set

    override fun scheduleHandoff(delayMs: Long) {
        if (accept(WatchLabHMode.BARE)) original.scheduleHandoff(delayMs)
    }

    override fun startRequestCapture(silenceMs: Long) = startRequestCapture(silenceMs, null)

    override fun startRequestCapture(silenceMs: Long, claimId: String?): Boolean {
        if (!checkHandoff(classification == WatchLabHMode.BARE && handoffs == 0 && allowed())) return false
        handoffs++
        return original.startRequestCapture(silenceMs, claimId).also { if (it) forwarded() }
    }

    override fun sendRecognized(request: String) = sendRecognized(request, null)

    override fun sendRecognized(request: String, claimId: String?) {
        if (!accept(WatchLabHMode.REQUEST) || !checkHandoff(request == expected)) return
        handoffs++
        recognizedSha = labSha256(request.toByteArray(Charsets.UTF_8))
        original.sendRecognized(request, claimId)
        forwarded()
    }

    private fun accept(kind: WatchLabHMode): Boolean {
        val first = classification == null
        if (first) classification = kind
        return checkHandoff(first && mode == kind && allowed())
    }

    private fun checkHandoff(ok: Boolean): Boolean {
        if (!ok) refused = true
        return ok && !refused
    }
}

/** The pinned Watch46 controller has no public observer for its request handoff. */
internal class WatchLabHWakePort(private val controller: WakeDeviceController) {
    private val field = WakeDeviceController::class.java.getDeclaredField("port").apply { isAccessible = true }
    private val original = field.get(controller) as WakeDevicePort

    fun observe(mode: WatchLabHMode, expected: String, allowed: () -> Boolean, forwarded: () -> Unit): WatchLabHHandoff {
        check(field.get(controller) === original) { "H wake port already occupied" }
        val observer = WatchLabHHandoff(original, mode, expected, allowed, forwarded)
        field.set(controller, observer)
        check(field.get(controller) === observer) { "H wake port could not be observed" }
        return observer
    }

    fun restore(observer: WatchLabHHandoff) {
        check(field.get(controller) === observer) { "H wake port changed during trial" }
        field.set(controller, original)
        check(field.get(controller) === original) { "H wake port restoration failed" }
    }
}
