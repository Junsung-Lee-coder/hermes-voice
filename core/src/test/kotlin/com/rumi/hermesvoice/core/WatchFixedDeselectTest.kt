package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.ReaderSessionsState
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.watchlink.WatchReaderState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchFixedDeselectTest {
    @Test fun eitherFixedEntryClearsSelectionAndKeepsTheOrdinaryCache() {
        val row = ReaderSessionRow("alpha-id", "Alpha", "alpha", "", 0.0)
        val message = ReaderMessageRow(1, "assistant", "cached message", false)
        val list = WatchReaderState(surface = ReaderSurface.SESSIONS,
            sessions = ReaderSessionsState(rows = listOf(row), status = LoadStatus.READY))
        val history = ReaderResponse("rd-history", ReaderKind.HISTORY, true, sessionId = row.id,
            messages = listOf(message))
        val selected = list.select(row.id, history.reqId).onResponse(history)
            .refreshLatest("rd-late")!!.showSurface(ReaderSurface.SESSIONS)
        assertEquals(listOf(message), selected.selectedHistory?.messages)

        for (kind in FixedReader.entries) {
            val opened = selected.openFixedFromList(kind, "rd-fixed")
            assertNull(opened.selectedSessionId)
            assertEquals(selected.histories, opened.histories)
            assertEquals(selected.sessions, opened.sessions)
            assertEquals(ReaderSurface.FIXED, opened.surface)
            assertEquals(kind, opened.fixed?.kind)
            assertEquals(LoadStatus.LOADING, opened.fixed?.history?.status)
            assertEquals("rd-fixed", opened.fixed?.history?.pendingReqId)

            val late = history.copy(reqId = "rd-late", messages = listOf(message.copy(text = "late message")))
            assertEquals(opened, opened.onResponse(late))

            val closed = opened.closeFixed()
            assertEquals(ReaderSurface.SESSIONS, closed.surface)
            assertNull(closed.selectedSessionId)
            assertNull(closed.fixed)

            val reselected = opened.select(row.id, "rd-return")
            assertEquals(ReaderSurface.CHAT, reselected.surface)
            assertEquals(row.id, reselected.selectedSessionId)
            assertNull(reselected.fixed)
            assertEquals(listOf(message), reselected.selectedHistory?.messages)
        }
    }

    @Test fun openingWithNothingSelectedMatchesThePrimitive() {
        val list = WatchReaderState(surface = ReaderSurface.SESSIONS)
        for (kind in FixedReader.entries) {
            assertEquals(list.openFixed(kind, "rd-fixed"), list.openFixedFromList(kind, "rd-fixed"))
        }
    }
}
