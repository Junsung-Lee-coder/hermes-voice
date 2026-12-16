package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Identity dedup keeps a bounded memory of event ids and must never refuse a new caption delta because of it: a long call keeps its record and its task boundary. */
class LiveCaptionIdentityR44Test {
    private val dialogue = LiveDialogue("call", "scope")
    private fun delta(id: Int, input: Boolean = false, text: String = "말 ", at: Long = id.toLong()) = dialogue.receive(JSONObject()
        .put("type", if (input) "session.input_transcript.delta" else "session.output_transcript.delta").put("event_id", "e$id").put("delta", text).put("start_ms", at).put("end_ms", at + 1).toString())

    @Test fun everyIdentifiedCaptionOfALongCallReachesTheRecord() {
        for (id in 0 until 5000) {
            val event = delta(id)
            assertTrue("delta $id", event is LiveEvent.Transcript)
            assertEquals("delta $id", "말 ", (event as LiveEvent.Transcript).fragment?.text)
        }
    }

    @Test fun aRecentReplayIsStillDroppedInALongCall() {
        for (id in 0 until 5000) delta(id)
        assertNull(delta(4999))
    }

    @Test fun aRequestLateInALongCallIsStillTheTask() {
        for (id in 0 until 5000) delta(id)
        delta(5000, input = true, text = "alpha 에 회의록 요약 부탁해", at = 6000)
        val notice = dialogue.receive(JSONObject().put("type", "session.delegation.created").put("offset_ms", 6002)
            .put("delegation", JSONObject().put("id", "d1").put("type", "delegation").put("target", "client")).toString())
        assertNotNull("the words of the notice are there", notice)
        assertEquals("d1", (notice as LiveEvent.Confirmation).request.delegationId)
        assertEquals("alpha 에 회의록 요약 부탁해", dialogue.routingView("d1")!!.lines.last().text)
    }
}
