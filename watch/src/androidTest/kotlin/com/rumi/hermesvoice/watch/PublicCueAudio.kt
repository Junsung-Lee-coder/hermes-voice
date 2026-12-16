package com.rumi.hermesvoice.watch

import android.media.AudioFormat
import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.min

/** The audio callbacks use this state after SDK mute. No WebRTC calls or pacing sleeps under its monitor. */
internal class PublicCueAudio(private val cue: ByteArray, private val deadlineMs: Long) {
    private val zero = ByteArray(FRAME_BYTES)
    private val beganMs = SystemClock.elapsedRealtime()
    private var lastFrameNs = 0L
    private var startedMs: Long? = null
    private var outputOpenedMs: Long? = null
    private var cueBeganMs: Long? = null
    private var cueEndedMs: Long? = null
    private var stoppedMs: Long? = null
    private var output = false
    private var muted = false
    private var paused = false
    private var failure: String? = null
    private var preroll = 0
    private var cursor = 0
    private var inputCallbackFrames = 0L
    private var providerInputMs: Long? = null
    private val injected = Levels()
    private var silentFrames = 0L
    private val decoded = PcmSink()
    private val playback = PcmSink()

    @Synchronized fun started() {
        if (stoppedMs == null && startedMs == null) startedMs = SystemClock.elapsedRealtime()
    }

    @Synchronized fun output(enabled: Boolean) {
        output = enabled
        if (enabled && outputOpenedMs == null) outputOpenedMs = SystemClock.elapsedRealtime()
        if (!enabled) gateClosed("output_lost")
    }

    @Synchronized fun mute(enabled: Boolean) {
        muted = enabled
        if (enabled) gateClosed("muted")
    }

    @Synchronized fun focusPaused(enabled: Boolean) {
        paused = enabled
        if (enabled) gateClosed("focus_paused")
    }

    private fun gateClosed(reason: String) {
        preroll = 0
        if (cursor > 0 && stoppedMs == null) revoke(reason)
    }

    @Synchronized fun stop() {
        if (stoppedMs == null) stoppedMs = SystemClock.elapsedRealtime()
    }

    @Synchronized fun revoke(reason: String) {
        if (failure == null) failure = reason
        stop()
    }

    @Synchronized fun stopFromRuntime() {
        if (stoppedMs == null) revoke("runtime_silenced")
    }

    @Synchronized fun failure() = failure
    @Synchronized fun stopped() = stoppedMs != null
    @Synchronized fun sessionStarted() = startedMs != null
    @Synchronized fun cueComplete() = cueEndedMs != null

    // One real 10 ms interval between callbacks, with no catch-up burst after a scheduling stall.
    // The pinned ADM skips AudioRecord.read when disabled, so this callback must pace even zeros.
    fun fill(
        buffer: ByteBuffer, format: Int, channels: Int, rate: Int, bytesRead: Int,
        authorized: () -> Boolean,
    ): Long {
        val due = synchronized(this) { lastFrameNs + FRAME_NS }
        var nowNs = System.nanoTime()
        while (due - nowNs > 0 && !Thread.currentThread().isInterrupted) {
            LockSupport.parkNanos(due - nowNs)
            nowNs = System.nanoTime()
        }
        return synchronized(this) {
            buffer.clear()
            if (stoppedMs == null) inputCallbackFrames++
            if (stoppedMs != null) {
                while (buffer.hasRemaining()) buffer.put(0.toByte())
            } else if (buffer.capacity() != FRAME_BYTES || format != AudioFormat.ENCODING_PCM_16BIT ||
                channels != 1 || rate != RATE || bytesRead != 0
            ) {
                while (buffer.hasRemaining()) buffer.put(0.toByte())
                revoke("input_format")
            } else {
                buffer.put(zero)
                if (Thread.currentThread().isInterrupted) revoke("input_interrupted")
                if (open(authorized) && cursor < cue.size && preroll++ >= PREROLL_FRAMES) {
                    if (cursor == 0) cueBeganMs = SystemClock.elapsedRealtime()
                    val count = min(FRAME_BYTES, cue.size - cursor)
                    buffer.position(0)
                    buffer.put(cue, cursor, count)
                    injected.add(ByteBuffer.wrap(cue, cursor, count), SystemClock.elapsedRealtime())
                    cursor += count
                    if (cursor == cue.size) cueEndedMs = SystemClock.elapsedRealtime()
                } else {
                    silentFrames++
                }
            }
            buffer.position(0)
            System.nanoTime().also { lastFrameNs = it }
        }
    }

    private fun open(authorized: () -> Boolean): Boolean {
        if (stoppedMs != null || startedMs == null || !output || muted || paused) return false
        if (SystemClock.elapsedRealtime() >= deadlineMs) {
            revoke("deadline")
            return false
        }
        if (!runCatching(authorized).getOrDefault(false)) {
            revoke("authority_lost")
            return false
        }
        return true
    }

    @Synchronized fun receive(
        fromPlayback: Boolean, pcm: ByteBuffer, bits: Int, rate: Int, channels: Int, frames: Int,
        authorized: () -> Boolean,
    ) {
        if (cursor == 0 || !open(authorized)) return
        val sink = if (fromPlayback) playback else decoded
        sink.add(pcm, bits, rate, channels, frames, SystemClock.elapsedRealtime())
    }

    @Synchronized fun providerInputReceived(authorized: () -> Boolean) {
        if (providerInputMs == null && injected.signalFrames > 0 && open(authorized)) {
            providerInputMs = SystemClock.elapsedRealtime()
        }
    }

    @Synchronized fun responseSettled(now: Long): Boolean {
        val end = cueEndedMs ?: return false
        val lastSound = maxOf(decoded.levels.lastSoundMs, playback.levels.lastSoundMs, end)
        return providerInputMs != null && now - end >= 2_000 && now - lastSound >= 1_600 &&
            decoded.levels.signalFrames >= 3 && playback.levels.signalFrames >= 3
    }

    @Synchronized fun report(): JSONObject = JSONObject()
        .put("rate_hz", RATE).put("frame_ms", 10).put("preroll_frames", PREROLL_FRAMES)
        .put("started_ms", relative(startedMs)).put("output_opened_ms", relative(outputOpenedMs))
        .put("cue_begin_ms", relative(cueBeganMs))
        .put("cue_end_ms", relative(cueEndedMs)).put("stopped_ms", relative(stoppedMs))
        .put("input_callback_frames", inputCallbackFrames).put("provider_input_ms", relative(providerInputMs))
        .put("muted", muted).put("focus_paused", paused).put("output_enabled", output)
        .put("failure", failure ?: JSONObject.NULL).put("zero_input_frames", silentFrames)
        .put("input", injected.report(beganMs))
        .put("decoded", decoded.report(beganMs)).put("playback", playback.report(beganMs))

    @Synchronized fun writeWav(fromPlayback: Boolean, out: OutputStream) {
        check(stoppedMs != null && failure == null && cueEndedMs != null)
        val sink = if (fromPlayback) playback else decoded
        sink.writeWav(out)
    }

    private fun relative(ms: Long?): Any = ms?.minus(beganMs) ?: JSONObject.NULL

    private class Levels {
        var samples = 0L
        var peak = 0
        var sumAbs = 0L
        var sumSquares = 0L
        var firstMs = 0L
        var lastMs = 0L
        var lastSoundMs = 0L
        var signalFrames = 0

        fun add(input: ByteBuffer, now: Long) {
            val pcm = input.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val count = pcm.remaining() / 2
            if (samples == 0L) firstMs = now
            lastMs = now
            var frameAbs = 0L
            repeat(count) {
                val value = pcm.short.toInt()
                val magnitude = abs(value)
                peak = maxOf(peak, magnitude)
                frameAbs += magnitude
                sumSquares += value.toLong() * value
            }
            samples += count
            sumAbs += frameAbs
            if (frameAbs / count >= 120) {
                lastSoundMs = now
                signalFrames++
            }
        }

        fun report(originMs: Long) = JSONObject().put("samples", samples)
            .put("peak", peak).put("sum_abs", sumAbs).put("sum_squares", sumSquares)
            .put("signal_frames", signalFrames)
            .put("first_ms", if (samples > 0) firstMs - originMs else JSONObject.NULL)
            .put("last_ms", if (samples > 0) lastMs - originMs else JSONObject.NULL)
            .put("last_signal_ms", if (lastSoundMs > 0) lastSoundMs - originMs else JSONObject.NULL)
    }

    private class PcmSink {
        val levels = Levels()
        private val bytes = ByteArrayOutputStream()
        private val scratch = ByteArray(7_680)
        private var rate = 0
        private var channels = 0
        private var rejected = 0
        private var truncated = false

        fun add(input: ByteBuffer, bits: Int, hz: Int, channelCount: Int, frames: Int, now: Long) {
            val length = input.remaining()
            if (bits != 16 || hz !in 8_000..96_000 || channelCount !in 1..2 ||
                length !in 2..scratch.size || length % (2 * channelCount) != 0 ||
                frames != length / (2 * channelCount) ||
                (rate != 0 && (hz != rate || channelCount != channels))
            ) {
                rejected++
                return
            }
            rate = hz
            channels = channelCount
            levels.add(input, now)
            if (truncated || bytes.size() + length > MAX_WAV_PCM) {
                truncated = true
            } else {
                input.duplicate().get(scratch, 0, length)
                bytes.write(scratch, 0, length)
            }
        }

        fun report(originMs: Long) = levels.report(originMs).put("rate_hz", rate)
            .put("channels", channels).put("pcm_bytes", bytes.size())
            .put("rejected_frames", rejected).put("truncated", truncated)

        fun writeWav(out: OutputStream) {
            val hz = if (rate == 0) RATE else rate
            val count = if (channels == 0) 1 else channels
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + bytes.size())
            header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1)
            header.putShort(count.toShort()).putInt(hz).putInt(hz * count * 2)
            header.putShort((count * 2).toShort()).putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII)).putInt(bytes.size())
            out.write(header.array())
            bytes.writeTo(out)
        }
    }

    companion object {
        const val RATE = 48_000
        const val FRAME_BYTES = 960
        const val PREROLL_FRAMES = 25
        private const val FRAME_NS = 10_000_000L
        private const val MAX_WAV_PCM = 2 * 1024 * 1024
    }
}
