package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ordinary routing-enabled voice: the routing agent's request is what the destination receives, and the transcript stays the turn's provenance. Whole turns through the production wiring against the dashboard double; the router's replies are scripted. */
class RoutingRequestR47Test {
    private fun run(h: CoreHarness, turnId: String, failAck: Boolean = false): VoiceTurnOutcome = runBlocking {
        h.core.orchestrator.run(VoiceTurnRequest(turnId, VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav", PlaybackSink { _, cue ->
            if (failAck && cue.role == SpokenRole.ACK) throw HermesPlaybackException("speaker unavailable")
        }))
    }
    private fun router(h: CoreHarness, reply: String) {
        h.fake.sourceScripts[AppSources.ROUTER] = { listOf(FakeHermesDashboard.complete(reply)) }
        h.registry.router()?.let { r -> h.fake.scripts[r.storedSessionId] = { listOf(FakeHermesDashboard.complete(reply)) } }
    }
    private fun work(h: CoreHarness): String = runBlocking { h.core.sessions.createConversation("Work", "work", "things").storedSessionId }
    private fun words(h: CoreHarness, session: String) = h.fake.rawPrompts.toList().filter { it.first == session }.map { it.second }

    @Test fun theDestinationReceivesTheRoutersRequestAndTheTranscriptStaysProvenance() {
        CoreHarness().use { h ->
            val work = work(h)
            h.fake.transcript = "어 그 회의록 있잖아 그거 요약 좀"
            router(h, """{"action":"route","destination":"work","request":"회의록을 요약해 줘","ack":"work 로 보냅니다."}""")
            val outcome = run(h, "t-1") as VoiceTurnOutcome.Completed
            assertEquals("the voice marker and the router's words", listOf("🎙 회의록을 요약해 줘"), words(h, work))
            assertEquals("what was heard stays with the turn", "어 그 회의록 있잖아 그거 요약 좀", outcome.route.originalTranscript)
        }
    }
    @Test fun aRouteWithoutARequestIsRejectedAndNothingIsDelivered() {
        CoreHarness().use { h ->
            val work = work(h)
            h.fake.routerRepliesFillRequest = false
            h.fake.transcript = "회의록 요약"
            router(h, """{"action":"route","destination":"work","ack":"work 로 보냅니다."}""")
            val outcome = run(h, "t-2")
            assertTrue("$outcome", outcome is VoiceTurnOutcome.RoutingRejected)
            assertEquals("routing_request_missing", (outcome as VoiceTurnOutcome.RoutingRejected).reason)
            assertTrue(words(h, work).isEmpty())
        }
    }
    @Test fun aCreateCarriesItsRequestToTheNewConversation() {
        CoreHarness().use { h ->
            h.fake.transcript = "토마토 심는 거 음 새로 정리해 줘"
            router(h, """{"action":"create","title":"Garden plans","alias":"garden","description":"d","request":"토마토 심을 계획을 정리해 줘"}""")
            val outcome = run(h, "t-3") as VoiceTurnOutcome.Completed
            val made = h.registry.all().single { it.role == OwnedRole.CONVERSATION }
            assertEquals(listOf("🎙 토마토 심을 계획을 정리해 줘"), words(h, made.storedSessionId))
            assertEquals("토마토 심는 거 음 새로 정리해 줘", outcome.route.originalTranscript)
        }
    }
    @Test fun aReplayedCreateDeliversTheJournaledRequestWithoutAskingTheRouterAgain() {
        val first = CoreHarness()
        try {
            first.fake.transcript = "토마토 정리"
            router(first, """{"action":"create","title":"Garden plans","alias":"garden","description":"d","request":"토마토 심을 계획을 정리해 줘"}""")
            assertFalse(run(first, "t-4", failAck = true) is VoiceTurnOutcome.Completed)
            first.stop()
            val restarted = CoreHarness(first.fake, first.store)
            try {
                router(restarted, """{"action":"create","title":"Other","alias":"other","description":"d","request":"다른 말"}""")
                val outcome = run(restarted, "t-4")
                assertTrue("$outcome", outcome is VoiceTurnOutcome.Completed)
                val made = restarted.registry.all().single { it.role == OwnedRole.CONVERSATION }
                assertEquals("garden", made.alias)
                assertEquals(listOf("🎙 토마토 심을 계획을 정리해 줘"), words(restarted, made.storedSessionId))
            } finally { restarted.stop() }
        } finally { first.close() }
    }
    @Test fun aRoutingOffTurnStillDeliversTheTranscriptWithNoModelStage() {
        CoreHarness().use { h ->
            val work = work(h)
            h.fake.transcript = "어 회의록 음 요약"
            val outcome = runBlocking {
                h.core.orchestrator.run(VoiceTurnRequest("t-5", VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav", PlaybackSink { _, _ -> }, routing = com.rumi.hermesvoice.core.voice.TurnRouting.Direct(work)))
            }
            assertTrue("$outcome", outcome is VoiceTurnOutcome.Completed)
            assertEquals(listOf("🎙 어 회의록 음 요약"), words(h, work))
            assertTrue("no router session", h.registry.router() == null)
        }
    }
    @Test fun theRoutingPromptAsksForTheRequest() {
        CoreHarness().use { h ->
            work(h)
            h.fake.transcript = "회의록 요약"
            router(h, """{"action":"route","destination":"work","request":"회의록 요약","ack":"보냅니다."}""")
            run(h, "t-6")
            val prompt = h.fake.rawPrompts.toList().first { it.second.startsWith("[Hermes Voice routing request") }.second
            assertTrue(prompt, prompt.contains("\"request\""))
            assertFalse("it no longer promises verbatim delivery", prompt.contains("delivered verbatim"))
        }
    }
}
