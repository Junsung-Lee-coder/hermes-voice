package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.core.live.WatchDirectLive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTranscriptNormalizationDialogueTest {
    @Test fun combinedAndRoleTaggedFinalsCrossDirectRelayAsCaptionDataOnly() {
        val relay = WatchDirectLive.EventRelay(0, normalizeTranscripts = true)
        val dialogue = LiveDialogue("call", "scope")
        fun receive(raw: String, time: Long) =
            relay.forwardAll(raw, time).flatMap(dialogue::receiveAll)

        assertEquals(1, receive("""{"type":"input_transcript.added","item":{"text":"Japan"}}""", 10).size)
        assertEquals(1, receive("""{"type":"output_transcript.added","item":{"text":"Tok"}}""", 20).size)
        val done = """{"type":"turn.done","event_id":"final","user_transcript":"Japan capital","assistant_transcript":"Tokyo","delegation":{"target":"client"}}"""
        val finals = receive(done, 30).map { it as LiveEvent.Transcript }
        assertEquals(listOf(" capital", "yo"), finals.map { it.fragment?.text })
        assertTrue(finals.all { it.displayOnly })
        assertTrue(receive(done, 40).isEmpty())
        assertEquals(listOf(LiveTextMessage("user", "Japan capital"), LiveTextMessage("assistant", "Tokyo")),
            dialogue.voiceContext())
        assertTrue(dialogue.textContext().isEmpty())
        assertNull(dialogue.releaseWaiting())
        val finalOnly = """{"type":"turn.done","turn":{"role":"assistant","transcript":"Seoul"}}"""
        assertEquals("Seoul", (receive(finalOnly, 50).single() as LiveEvent.Transcript).fragment?.text)
        assertTrue(receive(finalOnly, 60).isEmpty())
    }

    @Test fun directRelayKeepsFramelessFinalsWithTheirOriginalSpeakerRuns() {
        val relay = WatchDirectLive.EventRelay(0, normalizeTranscripts = true, framelessTurns = true)
        val dialogue = LiveDialogue("call", "scope")
        fun receive(raw: String, time: Long): List<LiveEvent.Transcript> =
            relay.forwardAll(raw, time).flatMap(dialogue::receiveAll).map { it as LiveEvent.Transcript }

        receive("""{"type":"input_transcript.added","item":{"text":"파란"},"start_ms":10,"end_ms":11}""", 10)
        receive("""{"type":"input_transcript.added","item":{"text":"사과"},"start_ms":12,"end_ms":13}""", 12)
        receive("""{"type":"output_transcript.added","item":{"text":"황금"},"start_ms":20,"end_ms":21}""", 20)
        val done = """{"type":"turn.done","turn":{"id":"first","user_transcript":"파란　사과","assistant_transcript":"황금 열쇠"}}"""
        assertTrue(receive(done, 30).all { it.displayOnly })
        receive("""{"type":"input_transcript.added","item":{"text":"일본 수도?"}}""", 40)
        assertTrue(receive(done.replace("first", "repeated"), 41).isEmpty())
        receive("""{"type":"output_transcript.added","item":{"text":"도"}}""", 50)
        receive("""{"type":"turn.done","turn":{"id":"second","user_transcript":"일본 수도?","assistant_transcript":"도쿄"}}""", 60)
        assertTrue(receive("""{"type":"turn.done","turn":{"id":"echo","role":"assistant","transcript":"도쿄"}}""", 70).isEmpty())
        assertEquals(listOf(
            LiveTextMessage("user", "파란 사과"), LiveTextMessage("assistant", "황금 열쇠"),
            LiveTextMessage("user", "일본 수도?"), LiveTextMessage("assistant", "도쿄"),
        ), dialogue.voiceContext())
        assertTrue(dialogue.textContext().isEmpty())
    }

    @Test fun alternateProviderSpeechReachesTheRecordWithoutSatisfyingLiveDelegationOffsets() {
        val dialogue = LiveDialogue("call", "scope")
        val caption = dialogue.receive(
            """{"type":"input_transcript.added","item":{"id":"u","text":"일본 수도"},"start_ms":1,"end_ms":2}"""
        ) as LiveEvent.Transcript
        assertEquals(LiveTranscriptFragment(true, "일본 수도", 1, 2), caption.fragment)
        assertTrue(caption.displayOnly)
        assertTrue(dialogue.textContext().isEmpty())
        assertNull(dialogue.receive(
            """{"type":"session.delegation.created","offset_ms":20,"delegation":{"id":"d","type":"delegation","target":"client","text":"secret"}}"""
        ))
        assertEquals("d", dialogue.waitingNotice())
        assertNull(dialogue.releaseWaiting())
        assertNull(dialogue.confirm("d", "scope", "destination", "task"))
        assertNull(dialogue.receive("""{"type":"turn.done","turn":{"id":"end","role":"user","transcript":"일본 수도"}}"""))
        assertNull(dialogue.receive("""{"type":"delegation.created","item":{"id":"d2","type":"delegation","target":"client","text":"secret"}}"""))
    }

    @Test fun alternateProvenanceSurvivesTheCanonicalRelayEnvelope() {
        val dialogue = LiveDialogue("call", "scope")
        val caption = dialogue.receive(
            """{"type":"session.input_transcript.delta","event_id":"live-transcript-alt-1","delta":"일본 수도","start_ms":1,"end_ms":2}"""
        ) as LiveEvent.Transcript
        assertTrue(caption.displayOnly)
        assertEquals("일본 수도", caption.fragment?.text)
        assertTrue(dialogue.textContext().isEmpty())
    }

    @Test fun documentedLiveStillSuppliesContextAndClosedCallsRejectAlternateEvents() {
        val dialogue = LiveDialogue("call", "scope")
        val caption = dialogue.receive(
            """{"type":"session.input_transcript.delta","event_id":"u","delta":"일본 수도","start_ms":1,"end_ms":2}"""
        ) as LiveEvent.Transcript
        assertFalse(caption.displayOnly)
        val notice = dialogue.receive(
            """{"type":"session.delegation.created","offset_ms":20,"delegation":{"id":"d","type":"delegation","target":"client"}}"""
        ) as LiveEvent.Confirmation
        assertEquals("d", notice.request.delegationId)
        assertEquals("일본 수도", dialogue.textContext().single().text)
        dialogue.close()
        assertNull(dialogue.receive("""{"type":"output_transcript.added","item":{"id":"a","text":"도쿄"}}"""))
    }
}
