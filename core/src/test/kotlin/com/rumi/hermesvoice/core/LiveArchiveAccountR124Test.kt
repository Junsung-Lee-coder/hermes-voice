package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveTranscriptArchive
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R124 (R121 F08/F09, Owner94/95): the Phone's Live transcript record on real files in a private temporary directory, synthetic
 * fragments only. A record belongs to its account: another account opening the store neither sees nor removes it, and the same account
 * finds it again. There is no total size after which new speech stops being saved (a long-used account's 64 MiB of earlier calls stand
 * in as one padding file, which is not a call file); a real write failure stays an honest failure (LiveTranscriptArchiveR43Test).
 */
class LiveArchiveAccountR124Test {
    private val root: File = Files.createTempDirectory("hv-r124-live").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val accountA = "a".repeat(64)
    private val accountB = "b".repeat(64)
    private var clock = 2_000_000L

    @After fun tearDown() { scope.cancel(); root.deleteRecursively() }

    private fun archive() = LiveTranscriptArchive(File(root, "live"), scope, Dispatchers.IO, { clock++ }, flushDelayMs = 0L)
    private fun u(text: String, start: Long) = LiveTranscriptFragment(true, text, start, start + 100)
    private fun texts(a: LiveTranscriptArchive) = a.view.value.rows.map { it.text }

    @Test fun L01_anotherAccountOpeningTheStoreKeepsThisAccountsTranscriptForItsReturn() = runBlocking {
        val first = archive(); val call = first.begin(accountA); call.record(u("r124 account a words", 1000)); call.finish(); first.flush()
        val other = archive(); other.open(accountB); other.flush()
        assertTrue("the other account sees none of it", texts(other).none { it.contains("r124 account a words") })
        val back = archive(); back.open(accountA); back.flush()
        assertEquals("the first account's saved transcript is still there for it", listOf("r124 account a words"), texts(back))
    }

    @Test fun L02_newSpeechIsSavedWhenTheAccountsSavedTranscriptsPassSixtyFourMebibytes() = runBlocking {
        val dir = File(File(root, "live"), accountA).apply { mkdirs() }
        RandomAccessFile(File(dir, "earlier-calls.pad"), "rw").use { it.setLength(64L * 1024 * 1024) }
        val store = archive(); val call = store.begin(accountA); call.record(u("r124 words after sixty four mebibytes", 1000)); call.finish(); store.flush()
        assertNull("no capacity failure is reported", store.view.value.saveFailure)
        val fresh = archive(); fresh.open(accountA); fresh.flush()
        assertEquals("the new speech is on disk for a fresh process", listOf("r124 words after sixty four mebibytes"), texts(fresh))
    }

    @Test fun L03_aSavedTranscriptIsNeverShownToAnotherAccount() = runBlocking {
        val first = archive(); val call = first.begin(accountA); call.record(u("r124 private a words", 1000)); call.finish(); first.flush()
        val other = archive(); other.open(accountB); other.flush()
        assertTrue("nothing of another account is shown", texts(other).isEmpty())
        assertNull("a page of another account's record is not served while this one is open", other.page(accountA, 0, 20))
    }
}
