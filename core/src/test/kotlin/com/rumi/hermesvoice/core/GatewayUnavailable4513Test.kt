package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.diag.*
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * 24 Dec 2026: while `hermes update` held its fence, the dashboard accepted the app's socket and closed it with 4513 before `gateway.ready`.
 * Four voice requests were reported as a dropped connection. Real HTTP/WebSocket against the fixture; the refusal is synthetic.
 */
class GatewayUnavailable4513Test {
    private val refusal = 4513 to "gateway_unavailable: gateway_draining:update_paused"
    private val text = "Not sent: Hermes is restarting or updating. Say it again in a few minutes"

    private fun session(h: CoreHarness) = runBlocking { h.core.sessions.createConversation("Work", "work", "") }.storedSessionId
    private fun phone(id: String, stored: String) = VoiceTurnRequest(id, VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav",
        PlaybackSink { _, _ -> }, routing = TurnRouting.Direct(stored))

    @Test fun `a phone voice request refused with 4513 is not sent and says why, and the next one works`() = runBlocking<Unit> {
        val log = DiagLog(clock = { 1L }, wallClock = { 1L })
        CoreHarness(voiceListener = DiagVoiceListener(object : VoiceTurnListener {}, log)).use { h ->
            val id = session(h)
            h.fake.socketRefusal = refusal
            h.fake.dropGatewayAndWait() // the next request must meet the refusal, not this drop
            val outcome = h.core.orchestrator.run(phone("t4513-phone-01", id))
            assertTrue("$outcome", outcome is VoiceTurnOutcome.NotDelivered && !outcome.possiblySent && !outcome.authRequired)
            outcome as VoiceTurnOutcome.NotDelivered
            assertEquals(DiagCause.GATEWAY_UNAVAILABLE, outcome.diagCause)
            assertEquals(4513, outcome.diagStatus)
            assertEquals(text, VoiceOutcomeText.describe(outcome))
            assertTrue(h.fake.refusedSockets.get() > 0)
            assertTrue("nothing reached Hermes", h.fake.rawPrompts.isEmpty())
            val failed = log.snapshot().single { it.code == DiagCode.REQUEST_FAILED }
            assertEquals(listOf("gateway_unavailable", "submit", "disconnected"), listOf(failed.cause?.wire, failed.stage?.wire, failed.fail?.wire))

            h.fake.socketRefusal = null
            val next = h.core.orchestrator.run(phone("t4513-phone-02", id))
            assertTrue("$next", next is VoiceTurnOutcome.Completed)
            assertEquals(1, h.fake.rawPrompts.size)
        }
    }

    @Test fun `a routed watch request refused with 4513 reaches neither the router nor the destination and the watch says why`() = runBlocking<Unit> {
        CoreHarness().use { h ->
            session(h)
            // The routing session already exists, as on 24 Dec: one routed request was delivered before the refusals.
            h.fake.sourceScripts[com.rumi.hermesvoice.core.sessions.AppSources.ROUTER] = {
                listOf(FakeHermesDashboard.complete("""{"destination":"work","ack":"On it."}"""))
            }
            val before = h.core.orchestrator.run(VoiceTurnRequest("t4513-watch-00", VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav", PlaybackSink { _, _ -> }))
            assertTrue("$before", before is VoiceTurnOutcome.Completed)
            val reached = h.fake.rawPrompts.size
            assertEquals("the router, then the destination", 2, reached)
            h.fake.socketRefusal = refusal
            h.fake.dropGatewayAndWait() // the next request must meet the refusal, not this drop
            val states = mutableListOf<TurnStateMessage>()
            val watch = object : WatchTransport {
                override val nodeId = "watch-4513"
                override suspend fun sendMessage(path: String, bytes: ByteArray) {
                    if (path == WatchLinkPaths.STATE) states += TurnStateMessage.decode(bytes)!!
                }
                override suspend fun sendChannel(path: String, bytes: ByteArray) = Unit
            }
            val upload = WatchTurnUpload("t4513-watch-01", TurnTrigger.PUSH_TO_TALK, WatchTurnUpload.MIME_WAV, TestAudio.speechWav()).toFrame().encode()
            val outcome = h.core.watchIntake.onTurnChannel(WatchLinkPaths.turnPath("t4513-watch-01"), upload, watch)
            assertTrue("$outcome", outcome is VoiceTurnOutcome.NotDelivered && !outcome.possiblySent)
            assertEquals(DiagCause.GATEWAY_UNAVAILABLE, (outcome as VoiceTurnOutcome.NotDelivered).diagCause)
            assertEquals(text, states.last().detail)
            assertTrue(states.last().terminal)
            assertEquals("nothing reached the router or the destination", reached, h.fake.rawPrompts.size)
        }
    }

    @Test fun `only 4513 is the new cause and it survives the wire`() {
        fun of(code: Int) = DiagClassify.of(HermesGatewayClosedException(code, "x"))
        assertEquals(DiagClassified(DiagFail.DISCONNECTED, DiagCause.GATEWAY_UNAVAILABLE, 4513), of(4513))
        assertEquals(DiagClassified(DiagFail.DISCONNECTED, DiagCause.DISCONNECT, 4514), of(4514))
        assertEquals(DiagClassified(DiagFail.DISCONNECTED, DiagCause.DISCONNECT, 1006), of(1006))
        assertEquals(DiagCause.GATEWAY_UNAVAILABLE, DiagCause.fromWire("gateway_unavailable"))
        assertEquals(DiagFail.DISCONNECTED, DiagClassify.failOf(DiagCause.GATEWAY_UNAVAILABLE))
        assertEquals("Hermes is restarting or updating", DiagLabels.cause(DiagCause.GATEWAY_UNAVAILABLE))
    }

    /** A prompt that may have been taken stays uncertain, whatever closed the socket afterwards. */
    @Test fun `an uncertain submit is never turned into not sent by a 4513`() {
        val uncertain = HermesPromptUncertainException(HermesGatewayClosedException(4513, "x"))
        val outcome = VoiceTurnOutcome.NotDelivered(VoiceTurnStage.DELIVERING, uncertain.message!!, possiblySent = true).typed(uncertain, DiagStage.SUBMIT)
        assertEquals("Acceptance uncertain: check the conversation. Do not retry this request", VoiceOutcomeText.describe(outcome))
    }
}
