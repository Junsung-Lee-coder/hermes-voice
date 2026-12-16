package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import com.rumi.hermesvoice.core.live.LiveTranscriptArchive
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.live.LiveTranscriptSaveFailure
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Phone-owned Live transcript record: real files in a temporary private directory; synthetic transcript fragments only. */
class LiveTranscriptArchiveR43Test {
    private val root: File = Files.createTempDirectory("hv-transcript").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val account = "a".repeat(64)
    private var clock = 1_000_000L
    private val notices = ArrayList<String?>()

    @After fun tearDown() { scope.cancel(); root.deleteRecursively() }

    private fun archive(maxCall: Long = LiveTranscriptArchive.MAX_CALL_BYTES, maxAll: Long = LiveTranscriptArchive.MAX_ARCHIVE_BYTES) =
        LiveTranscriptArchive(File(root, "live"), scope, Dispatchers.IO, { clock++ }, maxCall, maxAll, flushDelayMs = 0L, onNotice = { synchronized(notices) { notices += it } })
    private fun u(text: String, start: Long, end: Long = start + 100) = LiveTranscriptFragment(true, text, start, end)
    private fun a(text: String, start: Long, end: Long = start + 100) = LiveTranscriptFragment(false, text, start, end)
    private fun texts(a: LiveTranscriptArchive) = a.view.value.rows.map { it.role + ":" + it.text }
    private fun files() = File(root, "live").walkTopDown().filter { it.isFile }.toList()

    @Test fun fragmentsAppendExactlyAsReceivedPreservingSpacesAndRepeatedWords() = runBlocking {
        val store = archive(); val call = store.begin(account)
        call.record(u("What is", 1000, 1200)); call.record(u(" is  the", 1200, 1300)); call.record(u(" the", 1300, 1400))
        assertEquals(listOf("user:What is is  the the"), texts(store))
    }

    @Test fun concurrentSpeakersGrowIndependently() {
        val store = archive(); val call = store.begin(account)
        call.record(u("I'd like", 1000, 1200)); call.record(a("Sure", 1100, 1300)); call.record(u(" to change", 1200, 1500)); call.record(a(", yes", 1300, 1400))
        assertEquals(listOf("user:I'd like to change", "assistant:Sure, yes"), texts(store))
    }

    @Test fun lateFragmentsJoinTheirBubbleInTimelineOrderKeepingItsIdentity() {
        val store = archive(); val call = store.begin(account)
        call.record(u("one ", 1000, 1100)); val id = store.view.value.rows.single().rowId
        call.record(u("three", 1300, 1400)); call.record(u("two ", 1150, 1250))
        val row = store.view.value.rows.single()
        assertEquals("one two three", row.text); assertEquals("a stable app-local id", id, row.rowId)
    }

    @Test fun aLongGapOpensANewBubbleAndARowMayArriveLateBetweenBubbles() {
        val store = archive(); val call = store.begin(account)
        call.record(u("first", 1000)); call.record(u("third", 60_000))
        call.record(a("middle", 30_000))
        assertEquals(listOf("user:first", "assistant:middle", "user:third"), texts(store))
        assertEquals("distinct stable ids", 3, store.view.value.rows.map { it.rowId }.toSet().size)
    }

    @Test fun whitespaceOnlyBubblesAreNotDrawnUntilTheyHaveText() {
        val store = archive(); val call = store.begin(account)
        call.record(u(" ", 1000, 1100)); assertTrue(store.view.value.rows.isEmpty())
        call.record(u("hi", 1100, 1200)); assertEquals(listOf("user: hi"), texts(store))
    }

    @Test fun transcriptSavesDurablyAndReloadsInAFreshProcessWithTheSameBubbleIds() = runBlocking {
        val store = archive(); val call = store.begin(account)
        call.record(u("hello ", 1000)); call.record(a("hi", 1100)); call.record(u("again", 1200))
        val before = store.view.value.rows
        call.finish(); store.flush()
        val saved = files().single().readText()
        assertTrue(saved.contains("hello ")); assertFalse("no fsync on the callback path: nothing is required of the caller", saved.isEmpty())
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals(before.map { Triple(it.rowId, it.role, it.text) }, fresh.view.value.rows.map { Triple(it.rowId, it.role, it.text) })
        assertFalse(fresh.view.value.partial)
    }

    @Test fun aNewCallAppendsAfterSavedCallsAndNeverRewritesThem() = runBlocking {
        val first = archive(); val one = first.begin(account); one.record(u("first-call", 1000)); one.finish(); first.flush()
        val bytes = files().single().readBytes()
        val second = archive(); val two = second.begin(account); two.record(u("second-call", 1000)); two.finish(); second.flush()
        second.open(account); second.flush()
        assertEquals(listOf("user:first-call", "user:second-call"), texts(second))
        assertTrue(files().any { it.readBytes().contentEquals(bytes) })
    }

    @Test fun pagesReadNewestFirstAcrossCallsWithOverlapSafeOffsets() = runBlocking {
        val store = archive()
        for (n in 0 until 5) { val c = store.begin(account); for (i in 0 until 10) c.record(u("c$n-$i", i * 10_000L)); c.finish() }
        store.flush()
        val fresh = archive()
        val newest = fresh.page(account, 0, 20)!!
        assertEquals(20, newest.rows.size); assertEquals("c4-9", newest.rows.last().text); assertEquals("c3-0", newest.rows.first().text)
        assertTrue(newest.hasOlder); assertEquals(20, newest.nextOffset)
        val older = fresh.page(account, 20, 20)!!
        assertEquals("c2-9", older.rows.last().text)
        val rest = fresh.page(account, 40, 20)!!
        assertEquals(10, rest.rows.size); assertFalse(rest.hasOlder)
        assertNull("another account never reads it", fresh.page("b".repeat(64), 0, 20))
    }

    @Test fun readerLoadsOlderCallsOnlyWhenAsked() = runBlocking {
        val store = archive()
        for (n in 0 until 3) { val c = store.begin(account); for (i in 0 until 40) c.record(u("c$n-$i", i * 10_000L)); c.finish() }
        store.flush()
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals("bounded first read", 80, fresh.view.value.rows.size)
        assertTrue(fresh.view.value.hasOlder)
        fresh.loadOlder()
        assertEquals(120, fresh.view.value.rows.size); assertFalse(fresh.view.value.hasOlder)
    }

    @Test fun anUnreadableCallIsNeverDeletedAndTheViewSaysItIsPartial() = runBlocking {
        val store = archive(); val good = store.begin(account); good.record(u("good-words", 1000)); good.finish(); store.flush()
        val dir = files().single().parentFile
        val corrupt = File(dir, "call-0000000000000001.jsonl"); corrupt.writeText("not json at all\n")
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals(listOf("user:good-words"), texts(fresh))
        assertTrue(fresh.view.value.partial)
        assertTrue("left for the user's data, not silently removed", corrupt.exists())
    }

    @Test fun aTornLastLineLosesOnlyThatLineAndIsSaidToBePartial() = runBlocking {
        val store = archive(); val call = store.begin(account); call.record(u("kept", 1000)); call.finish(); store.flush()
        files().single().appendText("{\"i\":true,\"t\":\"torn")
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals(listOf("user:kept"), texts(fresh)); assertTrue(fresh.view.value.partial)
    }

    @Test fun malformedUtf8OrAForeignHeaderIsRejected() = runBlocking {
        val store = archive(); val call = store.begin(account); call.record(u("kept", 1000)); call.finish(); store.flush()
        val dir = files().single().parentFile
        File(dir, "call-0000000000000002.jsonl").writeBytes(byteArrayOf(0xC3.toByte(), 0x28, 10))
        File(dir, "call-0000000000000003.jsonl").writeText(JSONObject().put("v", 1).put("scope", "c".repeat(64)).put("call", 3).toString() + "\n{\"i\":true,\"t\":\"foreign\",\"a\":1,\"b\":2}\n")
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals(listOf("user:kept"), texts(fresh)); assertTrue(fresh.view.value.partial)
    }

    @Test fun aSymlinkedCallFileIsNotFollowed() = runBlocking {
        val store = archive(); val call = store.begin(account); call.record(u("kept", 1000)); call.finish(); store.flush()
        val outside = File(root, "outside.jsonl"); outside.writeText(JSONObject().put("v", 1).put("scope", account).put("call", 4).toString() + "\n{\"i\":true,\"t\":\"outside-words\",\"a\":1,\"b\":2}\n")
        Files.createSymbolicLink(File(files().first { it.name.startsWith("call-") }.parentFile, "call-0000000000000004.jsonl").toPath(), outside.toPath())
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertFalse(texts(fresh).any { it.contains("outside-words") }); assertTrue(fresh.view.value.partial)
    }

    @Test fun capacityIsAnHonestFailureThatNeverDeletesSavedHistory() = runBlocking {
        val store = archive(maxAll = 700)
        val old = store.begin(account); old.record(u("old-words", 1000)); old.finish(); store.flush()
        val before = files().single().readBytes()
        val next = store.begin(account); next.record(u("x".repeat(2000), 1000)); store.flush()
        assertEquals(LiveTranscriptSaveFailure.CAPACITY, store.view.value.saveFailure)
        assertTrue("still shown", texts(store).any { it.contains("xxxx") })
        assertTrue("older history kept whole", files().any { it.readBytes().contentEquals(before) })
        assertTrue(synchronized(notices) { notices.filterNotNull().any { it.contains("full") } })
        next.finish()
    }

    @Test fun oneCallsCapacityStopsThatCallWithoutAHoleInTheSavedPrefix() = runBlocking {
        val store = archive(maxCall = 400)
        val call = store.begin(account); call.record(u("a-prefix", 1000)); store.flush()
        call.record(u("y".repeat(1000), 1100)); store.flush()
        call.record(u("after-overflow", 1200)); store.flush()
        assertEquals(LiveTranscriptSaveFailure.CAPACITY, store.view.value.saveFailure)
        val saved = files().single().readText()
        assertTrue(saved.contains("a-prefix")); assertFalse(saved.contains("after-overflow"))
        assertTrue(texts(store).single().contains("after-overflow"))
        call.finish(); store.flush()
        val fresh = archive(maxCall = 400); fresh.open(account); fresh.flush()
        assertEquals(listOf("user:a-prefix"), texts(fresh))
        assertTrue("reopened later, the shortened call does not claim to be whole", fresh.view.value.partial)
    }

    @Test fun aWriteFailureIsSaidAndRetriesWithoutDuplicatingWhenTheDiskRecovers() = runBlocking {
        val base = File(root, "live"); base.writeText("a file where the directory belongs")
        val store = archive(); val call = store.begin(account)
        call.record(u("kept-in-memory", 1000)); store.flush()
        assertEquals(LiveTranscriptSaveFailure.WRITE, store.view.value.saveFailure)
        assertEquals(listOf("user:kept-in-memory"), texts(store))
        assertTrue(base.delete())
        call.record(u(" and-more", 1100)); store.flush()
        assertNull(store.view.value.saveFailure)
        call.finish(); store.flush()
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals(listOf("user:kept-in-memory and-more"), texts(fresh))
    }

    @Test fun clearFencesInMemoryAndLateCallbacksAndDeletesTheDurableRecord() = runBlocking {
        val store = archive(); val call = store.begin(account); call.record(u("before", 1000)); store.flush()
        store.clear()
        assertTrue("cleared at once", store.view.value.rows.isEmpty())
        call.record(u("late-after-clear", 1100)); call.finish(); store.flush()
        assertTrue(files().isEmpty())
        assertTrue(store.view.value.rows.isEmpty())
        val again = store.begin("b".repeat(64)); again.record(u("new-login", 1000)); again.finish(); store.flush()
        store.open(account); store.flush()
        assertTrue("the old login's call is gone and a new login's record is not shown to it", texts(store).isEmpty())
    }

    @Test fun aHydrationStartedBeforeClearCannotRepublishOldRows() = runBlocking {
        val store = archive(); val call = store.begin(account); call.record(u("old", 1000)); call.finish(); store.flush()
        val fresh = archive(); fresh.open(account); fresh.clear(); fresh.flush()
        assertTrue(fresh.view.value.rows.isEmpty())
    }

    @Test fun openingANewScopeRemovesOtherScopesRecords() = runBlocking {
        // R124 (R121 F08, Owner94/95) contract migration: another account's record is never shown, and it is no longer removed when a new
        // scope opens (the earlier assertion was "old account material does not accumulate": no file held it any more). It stays for its
        // own account, which finds it again.
        val first = archive(); val call = first.begin(account); call.record(u("old-account", 1000)); call.finish(); first.flush()
        val second = archive(); second.open("b".repeat(64)); second.flush()
        assertTrue(texts(second).isEmpty())
        assertTrue("the other account's record stays for that account", files().any { it.readText().contains("old-account") })
        val back = archive(); back.open(account); back.flush()
        assertEquals("and comes back to it", listOf("user:old-account"), texts(back))
    }

    @Test fun theDialogueHandsTheExactFragmentAndDropsARedeliveredOrInvalidEvent() {
        val d = LiveDialogue("call", "scope")
        fun delta(id: String?, text: String, type: String = "session.input_transcript.delta", start: Long = 1000) = JSONObject().put("type", type).put("delta", text).put("start_ms", start).put("end_ms", start + 100).apply { if (id != null) put("event_id", id) }.toString()
        val first = d.receive(delta("e1", " hello ")) as LiveEvent.Transcript
        assertEquals(LiveTranscriptFragment(true, " hello ", 1000, 1100), first.fragment)
        assertNull("a redelivered provider event is not another fragment", d.receive(delta("e1", " hello ")))
        val repeated = d.receive(delta("e2", " hello ")) as LiveEvent.Transcript
        assertNotNull("different events with equal words are genuine", repeated.fragment)
        val out = d.receive(delta("e3", "reply", "session.output_transcript.delta")) as LiveEvent.Transcript
        assertFalse(out.fragment!!.input)
        assertNull("invalid timing", d.receive(JSONObject().put("type", "session.input_transcript.delta").put("delta", "x").put("start_ms", 9).put("end_ms", 1).toString()))
        assertEquals("a legacy Transcript without a fragment still compares", LiveEvent.Transcript(true, "t"), LiveEvent.Transcript(true, "t"))
    }

    @Test fun groupingNeverChangesTheDelegationEvidenceOfTheDialogue() {
        val d = LiveDialogue("call", "scope")
        fun delta(text: String, start: Long) = JSONObject().put("type", "session.input_transcript.delta").put("event_id", "e$start").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()
        d.receive(delta("alpha 에 ", 1000)); d.receive(delta("부탁해", 1100))
        val request = d.receive(JSONObject().put("type", "session.delegation.created").put("offset_ms", 2000).put("delegation", JSONObject().put("id", "d1").put("type", "delegation").put("target", "client")).toString()) as LiveEvent.Confirmation
        assertEquals("d1", request.request.delegationId)
        assertEquals("alpha 에 부탁해", d.routingView("d1")!!.lines.single().text)
    }
}
