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
internal class PublicCueFAudio(
    private val cue: ByteArray,
    private val deadlineMs: Long,
    val captureFromStartup: Boolean = false,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    init { require(captureFromStartup == cue.isEmpty()) }

    private val zero = ByteArray(FRAME_BYTES)
    private val injectedPcm = ByteArray(cue.size)
    val beganMs = nowMs()
    private var lastFrameNs = 0L
    private var startedMs: Long? = null
    private var outputOpenedMs: Long? = null
    private var cueBeganMs: Long? = null
    private var cueEndedMs: Long? = null
    private var settledMs: Long? = null
    private var stoppedMs: Long? = null
    private var output = false
    private var muted = false
    private var paused = false
    private var failure: String? = null
    private var preroll = 0
    private var cursor = 0
    private var inputCallbackFrames = 0L
    private var inputTranscriptMs: Long? = null
    private var outputTranscriptMs: Long? = null
    private val injected = Levels()
    private var silentFrames = 0L
    private val decoded = PcmSink()
    private val playback = PcmSink()
    private var requestPlaybackSignalFrames = 0

    @Synchronized fun started() {
        if (stoppedMs == null && startedMs == null) startedMs = nowMs()
    }

    @Synchronized fun output(enabled: Boolean) {
        output = enabled
        if (enabled && outputOpenedMs == null) outputOpenedMs = nowMs()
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
        if (stoppedMs == null && (cursor > 0 || captureFromStartup &&
                (startedMs != null || decoded.levels.samples > 0 || playback.levels.samples > 0))) revoke(reason)
    }

    @Synchronized fun stop() {
        if (stoppedMs == null) stoppedMs = nowMs()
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
                if (captureFromStartup) {
                    if (withinAuthority(authorized)) silentFrames++
                } else if (open(authorized) && cursor < cue.size && preroll++ >= PREROLL_FRAMES) {
                    val now = nowMs()
                    if (cursor == 0) cueBeganMs = now
                    val count = min(FRAME_BYTES, cue.size - cursor)
                    buffer.position(0)
                    buffer.put(cue, cursor, count)
                    val emitted = buffer.duplicate().apply { position(0); limit(count) }
                    emitted.get(injectedPcm, cursor, count)
                    injected.add(ByteBuffer.wrap(injectedPcm, cursor, count), now)
                    cursor += count
                    if (cursor == cue.size) cueEndedMs = now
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
        return withinAuthority(authorized)
    }

    private fun withinAuthority(authorized: () -> Boolean): Boolean {
        if (stoppedMs != null) return false
        if (nowMs() >= deadlineMs) {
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
        val allowed = if (captureFromStartup) !muted && !paused && withinAuthority(authorized) else open(authorized)
        if (!allowed) return
        val sink = if (fromPlayback) playback else decoded
        val signalFrames = sink.levels.signalFrames
        sink.add(pcm, bits, rate, channels, frames, nowMs(), injected.signalFrames > 0)?.let(::revoke)
        if (captureFromStartup && fromPlayback && output && sink.levels.signalFrames > signalFrames) {
            requestPlaybackSignalFrames++
        }
    }

    @Synchronized fun transcriptObserved(input: Boolean) {
        if (startedMs == null) return
        if (input && inputTranscriptMs == null) inputTranscriptMs = nowMs()
        if (!input && outputTranscriptMs == null) outputTranscriptMs = nowMs()
    }

    /** Decide and freeze under the same lock used by both native audio taps. */
    @Synchronized fun settle(authorized: () -> Boolean): Boolean {
        val end = if (captureFromStartup) {
            if (silentFrames == 0L || decoded.levels.signalFrames < 3 || requestPlaybackSignalFrames < 3) return false
            maxOf(startedMs ?: return false, outputOpenedMs ?: return false)
        } else {
            if (decoded.signalFramesAfterInput < 3 || playback.signalFramesAfterInput < 3) return false
            cueEndedMs ?: return false
        }
        if (!open(authorized)) return false
        val now = nowMs()
        val tail = maxOf(end, decoded.levels.lastSoundMs, playback.levels.lastSoundMs)
        if (now - tail < QUIET_MS) return false
        settledMs = now
        stoppedMs = now
        return true
    }
    @Synchronized fun settled() = settledMs != null

    @Synchronized fun report(): JSONObject = JSONObject()
        .put("rate_hz", RATE).put("frame_ms", 10).put("preroll_frames", if (captureFromStartup) 0 else PREROLL_FRAMES)
        .put("started_ms", relative(startedMs)).put("output_opened_ms", relative(outputOpenedMs))
        .put("cue_begin_ms", relative(cueBeganMs))
        .put("cue_end_ms", relative(cueEndedMs)).put("settled_ms", relative(settledMs))
        .put("stopped_ms", relative(stoppedMs)).put("input_callback_frames", inputCallbackFrames)
        .put("input_transcript_ms", relative(inputTranscriptMs)).put("output_transcript_ms", relative(outputTranscriptMs))
        .put("muted", muted).put("focus_paused", paused).put("output_enabled", output)
        .put("failure", failure ?: JSONObject.NULL).put("zero_input_frames", silentFrames)
        .put("input", injected.report(beganMs))
        .put("decoded", decoded.report(beganMs)).put("playback", playback.report(beganMs))

    @Synchronized fun startupPlaybackSignalFrames() = requestPlaybackSignalFrames

    @Synchronized fun checkInjectedCue() {
        check(!captureFromStartup && settledMs != null && cursor == cue.size && injectedPcm.contentEquals(cue))
    }

    @Synchronized fun writeCueWav(out: OutputStream) {
        checkInjectedCue()
        writeHeader(out, RATE, injectedPcm.size)
        out.write(injectedPcm)
    }

    @Synchronized fun writeOutputWav(fromPlayback: Boolean, out: OutputStream) {
        check(settledMs != null)
        (if (fromPlayback) playback else decoded).writeWav(out)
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

        fun add(input: ByteBuffer, now: Long): Boolean {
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
            val signal = frameAbs / count >= 120
            if (signal) {
                lastSoundMs = now
                signalFrames++
            }
            return signal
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
        private var rate = 0
        private var channels = 0
        private var rejected = 0
        var signalFramesAfterInput = 0
            private set
        private var pendingTicks = 0
        private var weightedSample = 0L
        private val pcmBytes get() = bytes.size() + if (pendingTicks > 0) 2 else 0

        fun add(
            input: ByteBuffer, bits: Int, hz: Int, channelCount: Int, frames: Int, now: Long, afterInput: Boolean,
        ): String? {
            val length = input.remaining()
            if (bits != 16 || hz !in 8_000..96_000 || channelCount !in 1..2 ||
                length !in 2..7_680 || length % (2 * channelCount) != 0 ||
                frames != length / (2 * channelCount) ||
                (rate != 0 && (hz != rate || channelCount != channels))
            ) {
                rejected++
                return "output_format"
            }
            // Reserve the final fractional sample as well as the complete samples.
            val outputFrames = (pendingTicks + frames.toLong() * WAV_RATE + hz - 1) / hz
            if (bytes.size() + outputFrames * 2 > MAX_WAV_BYTES - WAV_HEADER_BYTES) {
                rejected++
                return "evidence_size_limit"
            }
            if (levels.add(input, now) && afterInput) signalFramesAfterInput++
            rate = hz
            channels = channelCount
            val pcm = input.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames) {
                val left = pcm.short.toInt()
                val mono = if (channels == 1) left else (left + pcm.short.toInt()) / 2
                resample(mono)
            }
            return null
        }

        // Average the source sample's overlap with each 16 kHz sample. Keep fractional
        // state across callbacks so every accepted source frame contributes in order.
        private fun resample(value: Int) {
            var remainingTicks = WAV_RATE
            while (remainingTicks > 0) {
                val overlap = min(remainingTicks, rate - pendingTicks)
                weightedSample += value.toLong() * overlap
                pendingTicks += overlap
                remainingTicks -= overlap
                if (pendingTicks == rate) {
                    writeSample(bytes, (weightedSample / rate).toInt())
                    weightedSample = 0
                    pendingTicks = 0
                }
            }
        }

        fun report(originMs: Long) = levels.report(originMs).put("source_rate_hz", rate)
            .put("source_channels", channels).put("rate_hz", WAV_RATE).put("channels", 1)
            .put("pcm_bytes", pcmBytes).put("rejected_frames", rejected)
            .put("signal_frames_after_input", signalFramesAfterInput)

        fun writeWav(out: OutputStream) {
            check(rate > 0 && rejected == 0)
            writeHeader(out, WAV_RATE, pcmBytes)
            bytes.writeTo(out)
            if (pendingTicks > 0) writeSample(out, (weightedSample / pendingTicks).toInt())
        }
    }

    companion object {
        const val RATE = 48_000
        const val FRAME_BYTES = 960
        const val PREROLL_FRAMES = 25
        const val WAV_RATE = 16_000
        const val MAX_WAV_BYTES = 2 * 1024 * 1024
        private const val WAV_HEADER_BYTES = 44
        private const val QUIET_MS = 1_600L
        private const val FRAME_NS = 10_000_000L

        private fun writeHeader(out: OutputStream, rate: Int, pcmBytes: Int) {
            check(pcmBytes in 2..MAX_WAV_BYTES - WAV_HEADER_BYTES)
            val header = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + pcmBytes)
            header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1)
            header.putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII)).putInt(pcmBytes)
            out.write(header.array())
        }

        private fun writeSample(out: OutputStream, sample: Int) {
            out.write(sample and 255)
            out.write((sample shr 8) and 255)
        }
    }
}
