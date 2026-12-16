package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveTranscriptArchive
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder



/** Real public transcript store; synthetic shown words. No provider, SDK, Android or power-cut claim. */
class LiveCapacityC130Test {
    @get:Rule val tmp = TemporaryFolder()
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + Dispatchers.Default)
    private val ns = "a".repeat(64)
    @After fun cleanup() = runBlocking { owner.cancel(); withTimeout(10_000) { owner.join() } }
    private fun archive(root: File, tick: Long = 1_000_000L) = LiveTranscriptArchive(root, scope, clock = { tick }, flushDelayMs = 60_000L)
    private fun words(rows: List<com.rumi.hermesvoice.core.net.HistoryMessage>) = rows.map { it.text.substringBefore('|') }

    @Test fun L01_defaultPerCallLimitDoesNotLoseNewlyShownWords() = runBlocking {
        val root = File(tmp.root, "large-call"); val writer = archive(root); val call = writer.begin(ns)
        val expected = (0 until 8).map { "shown-$it" }
        for (i in expected.indices) {
            call.record(LiveTranscriptFragment(i % 2 == 0, expected[i]+"|"+"x".repeat(700_000), i*5_000L, i*5_000L+100L))
            writer.flush()
        }
        call.finish(); writer.flush()
        if (words(writer.view.value.rows) != expected) error("SETUP: source words were not actually shown")
        val cold = archive(root)
        val restored = cold.page(ns, 0, 50) ?: error("SETUP: cold public reader did not return a page")
        assertEquals("every word shown before the artificial 4MiB seam remains durable", expected, words(restored.rows))
    }
    @Test fun L02_capacityMarkerCannotMakeAnAlreadySavedWholeCallUnreadable() = runBlocking {
        val root = File(tmp.root, "marker-seam"); val writer = archive(root); val call = writer.begin(ns)
        call.record(LiveTranscriptFragment(true, "saved-prefix|real", 0, 100)); writer.flush()
        val positive = archive(root).page(ns, 0, 50)
        if (positive?.rows?.singleOrNull()?.text != "saved-prefix|real") error("SETUP: prior prefix was never readable")
        // Consume the actual small prefix bytes, then align a synthetic public fragment to the old format's boundary.
        // No product format bytes are written or private product helper invoked by this fixture.
        val existing = root.walkTopDown().filter { it.isFile }.sumOf { it.readBytes().size.toLong() }
        val head = "near-limit|"
        val overhead = (JSONObject().put("i", true).put("t", head).put("a", 5000L).put("b", 5100L).toString()+"\n").toByteArray().size
        val padding = (4L*1024*1024 - 8 - existing - overhead).toInt()
        if (padding <= 0) error("SETUP: prefix unexpectedly exceeds the baseline seam")
        call.record(LiveTranscriptFragment(true, head+"x".repeat(padding), 5000, 5100)); writer.flush()
        if (writer.view.value.saveFailure != null) error("SETUP: seam alignment failed before overflow")
        call.record(LiveTranscriptFragment(false, "new-after-seam|must survive", 10000, 10100)); writer.flush(); call.finish(); writer.flush()
        val restored = archive(root).page(ns, 0, 50) ?: error("SETUP: no cold page")
        assertTrue("capacity marker must not erase readability of a previously durable prefix", restored.rows.any { it.text == "saved-prefix|real" })
        assertTrue("newly shown words are durable too", restored.rows.any { it.text == "new-after-seam|must survive" })
    }
    @Test fun L03_totalAboveTheOldPerCallSizeDoesNotAutomaticallyEvictEarlierCalls_control() = runBlocking {
        val root = File(tmp.root, "many-calls"); val writer = archive(root)
        repeat(7) { i ->
            val call = writer.begin(ns)
            call.record(LiveTranscriptFragment(true, "call-$i|"+"y".repeat(700_000), 0, 100)); call.finish(); writer.flush()
        }
        val page = archive(root).page(ns, 0, 50) ?: error("SETUP: no retained call page")
        assertEquals((0 until 7).map { "call-$it" }, words(page.rows))
    }
}
