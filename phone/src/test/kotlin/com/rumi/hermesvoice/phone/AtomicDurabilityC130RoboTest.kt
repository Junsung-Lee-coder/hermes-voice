package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.sessions.AtomicFiles
import com.rumi.hermesvoice.core.sessions.FileBodyArchive
import io.mockk.*
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config



/** Dynamic real public-API invocation contract + recovery fault controls.
 * F01/F02 are sync/ordering CONTRACT tests, NOT physical durability behavioral RED.
 * F03-F05 are logical recovery/visibility controls; no power-loss or process-death claim.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AtomicDurabilityC130RoboTest {
    @get:Rule val tmp = TemporaryFolder()
    private data class Write(val file: File, val sync: Boolean)
    private val writes = CopyOnWriteArrayList<Write>()
    private val moves = CopyOnWriteArrayList<Pair<File, File>>()
    private val events = CopyOnWriteArrayList<String>()
    @Before fun setup() {
        mockkObject(AtomicFiles)
        every { AtomicFiles.write(any(), any(), any()) } answers {
            val file = firstArg<File>(); val sync = thirdArg<Boolean>()
            callOriginal(); writes += Write(file, sync)
            val json=runCatching { org.json.JSONObject(secondArg<ByteArray>().toString(Charsets.UTF_8)) }.getOrNull()
            val commit=file.name in setOf("txn.json","txn.json.tmp") && json?.has("files")==true
            events += if(commit) "commit" else if(file.name.endsWith(".tmp")) "stage" else "other-write"
        }
        every { AtomicFiles.move(any(), any()) } answers {
            val from = firstArg<File>(); val to = secondArg<File>()
            callOriginal(); moves += from to to
            events += if(to.name=="txn.json") "commit-publish" else "apply-move"
        }
        val positive = File(tmp.root, "positive.tmp")
        AtomicFiles.write(positive, byteArrayOf(1), true)
        if (writes.singleOrNull()?.sync != true || !positive.readBytes().contentEquals(byteArrayOf(1))) throw C130Setup("actual AtomicFiles observer did not see positive synced write")
        writes.clear(); moves.clear(); events.clear()
    }
    @After fun cleanup() = unmockkObject(AtomicFiles)

    @Test fun F01_replaceRequestsSyncBeforeAtomicPublication_contractOnly() {
        val target = File(tmp.root, "replace.json")
        AtomicFiles.replace(target, "{\"v\":1}")
        if (target.readText() != "{\"v\":1}" || writes.isEmpty() || moves.isEmpty()) throw C130Setup("replace/observer did not complete")
        assertTrue("staging completes before publication",events.indexOf("stage") in 0 until events.indexOf("apply-move"))
        assertTrue("every replacement staging write requests real fd.sync before publication (API contract, not power-loss proof)", writes.all { it.sync })
    }
    @Test fun F02_bodyTransactionRequestsSyncedStagesAndCommit_contractOnly() {
        val archive = FileBodyArchive(File(tmp.root, "bodies"))
        if (!archive.putRows("account", "session", listOf(HistoryMessage(129, "user", "F02-words", 1.0)))) throw C130Setup("public write refused before assertion")
        if (writes.none { it.file.name in setOf("txn.json","txn.json.tmp") } || writes.none { it.file.name.endsWith(".tmp") } || moves.isEmpty()) throw C130Setup("transaction write observer incomplete")
        val commit=events.indexOf("commit")
        if(commit<0) throw C130Setup("complete transaction record not observed")
        assertTrue("every stage is complete before the commit record",events.withIndex().filter { it.value=="stage" }.all { it.index<commit })
        assertTrue("no target is applied before commit",events.withIndex().filter { it.value=="apply-move" }.all { it.index>commit })
        assertTrue("all stages, commit and completion records request sync; default false is not durable commit", writes.all { it.sync })
    }
    @Test fun F03_refusedStageKeepsPriorGeneration_behavioralRecoveryControl() {
        val archive = FileBodyArchive(File(tmp.root, "stage"))
        val old = HistoryMessage(129, "user", "old-owned", 1.0)
        if (!archive.putRows("account", "session", listOf(old))) throw C130Setup("prior generation missing")
        var injected = 0
        every { AtomicFiles.write(any(), any(), any()) } answers {
            if (firstArg<File>().name.endsWith(".tmp")) { injected++; throw IOException("C130 staged fixture refusal") }
            callOriginal()
        }
        val reported = archive.putRows("account", "session", listOf(old.copy(text = "new-not-committed")))
        if (injected == 0) throw C130Setup("stage refusal not reached")
        assertFalse("precommit refusal is not success", reported)
        val fresh = FileBodyArchive(File(tmp.root, "stage"))
        assertEquals(listOf("old-owned"), fresh.window("account", "session", Long.MAX_VALUE, 50)!!.messages.map { it.text })
    }
    @Test fun F04_committedApplyRefusalRecoversOnNextPublicAccess_behavioralRecoveryControl() {
        val root = File(tmp.root, "recover"); val archive = FileBodyArchive(root)
        val old = HistoryMessage(129, "user", "old-owned", 1.0)
        if (!archive.putRows("account", "session", listOf(old))) throw C130Setup("prior commit missing")
        var injected = false
        every { AtomicFiles.move(any(), any()) } answers {
            if (!injected) { injected = true; throw IOException("C130 postcommit apply refusal") }
            callOriginal()
        }
        val committed = archive.putRows("account", "session", listOf(old.copy(text = "new-committed"), HistoryMessage(257, "assistant", "other-bucket", 2.0)))
        if (!injected) throw C130Setup("postcommit boundary not reached")
        assertTrue("a whole recorded transaction is recoverably committed", committed)
        val fresh = FileBodyArchive(root)
        assertEquals(listOf("new-committed", "other-bucket"), fresh.window("account", "session", Long.MAX_VALUE, 50)!!.messages.map { it.text })
    }
    @Test fun F05_inProgressTmpIsNotACommittedScannerRecord_visibilityControl() = runBlocking {
        val target = File(tmp.root, "scan.json"); AtomicFiles.replace(target, "{\"word\":\"old\"}")
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        every { AtomicFiles.write(any(), any(), any()) } answers {
            callOriginal()
            if (firstArg<File>().name == "scan.json.tmp") {
                entered.countDown()
                if (!release.await(15, TimeUnit.SECONDS)) throw C130Setup("temporary-file fixture not released")
            }
        }
        val job = async(Dispatchers.IO) { AtomicFiles.replace(target, "{\"word\":\"new\"}") }
        try {
            if (!entered.await(10, TimeUnit.SECONDS)) throw C130Setup("writer was not held before move")
            val committedOnly = tmp.root.listFiles()!!.filter { it.name == "scan.json" }.map { it.readText() }
            assertEquals(listOf("{\"word\":\"old\"}"), committedOnly)
        } finally { release.countDown(); withTimeout(20_000) { job.await() } }
        assertEquals("{\"word\":\"new\"}", AtomicFiles.read(target))
    }
}
