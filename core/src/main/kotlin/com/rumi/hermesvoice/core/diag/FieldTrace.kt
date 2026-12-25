package com.rumi.hermesvoice.core.diag

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.json.JSONObject

/**
 * Debug-only local flight history. Independent of DiagLog, its sharing surface and its retention.
 * One bounded queue per process. Slow storage or a full queue may lose observations, never delay a turn.
 * No caller can supply a correlation value directly. Even field names come from a closed vocabulary.
 */
class FieldTrace(
    private val dir: File,
    private val device: DiagSource,
    private val elapsed: () -> Long,
    private val wall: () -> Long = System::currentTimeMillis,
    private val bootCount: () -> Int? = { null },
    private val segmentBytes: Int = 512 * 1024,
    private val apiStatus: (Throwable) -> Int? = { null },
) : AutoCloseable {
    private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1024),
        { task -> Thread(task, "hv-field-trace").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy())
    private val pid = Random.nextInt().toUInt().toString(16).padStart(8, '0')
    private val boot by lazy { runCatching(bootCount).getOrNull() ?: -1 }
    private var sequence = 0L
    private var nextPrune = 0L
    private var initialized = false
    private var pruneFailed = false
    private var retryRotationAt = 0L
    internal var writeRow: (RandomAccessFile, ByteArray) -> Unit = { file, bytes -> file.write(bytes) }
    private val rates = mutableMapOf<String, Pair<Long, Int>>()
    @Volatile var transport = "other"

    fun tick(): Long = runCatching(elapsed).getOrDefault(0L)

    fun submit(block: () -> Unit) {
        runCatching { writer.execute { runCatching(block) } }
    }

    fun event(name: String, vararg fields: Pair<String, Any?>, turnId: String? = null, error: Throwable? = null) {
        runCatching {
            val time = wall()
            val tick = tick()
            submit {
                if (name !in events || !allowed(name, tick)) return@submit
                val json = JSONObject().put("v", 1).put("w", time).put("e", tick).put("boot", boot)
                    .put("pid", pid).put("seq", ++sequence).put("dev", device.wire).put("ev", name)
                if (turnId != null) json.put("r", DiagPseudonyms.stable(turnId))
                for ((key, value) in fields) {
                    if (value == null) continue
                    val valid = when (value) {
                        is Boolean -> key in flags
                        is Int, is Long -> key in numbers
                        is String -> words[key]?.contains(value) == true
                        else -> false
                    }
                    if (!valid) return@submit
                    json.put(key, value)
                }
                if (error != null) {
                    if (!json.has("fail")) json.put("fail", DiagClassify.of(error).fail.wire)
                    generateSequence(error) { it.cause }.take(6).firstNotNullOfOrNull(apiStatus)?.let { json.put("api", it) }
                }
                append((json.toString() + "\n").encodeToByteArray(), time)
            }
        }
    }

    fun clip(name: String, turn: String, clip: Int, vararg fields: Pair<String, Any?>, error: Throwable? = null) =
        event(name, "clip" to clip, *fields, turnId = turn, error = error)

    private fun allowed(name: String, tick: Long): Boolean {
        if (name !in noisy) return true
        // Allow an initial device enumeration, then replenish gradually. A continuously flapping
        // source can use about a quarter of the weekly history, even across minute boundaries.
        val (last, tokens) = rates[name] ?: (tick to 32)
        val refill = (tick - last).coerceAtLeast(0) / 120_000L
        val available = minOf(32L, tokens + refill).toInt()
        if (available == 0) return false
        rates[name] = (last + refill * 120_000L) to (available - 1)
        return true
    }

    private fun file(index: Int) = File(dir, "trace-$index.jsonl")

    // All handles are closed and both paths are in the trace directory. Never pre-delete
    // the previous segment or let a non-atomic move replace an empty directory.
    private fun replace(source: File, target: File) {
        check(!target.isDirectory)
        val from = source.toPath()
        val to = target.toPath()
        try {
            Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from, to, REPLACE_EXISTING)
        } catch (_: FileAlreadyExistsException) {
            // ATOMIC_MOVE may ignore REPLACE_EXISTING on some providers.
            Files.move(from, to, REPLACE_EXISTING)
        }
    }

    // Retire expired rows even in a partly live segment. Startup also seals a torn tail before the next append.
    private fun prune(now: Long) {
        for (i in 0 until SEGMENTS) {
            val file = file(i)
            if (!file.isFile) continue
            if (file.length() > segmentBytes) { Files.delete(file.toPath()); continue }
            // Files contain time-ordered appends. Avoid parsing a full week on each startup/rotation
            // unless a segment crosses the cutoff or needs recovery.
            val first = file.bufferedReader().use { it.readLine() }
            if (first != null && runCatching { JSONObject(first).getLong("w") >= now - RETENTION }.getOrDefault(false)
                && file.readLastByte() == 10) continue
            val lines = file.readLines()
            val keep = lines.filter { line ->
                runCatching { JSONObject(line).getLong("w") >= now - RETENTION }.getOrDefault(false)
            }
            if (keep.isEmpty()) Files.delete(file.toPath())
            else if (keep.size != lines.size || file.readLastByte() != 10) {
                val temp = File(dir, "prune.tmp")
                temp.writeText(keep.joinToString("\n", postfix = "\n"))
                replace(temp, file)
            }
        }
    }

    private fun File.readLastByte() = RandomAccessFile(this, "r").use { it.seek(it.length() - 1); it.read() }

    private fun append(bytes: ByteArray, now: Long) {
        if (bytes.size > segmentBytes) return
        val current = file(0)
        fun full() = current.length() + bytes.size > segmentBytes
        if (!initialized || now >= nextPrune || (!pruneFailed && now >= retryRotationAt && full())) {
            pruneFailed = runCatching {
                if (!initialized) {
                    dir.mkdirs()
                    val temp = File(dir, "prune.tmp")
                    if (temp.isFile) Files.delete(temp.toPath())
                }
                prune(now)
            }.isFailure
            nextPrune = now + HOUR
            initialized = true
        }
        if (full() && now >= retryRotationAt) {
            if (runCatching {
                sync()
                for (i in SEGMENTS - 2 downTo 0) {
                    val source = file(i)
                    if (source.isFile) replace(source, file(i + 1))
                }
            }.isFailure) retryRotationAt = now + HOUR
        }
        RandomAccessFile(current, "rw").use { out ->
            // A failed rotation restarts only the current segment, even if a truncate also fails.
            if (out.length() + bytes.size > segmentBytes) out.setLength(0)
            val before = out.length()
            if (pruneFailed && before > 0) {
                out.seek(before - 1)
                if (out.read() != 10) return
            }
            out.seek(before)
            try {
                writeRow(out, bytes)
            } catch (error: Throwable) {
                out.setLength(before)
                throw error
            }
        }
    }

    private fun sync() {
        if (file(0).exists()) FileOutputStream(file(0), true).use { it.fd.sync() }
    }
    fun background() = submit { sync() }
    override fun close() = writer.shutdown()
    fun awaitClosed(seconds: Long = 10): Boolean = writer.awaitTermination(seconds, TimeUnit.SECONDS)

    companion object {
        @Volatile var current: FieldTrace? = null
        private const val HOUR = 3_600_000L
        const val RETENTION = 7 * 86_400_000L
        const val SEGMENTS = 8
        private val noisy = setOf("audio_added", "audio_removed", "network", "reachability", "private_output",
            "private_publish", "private_receipt", "private_applied", "use_headset", "headset_classified", "live_ice", "live_peer")
        private val events = noisy + setOf("process_start", "process_exit", "reply_route", "headset_play_failed", "clip_offer",
            "channel_opened", "bytes_written", "send_pending", "send_failed", "ack", "ack_timeout",
            "channel_received", "clip_received", "clip_refused", "play_started", "play_ended", "ack_sent",
            "live_admitted", "live_step", "live_setup_failed", "live_started", "live_ended")
        private val numbers = setOf("version", "sdk", "exit_reason", "status", "importance", "exit_w", "type",
            "bt_class", "count", "revision", "clip", "bytes", "ms", "api", "step", "pages", "threshold")
        private val flags = setOf("validated", "metered", "sink", "source", "watch_class", "car_class", "value",
            "reachable", "nearby", "later", "proactive", "ok", "sent", "headset", "confirmed")
        private val words = mapOf(
            "transport" to (DiagTransport.values().map { it.wire } + "none").toSet(),
            "family" to setOf("none", "wired", "usb", "ble", "bluetooth"),
            "class" to setOf("wired", "usb", "car_audio", "handsfree", "wrist_watch", "other", "unknown"),
            "role" to setOf("ack", "first", "middle", "final"),
            "reason" to setOf("none", "private_headset", "busy_recording", "focus_denied", "focus_lost",
                "headset_lost", "route_rejected", "route_mismatch", "route_timeout", "unrouted", "volume_zero",
                "background_focus", "player_io", "player_error", "superseded", "live_owns_audio", "stopped", "account", "bad_frame", "revoked", "other"),
            "fail" to DiagFail.values().map { it.wire }.toSet(),
            "cause" to DiagCause.values().map { it.wire }.toSet(),
            "stage" to DiagStage.values().map { it.wire }.toSet(),
            "target" to setOf("phone", "watch"), "origin" to setOf("phone", "watch"),
            "trigger" to setOf("manual", "wake", "automatic"), "automatic" to setOf("report", "reply", "other"),
            "bound" to LiveBound.values().map { it.wire }.toSet(),
            "state" to setOf("new", "checking", "connecting", "connected", "completed", "failed", "disconnected", "closed"),
            "milestone" to setOf("post_sent", "post_response", "answer_applied", "data_open", "session_started"),
            "kind" to setOf("explicit", "idle", "provider", "failure", "scope", "fence", "privacy", "cap", "other")
        )

        fun reason(ok: Boolean, error: String): String = if (ok) "none" else when (error) {
            "private_headset", "busy_recording", "superseded" -> error
            "audio focus denied" -> "focus_denied"
            "audio focus lost" -> "focus_lost"
            "Watch Live owns audio" -> "live_owns_audio"
            "stopped", "stopped on the watch" -> "stopped"
            "proactive account unavailable" -> "account"
            "bad audio frame" -> "bad_frame"
            "proactive account revoked", "audio offer revoked" -> "revoked"
            else -> if (error.startsWith("watch player ") || error.endsWith("Exception")) "player_error" else "other"
        }
    }
}
