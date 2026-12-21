package com.rumi.hermesvoice.watch

import android.media.AudioFormat
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.WakeArmInputs
import com.rumi.hermesvoice.core.wake.WakeDeviceController
import com.rumi.hermesvoice.core.wake.WakeDevicePort
import com.rumi.hermesvoice.core.wake.WakeRecognizerPort
import com.rumi.hermesvoice.core.wake.WakeTimerPort
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

internal fun checkLabHOffline() {
    checkLabHWakePort()
    // Synthetic Unicode tests the byte boundary without supplying any recognizer result.
    val bytes = "\uAC00\u1161   \n".toByteArray(Charsets.UTF_8)
    val encoded = Base64.getEncoder().encodeToString(bytes)
    val sha = labSha256(bytes)
    val nonce = "0".repeat(32)
    val approved = labSha256("watch46-public-live-v56-h:request:$nonce:none:$sha".toByteArray(Charsets.US_ASCII)).take(24)
    check(WatchLabHInput.authorized(WatchLabHMode.REQUEST, nonce, encoded, sha, approved).wakeSha == sha)
    check(runCatching { WatchLabHInput.authorized(WatchLabHMode.BARE, nonce, encoded, sha, approved) }.isFailure)
    check(labWakeText(encoded, sha).toByteArray(Charsets.UTF_8).contentEquals(bytes))
    check(runCatching { labWakeText(encoded.trimEnd('='), sha) }.isFailure)
    check(runCatching { labWakeText(encoded, "0".repeat(64)) }.isFailure)
    val invalid = byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte())
    check(runCatching { labWakeText(Base64.getEncoder().encodeToString(invalid), labSha256(invalid)) }.isFailure)

    var now = 100L
    val pcm = PublicCueFAudio(byteArrayOf(), 47_100, captureFromStartup = true) { now }
    val input = ByteBuffer.allocateDirect(PublicCueFAudio.FRAME_BYTES)
    fun zeroInput(bytesRead: Int = 0) {
        input.clear()
        while (input.hasRemaining()) input.put(0x7f.toByte())
        pcm.fill(input, AudioFormat.ENCODING_PCM_16BIT, 1, 48_000, bytesRead) { true }
        while (input.hasRemaining()) check(input.get() == 0.toByte())
    }
    fun tap(playback: Boolean, sample: Int) {
        val frame = ByteBuffer.allocate(320).order(ByteOrder.LITTLE_ENDIAN)
        repeat(160) { frame.putShort(sample.toShort()) }
        frame.flip()
        pcm.receive(playback, frame, 16, 16_000, 1, 160) { true }
    }
    zeroInput()
    repeat(3) { tap(false, 302); tap(true, 0); now += 10 }
    check(!pcm.settle { true })
    pcm.started()
    repeat(3) { tap(true, 401); now += 10 }
    check(!pcm.settle { true })
    pcm.output(true)
    check(pcm.startupPlaybackSignalFrames() == 0)
    repeat(3) { tap(true, 402) }
    zeroInput()
    now += 1_599
    check(!pcm.settle { true })
    now++
    check(pcm.settle { true })
    val report = pcm.report()
    check(report.getJSONObject("input").getInt("samples") == 0)
    check(report.getLong("zero_input_frames") == report.getLong("input_callback_frames"))
    check(report.getJSONObject("decoded").getLong("first_ms") < report.getLong("started_ms"))
    check(report.getJSONObject("playback").getLong("first_ms") < report.getLong("output_opened_ms"))
    check(pcm.startupPlaybackSignalFrames() == 3)
    val out = ByteArrayOutputStream()
    pcm.writeOutputWav(false, out)
    check(ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).getShort(44).toInt() == 302)
    check(runCatching { pcm.writeCueWav(ByteArrayOutputStream()) }.isFailure)

    val invalidInput = PublicCueFAudio(byteArrayOf(), 47_100, captureFromStartup = true) { now }
    invalidInput.fill(input, AudioFormat.ENCODING_PCM_16BIT, 1, 48_000, 1) { true }
    check(invalidInput.failure() == "input_format")
    while (input.hasRemaining()) check(input.get() == 0.toByte())
}

private fun checkLabHWakePort() {
    // Exercise the actual classification and reflection seam without any device effects.
    val pattern = "validation"
    val suffix = "Mixed   spacing?!"
    for (mode in WatchLabHMode.values()) {
        val adapter = OfflineWakePort()
        val controller = WakeDeviceController(VoiceOrigin.WATCH, adapter, adapter, adapter, { 0L },
            WatchSettings(WakeLocation.WATCH, pattern, revision = 1))
        val port = WatchLabHWakePort(controller)
        val expected = if (mode == WatchLabHMode.BARE) "" else suffix
        val heard = if (mode == WatchLabHMode.BARE) pattern else "$pattern, $suffix"
        var forwarded = 0
        val observed = port.observe(mode, expected, allowed = { true }) { forwarded++ }
        try {
            controller.onResume()
            val generation = controller.generation
            controller.onResults(generation - 1, listOf(heard), final = true)
            check(observed.classification == null)
            controller.onResults(generation, listOf(heard), final = true)
            controller.onResults(generation, listOf(heard), final = true)
            if (mode == WatchLabHMode.BARE) {
                check(adapter.scheduled == 1 && adapter.requests.isEmpty())
                check(controller.onHandoffDue(captureIdle = true))
                check(adapter.captures == 1 && observed.recognizedSha == null)
            } else {
                check(adapter.scheduled == 0 && adapter.captures == 0 && adapter.requests == listOf(suffix))
                check(observed.recognizedSha == labSha256(suffix.toByteArray(Charsets.UTF_8)))
                observed.sendRecognized(suffix)
                check(observed.refused && adapter.requests == listOf(suffix))
            }
            check(observed.classification == mode && observed.handoffs == 1 && forwarded == 1)
        } finally {
            port.restore(observed)
        }
    }
}

private class OfflineWakePort : WakeDevicePort, WakeRecognizerPort, WakeTimerPort {
    val requests = mutableListOf<String>()
    var scheduled = 0
    var captures = 0

    override fun scheduleHandoff(delayMs: Long) { scheduled++ }
    override fun sendRecognized(request: String) { requests += request }
    override fun startRequestCapture(silenceMs: Long): Boolean { captures++; return true }
    override fun windowChanged(open: Boolean) = Unit
    override fun cancelHandoff() = Unit
    override fun cancelRequestCapture(reason: String) = Unit
    override fun closed(reason: String) = Unit
    override fun available() = true
    override fun start(generation: Long) = true
    override fun release() = Unit
    override fun schedule(delayMs: Long) = Unit
    override fun cancel() = Unit
    override fun armInputs() = WakeArmInputs(true, true, true, false, true, false, true, true, 0, 0, 0, null)
}
