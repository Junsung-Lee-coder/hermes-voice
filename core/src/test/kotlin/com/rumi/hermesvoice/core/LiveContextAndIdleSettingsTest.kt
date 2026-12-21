package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveSessionContext
import com.rumi.hermesvoice.core.live.LiveSessionUpdate
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.settings.WatchSettings
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*

class LiveContextAndIdleSettingsTest {
    @Test fun everyIdleSecondRoundTripsWithTenDefaultAndStrictBounds() {
        assertEquals(10,WatchSettings.fromJson("{}").liveIdleSeconds)
        for(n in 1..60) assertEquals(n,WatchSettings.fromJson(WatchSettings(liveIdleSeconds=n).toJson()).liveIdleSeconds)
        for(v in listOf("0","61","-1","1.5","\"10\"","null")) assertNull(v,WatchSettings.parse("{\"live_idle_seconds\":$v}"))
    }
    @Test fun contextUsesVisibleProjectionAndNeverTreatsToolsOrControlsAsDialogue() {
        val rows=org.json.JSONArray()
            .put(JSONObject().put("id",1).put("role","user").put("content","human quote NO_REPLY"))
            .put(JSONObject().put("id",2).put("role","user").put("content","hidden carrier").put("display_kind","hidden"))
            .put(JSONObject().put("id",3).put("role","tool").put("content","private tool"))
            .put(JSONObject().put("id",4).put("role","assistant").put("content","NO_REPLY"))
        val page=HistoryPage.parse(JSONObject().put("session_id","a").put("messages",rows))
        val context=LiveSessionContext("a")
        val output=context.page(page,true)
        assertEquals(1,output.size);assertTrue(output.single().content.contains("human quote NO_REPLY"));assertFalse(output.single().commentary)
        assertTrue(context.page(page,false).isEmpty());assertEquals(4,page.rawIds.size)
    }
    @Test fun canonicalArrivalDedupAndCrossSessionGuardDoNotUseSpeechOrTextEquality() {
        val context=LiveSessionContext("a")
        val final=HistoryMessage(10,"assistant","same text",1.0,finishReason="stop")
        val first=context.page(HistoryPage("a",listOf(final),1),false)
        assertTrue(first.single().commentary);assertFalse(context.ownFinal(10));assertTrue(context.page(HistoryPage("a",listOf(final),1),false).isEmpty())
        assertTrue(context.page(HistoryPage("a",listOf(final.copy(rowId=11)),1),false).single().commentary)
        try { context.page(HistoryPage("b",listOf(final),1),false);fail("other session") } catch(_:IllegalArgumentException){}
    }

    @Test fun hydratedDialogueDiffersFromAnIdenticalCurrentResult() {
        val context = LiveSessionContext("a")
        val user = HistoryMessage(1, "user", "London time?", 1.0)
        val old = HistoryMessage(2, "assistant", "London time is 7 pm", 2.0, finishReason = "stop")
        val initial = HistoryPage("a", listOf(user, old), 2, listOf(1L, 2L))
        val hydrated = context.page(initial, true)
        val result = old.copy(rowId = 3, timestamp = 3.0)
        val arrival = context.page(HistoryPage("a", listOf(result), 1), false).single()

        assertEquals(LiveSessionUpdate(true, "Session assistant: ${old.text}", 3), arrival)
        assertNotEquals("earlier answer and current result must have distinct content", arrival.content, hydrated.last().content)
        assertEquals(listOf(
            LiveSessionUpdate(false, "Earlier session user: ${user.text}", 1),
            LiveSessionUpdate(false, "Earlier session assistant: ${old.text}", 2)
        ), hydrated)
        assertTrue(context.page(initial, false).isEmpty())
        assertFalse(context.ownFinal(2))
        assertFalse(context.ownFinal(3))
    }

    @Test fun hydrationAndArrivalReoffersPreserveTheirLabelsAndExcerptRules() {
        val context = LiveSessionContext("a")
        val old = HistoryMessage(1, "assistant", "x" + "a".repeat(600), 1.0, finishReason = "stop")
        val initial = HistoryPage("a", listOf(old), 1)
        val hydrated = context.page(initial, true).single()
        assertEquals(LiveSessionUpdate(false, "Earlier session assistant (excerpt): ${"a".repeat(600)}", 1), hydrated)
        context.forget(old.rowId)
        assertEquals(hydrated, context.page(initial, true).single())
        assertTrue(context.page(initial, true).isEmpty())
        assertTrue(context.page(initial, false).isEmpty())

        val user = HistoryMessage(2, "user", "new question", 2.0)
        val result = old.copy(rowId = 3, timestamp = 3.0)
        val arrivals = HistoryPage("a", listOf(user, result), 2)
        val expected = listOf(
            LiveSessionUpdate(false, "Session user: ${user.text}", 2),
            LiveSessionUpdate(true, "Session assistant: ${result.text}", 3)
        )
        assertEquals(expected, context.page(arrivals, false))
        context.forget(user.rowId)
        context.forget(result.rowId)
        assertEquals(expected, context.page(arrivals, false))
        assertTrue(context.page(arrivals, false).isEmpty())
    }
}
