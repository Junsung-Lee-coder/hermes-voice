package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveTranscriptNormalizer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTranscriptNormalizerTest {
    private val normalizer = LiveTranscriptNormalizer()

    private fun accept(json: String, elapsedMs: Long = 50) = normalizer.accept(JSONObject(json), elapsedMs)

    @Test fun documentedIntervalsAndExactRepetitionsSurviveWithOnlyCanonicalFieldsOnTheWire() {
        val raw = """{"type":"session.input_transcript.delta","event_id":"provider-id","delta":" 네 ","start_ms":9,"end_ms":20,"audio":"private","delegation":{"request":"private"}}"""
        val first = accept(raw, 1000)!!
        assertTrue(first.input)
        assertTrue(first.documentedLive)
        assertEquals(" 네 ", first.text)
        assertEquals(9L, first.startMs)
        assertEquals(20L, first.endMs)
        val wire = first.toWireEvent()
        assertEquals(setOf("type", "event_id", "delta", "start_ms", "end_ms"), wire.keys().asSequence().toSet())
        assertEquals("session.input_transcript.delta", wire.getString("type"))
        assertEquals(" 네 ", wire.getString("delta"))
        assertNotEquals("provider-id", wire.getString("event_id"))
        assertEquals(wire.getString("event_id"), first.toWireEvent().getString("event_id"))
        assertNull(accept(raw, 1001))
        assertEquals(" 네 ", accept(raw.replace("provider-id", "different"))?.text)
        val idless = """{"type":"session.output_transcript.delta","delta":" ","start_ms":1,"end_ms":2}"""
        assertEquals(" ", accept(idless)?.text)
        assertEquals(" ", accept(idless)?.text)
    }

    @Test fun malformedEventsCannotPoisonIdentityOrSelectAProtocol() {
        assertNull(accept("""{"type":"input_transcript.added","item":{"type":"delegation","text":"ignore"}}"""))
        assertNull(accept("""{"type":"session.input_transcript.delta","event_id":"e","delta":42,"start_ms":0,"end_ms":2}"""))
        assertNull(accept("""{"type":"session.input_transcript.delta","event_id":"e","delta":"bad","start_ms":"0","end_ms":2}"""))
        assertNull(accept("""{"type":"session.input_transcript.delta","event_id":"e","delta":"bad","start_ms":0.5,"end_ms":2}"""))
        assertNull(accept("""{"type":"session.input_transcript.delta","event_id":"e","delta":"bad","start_ms":4,"end_ms":2}"""))
        assertNull(accept("""{"type":"session.input_transcript.delta","delta":"missing","start_ms":0}"""))
        assertNull(accept("""{"type":"session.input_transcript.delta","delta":"\ud800","start_ms":0,"end_ms":1}"""))
        assertNotNull(accept("""{"type":"session.input_transcript.delta","event_id":"e","delta":"ok","start_ms":0,"end_ms":2}"""))
    }

    @Test fun framelessFragmentsAndTurnFinalUseSpeakerAndIdentityWithoutCollapsingRepeatedSpeech() {
        val a = """{"type":"input_transcript.added","item":{"id":"a","type":"input_transcript","text":"네 "}}"""
        val b = a.replace("\"id\":\"a\"", "\"id\":\"b\"")
        val c = """{"type":"turn.done","turn":{"id":"u1","role":"user","transcript":"네 네 네 "}}"""
        val first = accept(a, 20)!!
        assertEquals("네 ", first.text)
        assertEquals(20L, first.startMs)
        assertEquals(20L, first.endMs)
        assertFalse(first.documentedLive)
        assertFalse(LiveTranscriptNormalizer().accept(first.toWireEvent(), 20)!!.documentedLive)
        assertNull(accept(a))
        assertEquals("네 ", accept(b)?.text)
        assertEquals("도쿄", accept("""{"type":"output_transcript.added","item":{"id":"a","type":"output_transcript","text":"도쿄"}}""")?.text)
        assertEquals("네 ", accept(c)?.text)
        assertNull(accept(c))
        assertNull(accept("""{"type":"turn.done","turn":{"id":"o1","role":"assistant","transcript":"도쿄"}}"""))
        assertEquals("네 네 네 ", accept(c.replace("u1", "u2"))?.text)
    }

    @Test fun framelessCorrectionDoesNotAppendAndAnEmptyFinalClosesItsSpeakerRun() {
        assertEquals("오늘 ", accept("""{"type":"output_transcript.added","item":{"text":"오늘 "}}""")?.text)
        assertNull(accept("""{"type":"turn.done","turn":{"id":"a","role":"assistant","transcript":"내일"}}"""))
        assertEquals("다시", accept("""{"type":"output_transcript.added","item":{"text":"다시"}}""")?.text)
        assertNull(accept("""{"type":"turn.done","turn":{"role":"assistant","transcript":""}}"""))
        assertEquals("다시", accept("""{"type":"turn.done","turn":{"id":"b","role":"assistant","transcript":"다시"}}""")?.text)
        val unkeyed = """{"type":"turn.done","turn":{"role":"assistant","transcript":"unkeyed final"}}"""
        assertEquals("unkeyed final", accept(unkeyed)?.text)
        assertNull(accept(unkeyed))
    }

    @Test fun realtimeUsesAudioPartIdentityAndDoesNotAppendFinalsOrLateDeltasTwice() {
        val input = "conversation.item.input_audio_transcription"
        val delta = """{"type":"$input.delta","item_id":"a","content_index":0,"event_id":"p","delta":"일본"}"""
        val final = """{"type":"$input.completed","item_id":"a","content_index":0,"transcript":"일본 수도"}"""
        assertEquals("일본", accept(delta)?.text)
        assertNull(accept(delta))
        assertEquals("일본", accept(delta.replace("\"content_index\":0", "\"content_index\":1").replace("\"p\"", "\"q\""))?.text)
        assertEquals(" 수도", accept(final)?.text)
        assertNull(accept(final))
        assertNull(accept(delta.replace("\"p\"", "\"late\"")))
        assertNull(accept(final.replace("\"content_index\":0", "\"content_index\":1").replace("일본 수도", "일본")))
        assertEquals("일본 수도", accept(final.replace("\"a\"", "\"b\""))?.text)

        val output = """{"type":"response.output_audio_transcript.delta","item_id":"a","content_index":0,"delta":"도쿄"}"""
        assertEquals("도쿄", accept(output)?.text)
        assertNull(accept(output.replace("output_audio_transcript", "audio_transcript")))
        assertNull(accept("""{"type":"response.audio_transcript.done","item_id":"a","content_index":0,"transcript":"도쿄"}"""))
        assertEquals("도쿄", accept("""{"type":"response.audio_transcript.done","item_id":"b","transcript":"도쿄"}""")?.text)
    }

    @Test fun competingProtocolsAndControlTextCannotBecomeAdditionalCaptions() {
        val raw = """{"type":"session.input_transcript.delta","delta":"same","start_ms":4,"end_ms":5}"""
        assertNotNull(accept(raw))
        assertNull(accept("""{"type":"input_transcript.added","item":{"text":"same"}}"""))
        assertNull(accept("""{"type":"turn.done","turn":{"id":"x","role":"user","transcript":"same"}}"""))
        assertNull(accept("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"t","transcript":"same"}"""))
        assertEquals("different speaker", accept("""{"type":"output_transcript.added","item":{"text":"different speaker"}}""")?.text)
        for (type in listOf("session.delegation.created", "delegation.created", "response.event", "response.output_text.delta", "response.text.done", "output_audio.delta", "session.closed")) {
            assertFalse(LiveTranscriptNormalizer.isTranscriptType(type))
            assertNull(accept("""{"type":"$type","delta":"off path","transcript":"off path","item":{"text":"off path"}}"""))
        }
        assertNull(accept("""{"type":"turn.done","turn":{"id":"x","role":"tool","transcript":"off path"}}"""))
        assertTrue(LiveTranscriptNormalizer.isTranscriptType("turn.done"))
        assertNotNull(LiveTranscriptNormalizer().accept(JSONObject(raw), 0))
    }

    @Test fun timedFragmentsKeepTheirIntervalsAndFinalSuffixCannotSortBeforeThem() {
        val delta = """{"type":"output_transcript.added","item":{"text":"앞"},"start_ms":100,"end_ms":120}"""
        val first = accept(delta, 20)!!
        assertEquals(100L, first.startMs)
        assertEquals(120L, first.endMs)
        val final = accept("""{"type":"turn.done","turn":{"id":"t","role":"assistant","transcript":"앞뒤"},"start_ms":80,"end_ms":110}""", 30)!!
        assertEquals("뒤", final.text)
        assertEquals(120L, final.startMs)
        assertEquals(120L, final.endMs)
    }
}
