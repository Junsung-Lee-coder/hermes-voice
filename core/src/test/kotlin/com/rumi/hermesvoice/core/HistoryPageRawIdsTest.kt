package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.HistoryPage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryPageRawIdsTest {
    private fun page(vararg rows: String, returned: Int = rows.size) = HistoryPage.parse(
        JSONObject("{\"session_id\":\"s\",\"messages\":[" + rows.joinToString(",") + "],\"pagination\":{\"returned\":" + returned + "}}"),
    )

    @Test fun everyReturnedRowKeepsItsIdWhetherItIsShownOrNot() {
        val parsed = page(
            """{"id":11,"role":"user","content":"a"}""",
            """{"id":14,"role":"tool","content":"t"}""",
            """{"id":17,"role":"assistant","content":"b","display_kind":"hidden"}""",
            """{"id":20,"role":"assistant","content":"   "}""",
            """{"id":23,"role":"assistant","content":"c"}""",
        )
        assertEquals("only the shown rows are messages", listOf(11L, 23L), parsed.messages.map { it.rowId })
        assertEquals("the raw ids cover all five rows, in the server's order", listOf(11L, 14L, 17L, 20L, 23L), parsed.rawIds)
        assertEquals(5, parsed.returned)
    }

    @Test fun onlyAnUnfilledVisibleAssistantStopCanAcquireABody() {
        val parsed = page(
            """{"id":1,"role":"assistant","finish_reason":"stop","content":"  "}""",
            """{"id":2,"role":"user","finish_reason":"stop","content":""}""",
            """{"id":3,"role":"assistant","finish_reason":"stop","content":"","display_kind":"hidden"}""",
            """{"id":4,"role":"assistant","finish_reason":"stop","content":"","tool_calls":[{}]}""",
            """{"id":5,"role":"assistant","finish_reason":"error","content":""}""",
            """{"id":6,"role":"assistant","finish_reason":"stop","content":"raw","display_content":""}""",
            """{"id":7,"role":"assistant","finish_reason":"stop","content":null}""",
            """{"role":"assistant","finish_reason":"stop","content":""}""",
        )
        assertEquals(listOf(1L, 7L), parsed.blankStops)
        assertEquals(emptyList<Long>(), parsed.messages.map { it.rowId })
        assertEquals(listOf(3L), parsed.suppressed.map { it.rowId })
        assertEquals((1L..7L).toList(), parsed.rawIds)
    }

    @Test fun rowsWithoutAnIdAreNotInventedAndAnEmptyPageHasNone() {
        assertEquals(listOf(5L), page("""{"role":"user","content":"x"}""", """{"id":5,"role":"user","content":"y"}""").rawIds)
        assertEquals(emptyList<Long>(), page().rawIds)
    }
}
