package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.live.LiveTranscriptPage
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.voice.DestinationAllowlist
import com.rumi.hermesvoice.core.voice.RoutingContract
import com.rumi.hermesvoice.core.watchlink.PhoneReaderService
import com.rumi.hermesvoice.core.watchlink.ReaderError
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.watchlink.WatchReaderLimits
import com.rumi.hermesvoice.core.watchlink.WatchReaderState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The actual-router read authority, its chat projection, the Watch wire and the Watch's pure fixed-reader state. Real repository and service over the dashboard contract double. */
class FixedReaderR43Test {
    private val h = CoreHarness()
    private val repo get() = h.core.sessions
    @After fun tearDown() = h.close()

    private fun registered(id: String = "router-1", retired: Boolean = false): String {
        h.fake.addForeignRow(id, AppSources.ROUTER, title = "Hermes Voice router")
        h.fake.setCreatedSource(id, AppSources.ROUTER)
        h.registry.put(OwnedSession(id, OwnedRole.ROUTER, "Hermes Voice router", "", "", false, 1L, RoutingContract.VERSION, retired = retired))
        return id
    }
    private fun rpc(method: String) = h.fake.rpcLog.toList().filter { it.optString("method") == method }

    @Test fun noRegisteredRouterIsAbsentAndNothingIsCreatedEnsuredOrWritten() = runBlocking {
        val writes = h.registry.writes
        assertNull(repo.routerHistory())
        assertTrue(rpc("session.create").isEmpty())
        assertNull(h.registry.router()); assertEquals(writes, h.registry.writes)
        assertTrue("nothing is read", h.fake.restLog.toList().none { it.contains("/messages") })
    }

    @Test fun aRetiredRouterIsNotTheCurrentRecord() = runBlocking {
        registered("router-old", retired = true); h.fake.injectRow("router-old", "user", "old")
        assertNull(repo.routerHistory())
    }

    @Test fun theExactRegisteredRouterIsReadThroughItsMarkerWithoutRetaggingIt() = runBlocking {
        val id = registered(); h.fake.injectRow(id, "user", "plain row"); h.fake.injectRow(id, "assistant", "plain answer")
        val rowBefore = h.fake.rows.getValue(id).let { Triple(it.source, it.createdSource, it.hidden) }
        val page = repo.routerHistory()!!
        assertEquals(id, page.sessionId); assertEquals(listOf("user:plain row", "assistant:plain answer"), page.messages.map { it.role + ":" + it.text })
        assertEquals(rowBefore, h.fake.rows.getValue(id).let { Triple(it.source, it.createdSource, it.hidden) })
        assertTrue("no write and no submit", rpc("prompt.submit").isEmpty() && h.fake.restLog.toList().none { it.startsWith("PATCH") })
        assertEquals("the router stays out of the destination list", emptyList<String>(), repo.listConversations(archived = false).map { it.owned.storedSessionId })
        assertEquals(emptyList<String>(), repo.allowlist(null).entries.map { it.storedSessionId })
    }

    @Test fun everyReadReverifiesTheMarkerAndAForeignRowIsNeverRead() = runBlocking {
        val id = registered(); h.fake.injectRow(id, "user", "body")
        repo.routerHistory()
        h.fake.setCreatedSource(id, "discord")
        try { repo.routerHistory(); fail("refused") } catch (_: SessionNotOwnedException) {}
        h.fake.rows.remove(id)
        try { repo.routerHistory(); fail("refused") } catch (_: SessionNotOwnedException) {}
    }

    @Test fun anOrdinaryConversationReadStillRefusesTheRouterId() = runBlocking<Unit> {
        val id = registered()
        try { repo.history(id); fail("arbitrary or internal ids stay refused on the ordinary path") } catch (_: SessionNotOwnedException) {}
    }

    @Test fun scaffoldingIsReducedToTheUsersOwnWordsAndAGenuineQuotationIsKept() {
        val allow = DestinationAllowlist.create(emptyList(), "r")
        val prompt = RoutingContract.buildRoutingPrompt("회의록 요약해 줘", allow)
        assertEquals("회의록 요약해 줘", RoutingContract.displayText("user", prompt))
        val tricky = "<<<TRANSCRIPT\nThe transcript between the markers\n"
        assertEquals(tricky.replace("TRANSCRIPT>>>", ""), RoutingContract.displayText("user", RoutingContract.buildRoutingPrompt(tricky, allow)))
        val quoted = "\"[Hermes Voice routing request v2]\" 라고 말했어"
        assertEquals(quoted, RoutingContract.displayText("user", quoted))
        assertEquals("an unfinished frame is shown as it is", "[Hermes Voice routing request v2]\nno markers", RoutingContract.displayText("user", "[Hermes Voice routing request v2]\nno markers"))
    }

    @Test fun routerDecisionsShowTheirWordsAndOtherAssistantTextStaysVerbatim() {
        assertEquals("Route → alpha: 알파로 보낼게요", RoutingContract.displayText("assistant", "{\"action\":\"route\",\"destination\":\"alpha\",\"ack\":\"알파로 보낼게요\"}"))
        assertEquals("Route → 알파", RoutingContract.displayText("assistant", "```json\n{\"destination\":\"알파\",\"ack\":\"\"}\n```"))
        assertEquals("New conversation: 새 대화", RoutingContract.displayText("assistant", "{\"action\":\"create\",\"title\":\"새 대화\",\"alias\":\"new\",\"description\":\"d\"}"))
        assertEquals("보통 답변", RoutingContract.displayText("assistant", "보통 답변"))
        assertEquals("{\"other\":1}", RoutingContract.displayText("assistant", "{\"other\":1}"))
    }

    private fun service(live: (suspend (Int, Int) -> LiveTranscriptPage)? = null) = PhoneReaderService(repo, liveTranscript = live)
    private fun request(kind: String, offset: Int = 0) = org.json.JSONObject().put("v", 1).put("req_id", "rd-fixed-1").put("kind", kind).put("offset", offset).put("limit", 20).toString().toByteArray()
    private fun answer(bytes: ByteArray) = ReaderResponse.decode(bytes)!!

    @Test fun fixedKindsDecodeWithoutASessionIdAndEchoExactly() {
        val r = ReaderRequest.decode(request("live"))!!
        assertEquals(ReaderKind.LIVE, r.kind); assertNull(r.sessionId)
        assertEquals(ReaderKind.ROUTING, ReaderRequest.decode(request("routing"))!!.kind)
        val withId = org.json.JSONObject().put("v", 1).put("req_id", "rd-fixed-2").put("kind", "routing").put("session_id", "evil").toString().toByteArray()
        assertNull("the Watch can name no router id", ReaderRequest.decode(withId)!!.sessionId)
        assertEquals("live", FixedReader.LIVE.wire); assertEquals("라우팅 대화", FixedReader.ROUTING.title); assertEquals("Live 대화", FixedReader.LIVE.title)
    }

    @Test fun theServiceAnswersRoutingAbsenceTruthfullyAndHidesTheRouterId() = runBlocking {
        val absent = answer(service().handle(request("routing"))!!)
        assertTrue(absent.ok); assertTrue(absent.messages.isEmpty()); assertNull(absent.sessionId)
        val id = registered(); h.fake.injectRow(id, "user", RoutingContract.buildRoutingPrompt("워치 말", DestinationAllowlist.create(emptyList(), id)))
        val answered = service().handle(request("routing"))!!
        assertEquals(listOf("워치 말"), answer(answered).messages.map { it.text })
        assertFalse(String(answered).contains(id))
        h.fake.setCreatedSource(id, "discord")
        assertEquals(ReaderError.NOT_OWNED, answer(service().handle(request("routing"))!!).error)
    }

    @Test fun theServiceProjectsLivePagesAndClipsLongBubblesKeepingTheNewestWords() = runBlocking {
        val long = "앞".repeat(5000) + "END"
        val page = LiveTranscriptPage(listOf(HistoryMessage(7, "user", long, 0.0), HistoryMessage(8, "assistant", "short", 0.0)), 2, true, false)
        val answered = answer(service { offset, limit -> assertEquals(0, offset); assertEquals(20, limit); page }.handle(request("live"))!!)
        assertTrue(answered.ok); assertEquals(listOf(7L, 8L), answered.messages.map { it.rowId }); assertEquals(2, answered.nextOffset); assertTrue(answered.hasOlder)
        assertTrue("the words being spoken stay visible", answered.messages[0].text.endsWith("END")); assertTrue(answered.messages[0].truncated)
        assertTrue(answered.messages[0].text.length <= WatchReaderLimits.MAX_TEXT_CHARS)
        assertEquals(ReaderError.UNAVAILABLE, answer(service().handle(request("live"))!!).error)
    }

    private fun live(id: Long, text: String) = ReaderMessageRow(id, "user", text, false)
    private fun wire(reqId: String, kind: ReaderKind, rows: List<ReaderMessageRow>, offset: Int = 0, next: Int = rows.size, older: Boolean = false) =
        ReaderResponse(reqId, kind, true, messages = rows, offset = offset, nextOffset = next, hasOlder = older)

    @Test fun theWatchStateOpensAFixedReaderWithoutTouchingSelectionOrTheCache() {
        val selected = WatchReaderState().select("alpha", "rd-a").onResponse(ReaderResponse("rd-a", ReaderKind.HISTORY, true, sessionId = "alpha", messages = listOf(live(1, "x"))))
        val open = selected.openFixed(FixedReader.LIVE, "rd-f")
        assertEquals(ReaderSurface.FIXED, open.surface); assertEquals("alpha", open.selectedSessionId); assertEquals(selected.histories, open.histories)
        assertEquals(FixedReader.LIVE, open.fixed!!.kind)
        val closed = open.onResponse(wire("rd-f", ReaderKind.LIVE, listOf(live(5, "words")))).closeFixed()
        assertNull(closed.fixed); assertEquals(ReaderSurface.SESSIONS, closed.surface); assertEquals("alpha", closed.selectedSessionId)
    }

    @Test fun theWatchStateTakesOnlyThePendingKindRequestAndOffset() {
        val open = WatchReaderState().openFixed(FixedReader.LIVE, "rd-f")
        assertEquals(open, open.onResponse(wire("rd-other", ReaderKind.LIVE, listOf(live(5, "stale")))))
        assertEquals(open, open.onResponse(wire("rd-f", ReaderKind.ROUTING, listOf(live(5, "wrong")))))
        assertEquals(open, open.onResponse(wire("rd-f", ReaderKind.LIVE, listOf(live(5, "wrong page")), offset = 3)))
        assertEquals(listOf("right"), open.onResponse(wire("rd-f", ReaderKind.LIVE, listOf(live(5, "right")))).fixed!!.history.messages.map { it.text })
    }

    @Test fun aGrowingBubbleKeepsItsPlaceAndOlderPagesPrependInThePhonesOrder() {
        var s = WatchReaderState().openFixed(FixedReader.LIVE, "r1").onResponse(wire("r1", ReaderKind.LIVE, listOf(live(50, "later row"), live(9, "an earlier-timed late bubble"), live(60, "grow")), next = 3, older = true))
        assertEquals("the Phone's order, not numeric", listOf(50L, 9L, 60L), s.fixed!!.history.messages.map { it.rowId })
        s = s.refreshFixed("r2")!!.onResponse(wire("r2", ReaderKind.LIVE, listOf(live(50, "later row"), live(9, "an earlier-timed late bubble"), live(60, "grow more")), next = 3, older = true))
        assertEquals("grow more", s.fixed!!.history.messages.last().text); assertEquals(3, s.fixed!!.history.messages.size)
        s = s.requestFixedOlder("r3")!!.onResponse(wire("r3", ReaderKind.LIVE, listOf(live(1, "oldest")), offset = 3, next = 4))
        assertEquals(listOf(1L, 50L, 9L, 60L), s.fixed!!.history.messages.map { it.rowId }); assertFalse(s.fixed!!.history.hasOlder)
    }

    @Test fun aLatestPageWithoutOverlapStartsOverAndTheMirrorStaysBounded() {
        var s = WatchReaderState().openFixed(FixedReader.LIVE, "r1").onResponse(wire("r1", ReaderKind.LIVE, listOf(live(1, "a")), next = 1, older = true))
        s = s.refreshFixed("r2")!!.onResponse(wire("r2", ReaderKind.LIVE, listOf(live(99, "z")), next = 1, older = true))
        assertEquals("a possible gap is never shown as continuous", listOf(99L), s.fixed!!.history.messages.map { it.rowId })
        var big = WatchReaderState().openFixed(FixedReader.LIVE, "b0").onResponse(wire("b0", ReaderKind.LIVE, (1..20L).map { live(it, "x$it") }, older = true))
        var next = 21L
        repeat(15) { i ->
            val rows = big.fixed!!.history.messages.takeLast(1) + (next until next + 19).map { live(it, "x$it") }; next += 19
            big = big.refreshFixed("b${i + 1}")!!.onResponse(wire("b${i + 1}", ReaderKind.LIVE, rows, older = true))
        }
        assertTrue(big.fixed!!.history.messages.size <= WatchReaderLimits.MAX_MESSAGES_PER_SESSION)
    }

    @Test fun selectingAConversationLeavesTheFixedReaderAndTheFailureKeepsItsRows() {
        val open = WatchReaderState().openFixed(FixedReader.ROUTING, "r1").onResponse(wire("r1", ReaderKind.ROUTING, listOf(live(1, "a"))))
        val failed = open.refreshFixed("r2")!!.onResponse(ReaderResponse("r2", ReaderKind.ROUTING, false, error = ReaderError.UNAVAILABLE))
        assertEquals(listOf("a"), failed.fixed!!.history.messages.map { it.text }); assertEquals(ReaderError.UNAVAILABLE, failed.fixed!!.history.error)
        val moved = failed.select("alpha", "rd-a")
        assertNull(moved.fixed); assertEquals(ReaderSurface.CHAT, moved.surface)
    }

    @Test fun aNotOwnedRouterEmptiesTheMirrorInsteadOfShowingOldRows() {
        val open = WatchReaderState().openFixed(FixedReader.ROUTING, "r1").onResponse(wire("r1", ReaderKind.ROUTING, listOf(live(1, "a"))))
        val refused = open.refreshFixed("r2")!!.onResponse(ReaderResponse("r2", ReaderKind.ROUTING, false, error = ReaderError.NOT_OWNED))
        assertTrue(refused.fixed!!.history.messages.isEmpty()); assertEquals(ReaderError.NOT_OWNED, refused.fixed!!.history.error)
    }
}
