package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.core.live.LiveTranscriptArchive
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.watchlink.PhoneReaderService
import com.rumi.hermesvoice.core.watchlink.ReaderError
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.watchlink.WatchReaderState
import com.rumi.hermesvoice.core.watchlink.LoadStatus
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

/** Independent-review F3, F4, F5 and the Live marker at the record, service, wire and reducer: real files in a temporary directory, the real service and reducer, and the gateway port over the dashboard double. */
class LiveRecordRepairR44Test {
    private val h = CoreHarness()
    private val root: File = Files.createTempDirectory("hv-r44").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val account = "a".repeat(64)
    private var clock = 1_000_000L
    @After fun tearDown() { scope.cancel(); root.deleteRecursively(); h.close() }

    private fun archive() = LiveTranscriptArchive(File(root, "live"), scope, Dispatchers.IO, { clock++ }, flushDelayMs = 0L)
    private fun service(store: LiveTranscriptArchive) = PhoneReaderService(h.core.sessions, liveTranscript = { offset, limit -> store.page(account, offset, limit) })
    private fun request(reqId: String) = JSONObject().put("v", 1).put("req_id", reqId).put("kind", "live").put("offset", 0).put("limit", 20).toString().toByteArray()
    private fun rows(a: LiveTranscriptArchive) = a.view.value.rows.map { it.role + ":" + it.text }

    @Test fun F3_01_aTotalReadFailureIsATypedFailureFromServiceThroughReducer() = runBlocking {
        File(root, "live").writeText("a file where the record's directory belongs")
        val bytes = service(archive()).handle(request("rd-fixed-fail"))!!
        val response = ReaderResponse.decode(bytes)!!
        assertFalse("not an empty success", response.ok)
        assertEquals(ReaderError.UNAVAILABLE, response.error)
        val state = WatchReaderState().openFixed(FixedReader.LIVE, "rd-fixed-fail").onResponse(response)
        assertEquals(LoadStatus.ERROR, state.fixed!!.history.status)
        assertEquals(ReaderError.UNAVAILABLE, state.fixed!!.history.error)
    }

    @Test fun F3_02_aLaterFailedReadKeepsTheMirrorsRowsAndSaysSo() = runBlocking {
        File(root, "live").writeText("a file where the record's directory belongs")
        val first = ReaderResponse("rd-fixed-rows", ReaderKind.LIVE, true, messages = listOf(ReaderMessageRow(7, "user", "shown", false)), nextOffset = 1)
        val open = WatchReaderState().openFixed(FixedReader.LIVE, "rd-fixed-rows").onResponse(first)
        val failed = open.refreshFixed("rd-fixed-next")!!.onResponse(ReaderResponse.decode(service(archive()).handle(request("rd-fixed-next"))!!)!!)
        assertEquals(listOf("shown"), failed.fixed!!.history.messages.map { it.text })
        assertEquals(LoadStatus.ERROR, failed.fixed!!.history.status)
    }

    @Test fun F3_03_anUnreadableCallIsCarriedOnTheWireAsPartial() = runBlocking {
        val store = archive(); val call = store.begin(account)
        call.record(LiveTranscriptFragment(true, "good-words", 1000, 1100)); call.finish(); store.flush()
        val dir = File(File(root, "live"), account)
        File(dir, "call-0000000000000001.jsonl").writeText("not a call record\n")
        val bytes = service(archive()).handle(request("rd-fixed-part"))!!
        val response = ReaderResponse.decode(bytes)!!
        assertTrue(response.ok)
        assertEquals(listOf("good-words"), response.messages.map { it.text })
        assertTrue("the partial state is on the wire", JSONObject(String(bytes)).optBoolean("partial"))
    }

    @Test fun F3_04_rowsInMemoryWithAnUnreadableSavedRecordAreSentAsPartial() = runBlocking {
        File(root, "live").writeText("a file where the record's directory belongs")
        val store = archive(); val call = store.begin(account)
        call.record(LiveTranscriptFragment(true, "speaking-now", 1000, 1100))
        val bytes = service(store).handle(request("rd-fixed-live"))!!
        val response = ReaderResponse.decode(bytes)!!
        assertTrue("what is being said can still be shown", response.ok)
        assertEquals(listOf("speaking-now"), response.messages.map { it.text })
        assertTrue("but not as if the saved record were whole", JSONObject(String(bytes)).optBoolean("partial"))
        call.finish()
    }

    @Test fun F3_05_aWholeRecordIsNotPartialOnTheWire() = runBlocking {
        val store = archive(); val call = store.begin(account)
        call.record(LiveTranscriptFragment(true, "good-words", 1000, 1100)); call.finish(); store.flush()
        val bytes = service(archive()).handle(request("rd-fixed-good"))!!
        assertEquals(listOf("good-words"), ReaderResponse.decode(bytes)!!.messages.map { it.text })
        assertFalse(JSONObject(String(bytes)).optBoolean("partial"))
    }

    private fun selectedThenReading(): WatchReaderState {
        val selected = WatchReaderState().select("alpha", "rd-a").onResponse(ReaderResponse("rd-a", ReaderKind.HISTORY, true, sessionId = "alpha", messages = listOf(ReaderMessageRow(1, "user", "x", false))))
        return selected.openFixed(FixedReader.LIVE, "rd-f").onResponse(ReaderResponse("rd-f", ReaderKind.LIVE, true, messages = listOf(ReaderMessageRow(5, "user", "words", false)), nextOffset = 1))
    }

    @Test fun F4_01_notOwnedWhileAFixedReaderIsOpenKeepsTheReaderAndDropsTheSelection() {
        val refused = selectedThenReading().refreshLatest("rd-b")!!.onResponse(ReaderResponse("rd-b", ReaderKind.HISTORY, false, error = ReaderError.NOT_OWNED, sessionId = "alpha"))
        assertEquals("the user did not leave the reader", ReaderSurface.FIXED, refused.surface)
        assertEquals(FixedReader.LIVE, refused.fixed!!.kind)
        assertEquals(listOf("words"), refused.fixed!!.history.messages.map { it.text })
        assertNull("the conversation is gone", refused.selectedSessionId)
        assertTrue(refused.histories.isEmpty())
        assertTrue("the list reloads", refused.sessions.stale)
    }

    @Test fun F4_02_theSurfaceAndFixedStateAgreeAfterEveryNotOwnedAnswer() {
        val reading = selectedThenReading().refreshLatest("rd-b")!!.onResponse(ReaderResponse("rd-b", ReaderKind.HISTORY, false, error = ReaderError.NOT_OWNED, sessionId = "alpha"))
        assertEquals("fixed is set only on the fixed surface", reading.surface == ReaderSurface.FIXED, reading.fixed != null)
        val chat = WatchReaderState().select("alpha", "rd-a").onResponse(ReaderResponse("rd-a", ReaderKind.HISTORY, false, error = ReaderError.NOT_OWNED, sessionId = "alpha"))
        assertEquals("an open conversation still falls back to the list", ReaderSurface.SESSIONS, chat.surface)
        assertNull(chat.fixed); assertNull(chat.selectedSessionId)
    }

    private fun out(text: String, start: Long, end: Long, id: String) = JSONObject().put("type", "session.output_transcript.delta").put("event_id", id).put("delta", text).put("start_ms", start).put("end_ms", end).toString()

    @Test fun F5_01_aControlLikeFragmentReachesTheDisplayRecordAndChangesNoDialogueState() {
        val d = LiveDialogue("c", "s")
        d.receive(out("It stays", 0, 100, "a"))
        val raw = out(" silent.", 100, 200, "b")
        val event = d.receive(raw) as? LiveEvent.Transcript
        assertNotNull("the exact-text record gets it", event)
        assertEquals(LiveTranscriptFragment(false, " silent.", 100, 200), event!!.fragment)
        assertEquals("authority and context text are unchanged", "It stays", event.text)
        assertEquals("replay text is unchanged", listOf(LiveTextMessage("assistant", "It stays")), d.textContext())
        assertNull("a redelivered event is not recorded twice", d.receive(raw))
    }

    @Test fun F5_05_aWholeMarkerDeltaIsRecordedExactlyAndChangesNoDialogueState() {
        val d = LiveDialogue("c", "s")
        val event = d.receive(out("NO_REPLY", 0, 100, "a")) as? LiveEvent.Transcript
        assertEquals(LiveTranscriptFragment(false, "NO_REPLY", 0, 100), event?.fragment)
        assertEquals("", event!!.text)
        assertTrue(d.textContext().isEmpty())
    }

    @Test fun F5_02_theRecordKeepsAMarkerShapedAssistantBubbleExactly() = runBlocking {
        val store = archive(); val call = store.begin(account)
        call.record(LiveTranscriptFragment(false, "NO_REPLY", 1000, 1100))
        assertEquals(listOf("assistant:NO_REPLY"), rows(store))
        call.record(LiveTranscriptFragment(false, " was the old name", 1100, 1200))
        assertEquals(listOf("assistant:NO_REPLY was the old name"), rows(store))
        call.finish(); store.flush()
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals(listOf("assistant:NO_REPLY was the old name"), rows(fresh))
    }

    @Test fun F5_03_aMarkerShapedBubbleStaysAfterReload() = runBlocking {
        val store = archive(); val call = store.begin(account)
        call.record(LiveTranscriptFragment(false, "[SILENT]", 1000, 1100)); call.finish(); store.flush()
        val fresh = archive(); fresh.open(account); fresh.flush()
        assertEquals(listOf("assistant:[SILENT]"), rows(fresh))
    }

    @Test fun F5_04_aPersonSayingAMarkerIsNotAControl() {
        val store = archive(); val call = store.begin(account)
        call.record(LiveTranscriptFragment(true, "NO_REPLY", 1000, 1100))
        assertEquals(listOf("user:NO_REPLY"), rows(store))
        call.finish()
    }

    private fun work() = runBlocking { h.core.sessions.createConversation("Work", "work", "") }.storedSessionId
    private fun liveParams() = h.fake.rpcLog.toList().last { it.optString("method") == "prompt.submit" }.getJSONObject("params")

    @Test fun M_01_sendLiveMarksThePlainBodyOnceAndLeavesTheContextUnmarked() = runBlocking {
        val id = work()
        h.core.sessions.sendLive(id, "회의록 요약 부탁해", "User: 회의록 요약 부탁해").release()
        assertEquals("🎙 회의록 요약 부탁해", h.fake.rawPrompts.last().second)
        assertEquals("User: 회의록 요약 부탁해", liveParams().getString("voice_context"))
        assertEquals("voice-live", liveParams().getString("surface"))
    }

    @Test fun M_02_sendLiveDoesNotDoubleMarkAnAlreadyMarkedBody() = runBlocking {
        val id = work()
        h.core.sessions.sendLive(id, "🎙 이미 표시됨", "context").release()
        assertEquals("🎙 이미 표시됨", h.fake.rawPrompts.last().second)
    }

    @Test fun M_03_typedTextStaysUnmarked() = runBlocking {
        val id = work()
        h.core.sessions.sendMessage(id, "typed words").release()
        assertEquals("typed words", h.fake.rawPrompts.last().second)
    }
}
