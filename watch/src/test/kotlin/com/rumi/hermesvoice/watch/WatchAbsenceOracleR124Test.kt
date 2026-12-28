package com.rumi.hermesvoice.watch

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a strict observation of one store file found: only a completed read (or a file that was not there to begin with) can say ABSENT.
 *  C136 (audit129 A08): [VANISHED] is a file that was listed and went away while it was being read (a temporary file moved over its
 *  target at that instant): its words may now be in a file the listing did not cover, so it is never ABSENT on its own. */
internal enum class StoreObservation { ABSENT, PRESENT, UNKNOWN, VANISHED }

/**
 * R124 (R121 F13): whether [file] holds [text]. A file that is not there at the first look, or that was read whole without the text, is
 * ABSENT; a read the platform refuses (on some platforms a file being moved over at this very instant cannot be opened) is tried again a
 * bounded number of times; a read that never succeeds is UNKNOWN, never ABSENT. C136 (A08): a file that disappears during those reads is
 * VANISHED, never ABSENT. [read] is the reader (a test may refuse reads with it).
 */
internal fun observeStore(file: File, text: String, attempts: Int = 8, read: (File) -> ByteArray = { it.readBytes() }): StoreObservation {
    val needle = String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
    if (!file.exists()) return StoreObservation.ABSENT
    repeat(attempts) { attempt ->
        if (!file.exists()) return StoreObservation.VANISHED
        try {
            return if (String(read(file), Charsets.ISO_8859_1).contains(needle)) StoreObservation.PRESENT else StoreObservation.ABSENT
        } catch (_: IOException) {
            if (!file.exists()) return StoreObservation.VANISHED
            Thread.sleep(20L * (attempt + 1))
        }
    }
    return StoreObservation.UNKNOWN
}

/** True when some of [files] holds [text]; an unobservable file fails the check instead of counting as absence. A fixed listing cannot be
 *  taken again, so a file that vanished while it was read fails it too (C136 A08): use the [list] form to have it listed again. */
internal fun anyStoreHolds(files: List<File>, text: String, read: (File) -> ByteArray = { it.readBytes() }): Boolean =
    anyStoreHolds({ files }, text, read, rescans = 1)

/**
 * C136 (A08): as above over a store that is listed afresh by [list]: a scan in which some listed file vanished since the listing decides
 * nothing; the store is listed and scanned again, a bounded [rescans] times, and a store that keeps changing under every scan fails the
 * check (its content is unknown) rather than counting as absence.
 */
internal fun anyStoreHolds(list: () -> List<File>, text: String, read: (File) -> ByteArray = { it.readBytes() }, rescans: Int = 8): Boolean {
    repeat(rescans) { attempt ->
        var present = false
        var vanished: String? = null
        // A listed file that is already gone at its first look was moved or removed since the listing: that is no absence either.
        for (f in list()) when (if (f.exists()) observeStore(f, text, read = read) else StoreObservation.VANISHED) {
            StoreObservation.PRESENT -> present = true
            StoreObservation.ABSENT -> {}
            StoreObservation.VANISHED -> vanished = f.name
            StoreObservation.UNKNOWN -> throw AssertionError("store file ${f.name} could not be read: its content is unknown, not absent")
        }
        if (present) return true
        if (vanished == null) return false
        Thread.sleep(20L * (attempt + 1))
    }
    throw AssertionError("store files kept vanishing while they were read ($rescans scans): the content is unknown, not absent")
}

/** The strict oracle itself, on real files in a private temporary directory: it must fail closed on a read it cannot complete. */
class WatchAbsenceOracleR124Test {
    private val dir: File = Files.createTempDirectory("hv-r124-oracle").toFile()

    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun O01_aFileThatIsGoneIsAbsent() {
        assertEquals(StoreObservation.ABSENT, observeStore(File(dir, "gone.json"), "r124 words"))
    }

    @Test fun O02_aFileHoldingTheTextIsPresentAndOneReadWholeWithoutItIsAbsent() {
        val holding = File(dir, "holding.json").apply { writeText("{\"text\":\"r124 kept words\"}") }
        val other = File(dir, "other.json").apply { writeText("{\"text\":\"something else\"}") }
        assertEquals(StoreObservation.PRESENT, observeStore(holding, "r124 kept words"))
        assertEquals(StoreObservation.ABSENT, observeStore(other, "r124 kept words"))
        assertTrue(anyStoreHolds(listOf(other, holding), "r124 kept words"))
    }

    @Test fun O03_aFileThatCannotBeReadIsUnknownAndFailsAnAbsenceCheck() {
        val refused = File(dir, "refused.json").apply { writeText("{\"text\":\"r124 kept words\"}") }
        val never: (File) -> ByteArray = { throw IOException("r124 harness: read refused") }
        assertEquals("a read that never succeeds is unknown, not absent", StoreObservation.UNKNOWN, observeStore(refused, "r124 kept words", attempts = 3, read = never))
        val failed = runCatching { anyStoreHolds(listOf(refused), "r124 kept words", read = never) }.exceptionOrNull()
        assertTrue("an absence check over an unreadable file fails instead of passing: $failed", failed is AssertionError)
    }

    @Test fun O04_aRefusalThatEndsIsReadAgainAndCounted() {
        val file = File(dir, "moving.json").apply { writeText("{\"text\":\"r124 kept words\"}") }
        val refusals = AtomicInteger(2)
        val flaky: (File) -> ByteArray = { f -> if (refusals.getAndDecrement() > 0) throw IOException("r124 harness: being replaced") else f.readBytes() }
        assertEquals(StoreObservation.PRESENT, observeStore(file, "r124 kept words", read = flaky))
    }

    /** C136 (audit129 A08): a temporary file that is moved over its target while the scan reads it says nothing about absence; the
     *  store is listed again and the words are found where they went. */
    @Test fun O05_aFileMovedAwayDuringItsReadIsListedAgainNotCountedAbsent() {
        val target = File(dir, "meta.json").apply { writeText("{\"text\":\"older words\"}") }
        val temp = File(dir, "meta.json.tmp").apply { writeText("{\"text\":\"r136 moved words\"}") }
        val listed = AtomicInteger()
        val list: () -> List<File> = { listed.incrementAndGet(); dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name } }
        // The first listing reads the target first (old words), then the temporary file, which is moved over the target at that instant.
        val moving: (File) -> ByteArray = { f ->
            if (f == temp && temp.exists()) { Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); throw IOException("r136 harness: moved away") }
            f.readBytes()
        }
        assertTrue("words moved onto a file read earlier in the scan are found by listing again, not reported absent",
            anyStoreHolds(list, "r136 moved words", read = moving))
        assertTrue("the store was actually listed again", listed.get() >= 2)
        assertEquals(StoreObservation.ABSENT, observeStore(File(dir, "never.json"), "r136 moved words"))
    }

    /** The same move between the listing and the first look at the temporary file: the listing names no file that holds the words any more. */
    @Test fun O06_aListedFileMovedAwayBeforeItsFirstLookIsListedAgainNotCountedAbsent() {
        val target = File(dir, "meta.json")
        val temp = File(dir, "meta.json.tmp").apply { writeText("{\"text\":\"moved before the look\"}") }
        val listed = AtomicInteger()
        val list: () -> List<File> = {
            val files = dir.listFiles().orEmpty().filter { it.isFile }
            if (listed.incrementAndGet() == 1) Files.move(temp.toPath(), target.toPath())
            files
        }
        assertTrue("the words are found where they went", anyStoreHolds(list, "moved before the look"))
        assertEquals("the store was listed again", 2, listed.get())
        assertTrue(target.delete())
        assertEquals("a store that is really empty still says so", false, anyStoreHolds(list, "moved before the look"))
    }
}
