package com.rumi.hermesvoice.phone

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchDirectKoreanWakeR52RoboTest {
    private val call = DirectStartupFixture()

    @Before fun setUp() = call.setUp()
    @After fun tearDown() = call.tearDown()

    @Test fun verifiedKoreanWakeHasOneSeparateFinalDirectionInTheSingleRequest() {
        val question = "이 더하기 사는 얼마야?"
        call.open(recognized = question)
        call.queueOffer()
        call.releaseCatalogue()
        assertTrue(call.awaitAnswer())
        val input = call.requests().single()
        assertEquals(3, input.length())
        val rules = input.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(rules.contains("Available conversation titles and aliases") && rules.contains("Alpha"))
        assertFalse(rules.contains("answer the last user message aloud immediately"))
        val wake = input.getJSONObject(1)
        assertEquals("user", wake.getString("role"))
        assertEquals(question, wake.getJSONArray("content").getJSONObject(0).getString("text"))
        val direction = input.getJSONObject(2)
        assertEquals("developer", direction.getString("role"))
        assertEquals(1, direction.getJSONArray("content").length())
        val part = direction.getJSONArray("content").getJSONObject(0)
        assertEquals("input_text", part.getString("type"))
        val cue = part.getString("text")
        assertTrue(cue.contains("지금 바로 한국어로") && cue.contains("말을 멈추고 들으세요"))
        assertFalse(cue.contains(question))
        call.startListening()
        call.queueOffer()
        assertTrue(call.ready())
        assertEquals(1, call.requests().size)
        assertTrue(call.instructions().isEmpty())
        finish()
        assertObservation(korean = true)
    }

    @Test fun inputEnergyAndRejectedInputAreIndependentOfAcceptedOutput() {
        startEnglish()
        call.activity("input")
        call.activity("arbitrary-private-marker")
        call.providerEvent("""{"type":"session.input_transcript.delta","delta":"missing-interval-marker"}""")
        call.providerEvent("""{"type":"session.output_transcript.delta","start_ms":0,"end_ms":10,
            "delta":"fixture-output-marker","event_id":"fixture-id-marker"}""")
        assertTrue(call.observationRecords().isEmpty())
        finish()
        assertObservation(inputEnergy = true, inputReceived = true, outputReceived = true, outputAccepted = true)
    }

    @Test fun koreanWakeStillUsesThePendingStartupAtTheExistingOfferLimit() {
        call.open(recognized = "이 더하기 사는 얼마야?")
        call.queueOffer()
        call.advanceWithPings(59_999)
        assertTrue(call.setupRecords().isEmpty())
        assertTrue(call.requests().isEmpty())
        call.advance(1)
        assertTrue(call.awaitAnswer())
        val startup = call.requests().single()
        assertTrue(startup.toString().contains("conversation list is unavailable for this call"))
        assertEquals("developer", startup.getJSONObject(startup.length() - 1).getString("role"))
        assertTrue(call.instructions().isEmpty())
        call.startListening()
        assertFalse(call.ready())
        call.releaseCatalogue()
        call.advance(1_000)
        assertFalse(call.ready())
        assertTrue(call.catalogueUnavailable())
        assertTrue(call.choicesEmpty())
        assertEquals(1, call.requests().size)
        assertTrue(call.providerCommands().isEmpty())
        finish()
        assertObservation(korean = true)
    }

    @Test fun outputEnergyAndRejectedOutputAreIndependentOfAcceptedInputOnFailure() {
        startEnglish()
        call.activity("output")
        call.providerEvent("""{"type":"session.output_transcript.delta","start_ms":0,"end_ms":10,"delta":17}""")
        call.providerEvent("""{"type":"session.input_transcript.delta","start_ms":0,"end_ms":10,"delta":"fixture-input"}""")
        call.providerFailure()
        call.closeReceipt()
        call.stop()
        assertObservation(outputEnergy = true, inputReceived = true, inputAccepted = true, outputReceived = true)
    }

    private fun startEnglish() {
        call.open(recognized = "What is two plus four?")
        call.verifyCatalogue()
        call.offer()
        call.startListening()
    }

    private fun finish() {
        call.stop()
        call.closeReceipt()
        call.stop()
    }

    private fun assertObservation(
        korean: Boolean = false,
        inputEnergy: Boolean = false,
        outputEnergy: Boolean = false,
        inputReceived: Boolean = false,
        inputAccepted: Boolean = false,
        outputReceived: Boolean = false,
        outputAccepted: Boolean = false,
    ) {
        assertEquals(listOf("stage=WATCH_DIRECT_OBSERVATION korean_wake_cue=$korean " +
            "input_energy=$inputEnergy output_energy=$outputEnergy " +
            "input_transcript_received=$inputReceived input_transcript_accepted=$inputAccepted " +
            "output_transcript_received=$outputReceived output_transcript_accepted=$outputAccepted"), call.observationRecords())
    }
}
