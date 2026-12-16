package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.sessions.AtomicFiles
import com.rumi.hermesvoice.core.sessions.FileBodyArchive
import io.mockk.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C138 (review137 F7): the real store's public writes observed at the AtomicFiles boundary (each call still runs its original). A directory
 * the store creates (the store root, an account's, a conversation's, a record's) is synced in the directory that holds it, outermost first,
 * before anything in it is committed. These are sync/ordering CONTRACT tests, not a power-loss proof; a platform that cannot sync a
 * directory refuses it inside syncDirectory, as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParentDirectorySyncC138RoboTest {
    @get:Rule val tmp = TemporaryFolder()
    private val events = CopyOnWriteArrayList<String>()
    private lateinit var base: File
    private fun rel(f: File): String = f.absoluteFile.normalize().relativeTo(base).path.ifEmpty { "." }
    @Before fun setup() {
        base = tmp.root.absoluteFile.normalize()
        mockkObject(AtomicFiles)
        every { AtomicFiles.syncDirectory(any()) } answers { callOriginal(); events += "sync:" + rel(firstArg()) }
        every { AtomicFiles.write(any(), any(), any()) } answers {
            callOriginal(); val f = firstArg<File>()
            events += (if (f.name == "txn.json" && String(secondArg<ByteArray>()).contains("\"files\"")) "commit:" else "write:") + rel(f)
        }
        every { AtomicFiles.move(any(), any()) } answers { callOriginal(); events += "move:" + rel(secondArg()) }
        // The observer sees a real call before any assertion relies on it.
        AtomicFiles.syncDirectory(tmp.root)
        if (events != listOf("sync:.")) throw IllegalStateException("C138Setup: AtomicFiles observer not active: $events")
        events.clear()
    }
    @After fun cleanup() = unmockkObject(AtomicFiles)

    @Test fun P01_aNewStoreRootAccountAndConversationAreSyncedInTheirParentsBeforeTheCommit_contractOnly() {
        val root = File(tmp.root, "bodies")
        if (root.exists()) throw IllegalStateException("C138Setup: the store root already exists")
        assertTrue(FileBodyArchive(root).putRows("account", "session", listOf(HistoryMessage(1, "user", "P01 words", 1.0))))
        val account = root.listFiles()!!.single { it.isDirectory }; val conversation = account.listFiles()!!.single { it.isDirectory }
        val commit = events.indexOfFirst { it.startsWith("commit:") }
        if (commit < 0) throw IllegalStateException("C138Setup: no commit record observed: $events")
        val order = listOf(".", rel(root), rel(account)).map { events.indexOf("sync:$it") }
        assertTrue("each new directory's entry is synced in its parent: $events", order.all { it >= 0 })
        assertEquals("outermost first: $events", order.sorted(), order)
        assertTrue("before the conversation's first staged file and its commit: $events", order.all { it < commit } &&
            order.all { it < events.indexOfFirst { e -> e.startsWith("write:" + rel(conversation)) } })
        assertEquals(listOf("P01 words"), FileBodyArchive(root).window("account", "session", Long.MAX_VALUE, 50)!!.messages.map { it.text })
    }

    @Test fun P02_aDirectoryThatCannotBeMadeRefusesTheWriteBeforeAnyCommit_refusal() {
        val root = File(tmp.root, "bodies").apply { writeText("a file where the store root would be") }
        assertFalse("a store whose root cannot be a directory refuses the write", FileBodyArchive(root).putRows("account", "session", listOf(HistoryMessage(1, "user", "P02", 1.0))))
        assertTrue("nothing was staged or committed: $events", events.none { it.startsWith("commit:") || it.startsWith("write:") })
        assertEquals("the file standing there is unchanged", "a file where the store root would be", root.readText())
    }

    @Test fun P03_aSecondWriteIntoAnExistingConversationSyncsNoAncestorAgain_regression() {
        val root = File(tmp.root, "bodies"); val store = FileBodyArchive(root)
        assertTrue(store.putRows("account", "session", listOf(HistoryMessage(1, "user", "first", 1.0))))
        val account = root.listFiles()!!.single { it.isDirectory }; val conversation = account.listFiles()!!.single { it.isDirectory }
        events.clear()
        assertTrue(store.putRows("account", "session", listOf(HistoryMessage(2, "assistant", "second", 2.0))))
        val synced = events.filter { it.startsWith("sync:") }.map { it.removePrefix("sync:") }
        assertTrue("no ancestor is synced again: $synced", synced.none { it == "." || it == rel(root) || it == rel(account) })
        assertTrue("the conversation's own entries are still synced: $synced", synced.any { it == rel(conversation) })
        assertEquals(listOf("first", "second"), FileBodyArchive(root).window("account", "session", Long.MAX_VALUE, 50)!!.messages.map { it.text })
    }

    @Test fun P04_aReplaceIntoNewDirectoriesSyncsEachInItsParentThenTheMove_contractOnly() {
        val target = File(File(File(tmp.root, "a"), "b"), "record.json")
        AtomicFiles.replace(target, "{\"v\":1}")
        val a = events.indexOf("sync:."); val b = events.indexOf("sync:a"); val move = events.indexOf("move:" + rel(target)); val last = events.lastIndexOf("sync:" + rel(target.parentFile))
        assertTrue("each new directory is synced in its parent, outermost first, before the record moves in: $events", a in 0 until b && b < move)
        assertTrue("and the move is synced in its own directory: $events", last > move)
        assertEquals("{\"v\":1}", target.readText())
    }
}
