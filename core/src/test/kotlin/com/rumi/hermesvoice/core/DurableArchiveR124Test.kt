package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.sessions.BodyArchive
import com.rumi.hermesvoice.core.sessions.FileBodyArchive
import com.rumi.hermesvoice.core.sessions.RecentBodies
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R124 (R121 F04/F06/F07): the durable ordinary message store on real files in a private temporary directory, synthetic rows only.
 * - F07: a write that changes several files of one conversation (a message moving to another bucket, hidden rows in two buckets) and is
 *   refused part way leaves the last complete state (or the new complete one), never half of each, and the next write commits it.
 * - F04: no file of the store holds a share of every message it keeps: the files a read or write touches stay bounded as history grows.
 * - F06: a recent page of an earlier build that a reader had read before a delete is not moved into the durable store after the delete,
 *   nor returned by that reader.
 * A refused write is made by a directory standing where the store puts the temporary file of that bucket (`r<bucket>.json.tmp`).
 */
class DurableArchiveR124Test {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class R124Setup(message: String) : IllegalStateException(message)

    private val root: File = Files.createTempDirectory("hv-r124-archive").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ns = "r124-account"
    private val session = "20260101_120000_r124archive"

    @After fun tearDown() { scope.cancel(); root.deleteRecursively() }

    private fun archiveRoot() = File(root, "bodies")
    private fun open() = FileBodyArchive(archiveRoot())
    private fun row(id: Long, text: String, uid: String = "") = HistoryMessage(id, if (id % 2L == 0L) "user" else "assistant", text, 0.0, false, uid)
    private fun shown(a: BodyArchive): List<Pair<Long, String>> = a.window(ns, session, Long.MAX_VALUE, 1_000)?.messages.orEmpty().map { it.rowId to it.text }
    /** The conversation's own directory: where its meta record is. */
    private fun conversationDir(): File = archiveRoot().walkTopDown().firstOrNull { it.isFile && it.name == "meta.json" }?.parentFile
        ?: throw R124Setup("no conversation directory")

    @Test fun A01_aRefusedWriteOfAMessageMovingToAnotherBucketKeepsItExactlyOnce() {
        val store = open()
        if (!store.putPage(ns, session, listOf(row(5, "moving words", "uid-r124-moving"), row(6, "staying words", "uid-r124-staying")), listOf(5L, 6L), 2, false, true))
            throw R124Setup("the first page was not kept")
        // Row 300 lives in bucket 2: its temporary file cannot be written while a directory stands there.
        val blocker = File(conversationDir(), "r2.json.tmp")
        if (!blocker.mkdirs()) throw R124Setup("the refusing directory was not made")
        val written = store.putPage(ns, session, listOf(row(300, "moving words", "uid-r124-moving")), listOf(300L), 1, true, true)
        val after = shown(open())
        assertFalse("a refused write reports that it failed", written)
        assertEquals("the moving message is still kept exactly once after the refused write (in its old or its new place): $after",
            1, after.count { it.second == "moving words" })
        assertTrue("the other message is untouched: $after", after.contains(6L to "staying words"))
        assertTrue(blocker.delete())
        assertTrue("once the disk takes it, the move commits", store.putPage(ns, session, listOf(row(300, "moving words", "uid-r124-moving")), listOf(300L), 1, true, true))
        assertEquals("only the new place stays", listOf(6L to "staying words", 300L to "moving words"), shown(open()))
    }

    @Test fun A02_aRefusedWriteThatHidesRowsInTwoBucketsLeavesTheOldPageOrTheNewOneNeverHalfOfEach() {
        val store = open()
        val all = listOf(row(100, "r124 w100"), row(101, "r124 w101"), row(130, "r124 w130"), row(131, "r124 w131"))
        if (!store.putPage(ns, session, all, all.map { it.rowId }, 4, false, true)) throw R124Setup("the first page was not kept")
        val old = shown(open())
        // Rows 100 (bucket 0) and 130 (bucket 1) are now hidden by the server; bucket 1's temporary file cannot be written.
        val blocker = File(conversationDir(), "r1.json.tmp")
        if (!blocker.mkdirs()) throw R124Setup("the refusing directory was not made")
        val kept = listOf(row(101, "r124 w101"), row(131, "r124 w131"))
        val written = store.putPage(ns, session, kept, all.map { it.rowId }, 4, false, true)
        val after = shown(open())
        assertFalse("a refused write reports that it failed", written)
        assertTrue("after the refused write a reader sees the old page or the new one, never half of each: $after",
            after == old || after == kept.map { it.rowId to it.text })
        assertTrue(blocker.delete())
        assertTrue(store.putPage(ns, session, kept, all.map { it.rowId }, 4, false, true))
        assertEquals("the hidden rows leave once the write commits", kept.map { it.rowId to it.text }, shown(open()))
    }

    @Test fun A03_noFileOfTheStoreGrowsWithEveryMessageItKeeps() {
        val store = open()
        for (p in 0 until 40) {
            val page = (0 until 100).map { i ->
                val id = p * 100L + i
                row(id, "r124-$id", "uid-r124-$id-" + "%08x".format((id * 2654435761L) and 0xffffffffL))
            }
            if (!store.putPage(ns, session, page, page.map { it.rowId }, 100 * (40 - p), p > 0, p == 39)) throw R124Setup("page $p was not kept")
        }
        val largest = archiveRoot().walkTopDown().filter { it.isFile }.maxOf { it.length() }
        assertTrue("no file of the store holds a share of every kept message: the largest has $largest bytes for 4000 rows", largest <= 32 * 1024)
        val window = open().window(ns, session, Long.MAX_VALUE, 50) ?: throw R124Setup("nothing is kept")
        assertEquals("the newest rows still read back in order", (3950L until 4000L).toList(), window.messages.map { it.rowId })
    }

    /** A delegating store whose [count] waits once (when armed), so a delete can run while a reader is between its read and its write. */
    private class HeldArchive(val inner: BodyArchive) : BodyArchive {
        val armed = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun window(ns: String, session: String, below: Long, limit: Int): BodyArchive.Window? = inner.window(ns, session, below, limit)
        override fun count(ns: String, session: String): Int {
            if (armed.compareAndSet(true, false)) { entered.countDown(); release.await(20, TimeUnit.SECONDS) }
            return inner.count(ns, session)
        }
        override fun putPage(ns: String, session: String, messages: List<HistoryMessage>, rawIds: List<Long>, returned: Int, hasOlder: Boolean, newest: Boolean): Boolean =
            inner.putPage(ns, session, messages, rawIds, returned, hasOlder, newest)
        override fun putRow(ns: String, session: String, message: HistoryMessage): Boolean = inner.putRow(ns, session, message)
        override fun forget(ns: String, session: String): Boolean = inner.forget(ns, session)
        override fun clear(): Boolean = inner.clear()
    }

    @Test fun A04_aRecentPageReadBeforeADeleteIsNeitherMovedIntoTheDurableStoreNorShownAfterIt() {
        val store = InMemoryKeyValueStore()
        // An earlier build's recent page of this conversation, written by the recent store alone (no durable copy yet).
        val legacy = RecentBodies(store, "r124_bodies_v1", { ns }, scope)
        legacy.remember(HistoryPage(session, listOf(row(1, "r124 legacy question"), row(2, "r124 legacy answer")), 2, listOf(1L, 2L)), false)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (store.getString("r124_bodies_v1")?.contains("r124 legacy answer") != true && System.nanoTime() < end) Thread.sleep(10)
        if (store.getString("r124_bodies_v1")?.contains("r124 legacy answer") != true) throw R124Setup("the legacy page was not written")
        val held = HeldArchive(open())
        val bodies = RecentBodies(store, "r124_bodies_v1", { ns }, scope, held, { ns })
        held.armed.set(true)
        var loaded: RecentBodies.Saved? = null
        val reader = Thread { loaded = bodies.load(session) }.apply { isDaemon = true; start() }
        val entered = held.entered.await(5, TimeUnit.SECONDS)
        val deleted = runBlocking { bodies.clearAll() }
        held.release.countDown()
        reader.join(20_000)
        if (reader.isAlive) throw R124Setup("the reader did not finish")
        if (!deleted) throw R124Setup("the delete did not commit")
        // Runs after every write already queued.
        runBlocking { bodies.older(session, Long.MAX_VALUE, 10) }
        assertNull("after the delete the durable store holds none of the legacy page (reader overtaken: $entered)", open().window(ns, session, Long.MAX_VALUE, 10))
        if (entered) assertNull("a read the delete overtook does not show the deleted page", loaded)
        assertNull("nor does a read that starts after the delete", bodies.load(session))
    }
}
