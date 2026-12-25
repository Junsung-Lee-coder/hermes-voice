package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.watchlink.*
import com.rumi.hermesvoice.core.diag.*
import com.rumi.hermesvoice.core.live.WatchLiveWire
import java.io.File
import java.util.concurrent.Executor
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FieldTraceTest {
    @get:Rule val tmp = TemporaryFolder()
    private var time = 1_800_000_000_000L
    private fun trace(size: Int = 512 * 1024) = FieldTrace(tmp.root, DiagSource.PHONE, { 17 }, { time }, { 3 }, size)
    private fun read(trace: FieldTrace): List<JSONObject> {
        trace.close()
        assertTrue(trace.awaitClosed())
        return tmp.root.listFiles()!!.filter { it.isFile && it.extension == "jsonl" }.sortedDescending().flatMap { it.readLines() }.map(::JSONObject)
    }

    @Test fun formatAndJournalRefAndNoFreeText() {
        val turn = "private-uuid-never-written"
        val trace = trace()
        trace.clip("ack", turn, 2, "reason" to "private_headset", "ok" to false, "ms" to 45L)
        trace.event("send_failed", error = java.net.ConnectException("secret"))
        for (secret in listOf("secret", "ordinary_word", "https://secret", "0123456789abcdef")) {
            trace.event(secret)
            trace.event("ack", "reason" to secret)
            trace.event("ack", "r" to secret)
            trace.event("ack", "clip" to secret)
            trace.event("ack", secret to true)
        }
        val events = read(trace)
        assertEquals(2, events.size)
        assertFalse(events.toString().contains("secret"))
        assertFalse(events.toString().contains(turn))
        assertEquals("disconnected", events.last().getString("fail"))
        val line = events.first()
        assertEquals(1, line.getInt("v")); assertEquals(time, line.getLong("w")); assertEquals(17, line.getInt("e"))
        assertEquals("phone", line.getString("dev")); assertEquals(3, line.getInt("boot"))
        assertTrue(line.getString("pid").matches(Regex("[a-f0-9]{8}")))
        assertEquals("ack", line.getString("ev")); assertEquals(2, line.getInt("clip"))
        val log = DiagLog(clock = { 17 }, wallClock = { time })
        log.record(DiagCode.ACK_REFUSED, ref = turn)
        val store = FileDiagJournalStorage(tmp.newFolder())
        DiagJournal(log, store, Executor { it.run() }).flushNow()
        val journal = JSONObject(store.read(1_000_000)!!.decodeToString())
        assertEquals(journal.getJSONArray("events").getJSONObject(0).getString("r"), line.getString("r"))
    }

    @Test fun headsetDecisionsAndPlaybackFailuresUseOnlyClosedCodes() {
        val trace = trace()
        val classes = listOf("wired", "usb", "car_audio", "handsfree", "wrist_watch", "other", "unknown")
        for (kind in classes) trace.event("headset_classified", "class" to kind, "count" to 2, "headset" to false)
        val reasons = listOf("route_rejected", "route_mismatch", "route_timeout", "unrouted", "headset_lost",
            "focus_lost", "focus_denied", "background_focus", "volume_zero", "revoked", "player_error", "player_io")
        for (reason in reasons) trace.clip("headset_play_failed", "secret-turn", 1, "role" to "final",
            "origin" to "watch", "reason" to reason)
        trace.event("headset_classified", "class" to "secret-name")
        trace.event("headset_classified", "address" to "secret-address")
        trace.event("headset_play_failed", "reason" to "secret-error")
        val rows = read(trace)
        assertEquals(classes, rows.take(classes.size).map { it.getString("class") })
        assertEquals(reasons, rows.drop(classes.size).map { it.getString("reason") })
        assertFalse(rows.toString().contains("secret"))
    }

    @Test fun boundedRotationAndPruningAndTornTail() {
        val first = trace(512)
        repeat(100) { first.event("process_start", "version" to it) }
        val rows = read(first)
        assertEquals(99, rows.last().getInt("version"))
        assertTrue(rows.size in 2..99)
        assertTrue(tmp.root.listFiles()!!.sumOf { it.length() } <= 512L * FieldTrace.SEGMENTS)
        File(tmp.root, "trace-0.jsonl").appendText("{\"w\":")
        time += 1000
        val next = trace(512)
        next.event("process_start", "version" to 100)
        assertEquals(listOf(99, 100), read(next).takeLast(2).map { it.getInt("version") })
        time += FieldTrace.RETENTION - 999
        val latest = trace(512)
        latest.event("process_start", "version" to 101)
        assertEquals(listOf(100, 101), read(latest).map { it.getInt("version") })
    }

    @Test fun failedPruneWaitsAnHourEvenAcrossRotation() {
        val old = JSONObject().put("w", time - FieldTrace.RETENTION - 1).toString()
        val recent = JSONObject().put("w", time).toString()
        val history = tmp.newFile("trace-2.jsonl")
        history.writeText("$old\n$recent\n")
        val blocked = tmp.newFolder("prune.tmp")
        blocked.resolve("keep").createNewFile() // startup cannot remove this directory or write the replacement
        val trace = trace(512)
        trace.event("process_start")
        trace.submit { blocked.deleteRecursively() }
        time += 3_599_999
        repeat(5) { trace.event("process_start") }
        var beforeRetry: String? = null
        trace.submit { beforeRetry = tmp.root.resolve("trace-3.jsonl").readText() }
        time++
        trace.event("process_start")
        val rows = read(trace)
        assertFalse(blocked.exists())
        assertEquals("$old\n$recent\n", beforeRetry)
        assertTrue(rows.all { it.getLong("w") >= time - FieldTrace.RETENTION })
        assertEquals(7, rows.count { it.optString("ev") == "process_start" })
    }

    @Test fun failedRotationDoesNotRepeatedlyDiscardOlderSegments() {
        fun segment(index: Int) = tmp.root.resolve("trace-$index.jsonl")
        fun row(index: Int) = JSONObject().put("w", time).put("version", index).toString() + "\n"
        for (i in listOf(1, 2, 3, 4, 6, 7)) segment(i).writeText(row(i))
        tmp.newFolder("trace-5.jsonl") // 6 moves onto 7, then 4 cannot replace a directory
        val trace = trace(256)
        repeat(20) { trace.event("process_start", "version" to 100 + it) }
        val rows = read(trace)
        assertEquals(119, rows.last().getInt("version"))
        for (i in 1..4) assertEquals(row(i), segment(i).readText())
        assertEquals(row(6), segment(7).readText())
        assertTrue(segment(0).length() <= 256)
    }

    @Test fun partialWriteRollsBackOnlyThatRowAndTheNextAppendIsIntact() {
        val trace = trace()
        var writes = 0
        trace.writeRow = { out, bytes ->
            if (++writes == 2) {
                out.write(bytes, 0, bytes.size / 2)
                throw java.io.IOException("disk full")
            }
            out.write(bytes)
        }
        repeat(3) { trace.event("process_start", "version" to it) }
        assertEquals(listOf(0, 2), read(trace).map { it.getInt("version") })
        assertEquals(3, writes)
    }

    @Test fun concurrentProducersAndRateLimit() {
        val trace = trace()
        List(6) { thread { repeat(100) { trace.event("clip_received", "clip" to it) } } }.forEach { it.join() }
        repeat(120) { trace.event("audio_added", "type" to 8) }
        val rows = read(trace)
        assertEquals(632, rows.size)
        assertEquals((1..632).toList(), rows.map { it.getInt("seq") })
        assertEquals(1, rows.map { it.getString("pid") }.distinct().size)
        trace.event("process_start") // closed writer is harmless
    }

    @Test fun acceptedAckIsTimedAtReceiptEvenIfTheChannelIsStillClosing() = runBlocking {
        var tick = 100L
        val trace = FieldTrace(tmp.root, DiagSource.PHONE, { tick }, { time })
        val original = FieldTrace.current
        FieldTrace.current = trace
        try {
            val registry = WatchAckRegistry()
            val transport = object : WatchTransport {
                override val nodeId = "private-node"
                override suspend fun sendMessage(path: String, bytes: ByteArray) {}
                override suspend fun sendChannel(path: String, bytes: ByteArray) {
                    val ack = PlayedAck("private-turn", 2, true, "").encode()
                    tick += 7
                    assertFalse(registry.onPlayedMessage("wrong-node", ack))
                    tick += 5
                    assertTrue(registry.onPlayedMessage(nodeId, ack))
                    tick += 800
                }
            }
            val cue = PlaybackCue("private-turn", VoiceOrigin.WATCH, SpokenRole.FINAL, 2, "private-text")
            WatchPlaybackSink(transport, registry).play(SpokenAudio(byteArrayOf(1, 2), "audio/mpeg"), cue)
            val rows = read(trace)
            assertEquals(listOf("clip_offer", "ack"), rows.map { it.getString("ev") })
            assertEquals(12, rows.last().getInt("ms"))
            assertTrue(rows.last().getBoolean("ok"))
            assertEquals(rows.first().getString("r"), rows.last().getString("r"))
            assertFalse(rows.toString().contains("private-"))
        } finally {
            FieldTrace.current = original
            trace.close()
        }
    }

    @Test fun nestedWaitAndWatchRefusalPreserveTheActualBound() = runBlocking {
        val trace = DiagTrace()
        withContext(trace) {
            try {
                liveWait(LiveBound.CONNECT, 5000) { liveWait(LiveBound.ICE_GATHER, 5) { delay(1000) } }
                fail()
            } catch (_: TimeoutCancellationException) { assertEquals(LiveBound.ICE_GATHER, trace.expired) }
        }
        val refusal = WatchLiveWire.Refusal(25, DiagStage.LIVE_ANSWER,
            DiagClassified(DiagFail.TIMEOUT, DiagCause.TIMEOUT, null), LiveBound.WATCH_ANSWER)
        val packet = WatchLiveWire.packet("id", "media", "epoch", 1, "refused", "status", refusal)
        assertEquals(refusal, WatchLiveWire.parse(packet)!!.refusal)
    }
}
