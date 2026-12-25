package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.VoiceOutcomeText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * The restart notice (4513) together with a routing session that runs on Hermes' own settings, over real HTTP/WebSocket against the fixture.
 * The refusals are synthetic.
 */
class RestartNoticeWithRouterDefaultsTest {
    private val refusal = 4513 to "gateway_unavailable: gateway_draining:update_paused"
    private val notice = "Not sent: Hermes is restarting or updating. Say it again in a few minutes"
    private val uncertain = "Acceptance uncertain: check the conversation. Do not retry this request"

    /** Long enough for a resend to show up in the fixture; the app has none. */
    private val settleMs = 1_500L

    private fun session(h: CoreHarness) = runBlocking { h.core.sessions.createConversation("Work", "work", "") }.storedSessionId
    private fun routed(id: String) = VoiceTurnRequest(id, VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav", PlaybackSink { _, _ -> })
    private fun direct(id: String, stored: String) = VoiceTurnRequest(id, VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav",
        PlaybackSink { _, _ -> }, routing = TurnRouting.Direct(stored))
    private fun refuse(h: CoreHarness) { h.fake.socketRefusal = refusal; h.fake.dropGatewayAndWait() }

    /** Hermes has the prompt; then the socket closes with 4513 in place of the submit answer. */
    private fun cutAfterPrompt(h: CoreHarness) {
        h.fake.turnBehavior = { "async_hold" }
        h.fake.submitReplyFault = { h.fake.submitReplyFault = null; h.fake.dropGateway(refusal.first, refusal.second) }
    }

    @Test fun `a voice request Hermes had before a 4513 close stays uncertain and is not sent again`() = runBlocking<Unit> {
        CoreHarness().use { h ->
            val id = session(h)
            cutAfterPrompt(h)
            val request = direct("t97-uncertain-01", id)
            val outcome = h.core.orchestrator.run(request)
            assertTrue("$outcome", outcome is VoiceTurnOutcome.NotDelivered && outcome.possiblySent)
            assertEquals(DiagCause.GATEWAY_UNAVAILABLE, (outcome as VoiceTurnOutcome.NotDelivered).diagCause)
            assertEquals(uncertain, VoiceOutcomeText.describe(outcome))
            assertEquals(VoiceTurnOutcome.Duplicate(request.turnId), h.core.orchestrator.run(request))
            delay(settleMs)
            assertEquals("the one prompt, never repeated", 1, h.fake.rawPrompts.size)
        }
    }

    @Test fun `a typed message refused with 4513 is not sent, one cut off after it was written is uncertain, and neither is sent again`() = runBlocking<Unit> {
        CoreHarness().use { h ->
            val id = session(h)
            refuse(h)
            val refused = h.core.chat.send(id, "first")
            assertTrue("$refused", refused is ChatSendResult.Failed)
            refused as ChatSendResult.Failed
            assertEquals(SendDelivery.NOT_SENT, refused.delivery)
            assertEquals(DiagCause.GATEWAY_UNAVAILABLE, refused.cause)
            assertTrue(h.fake.rawPrompts.isEmpty())

            h.fake.socketRefusal = null
            delay(settleMs)
            assertTrue("the refused message waits for the user, not for the gateway", h.fake.rawPrompts.isEmpty())

            cutAfterPrompt(h)
            val cut = h.core.chat.send(id, "second")
            assertTrue("$cut", cut is ChatSendResult.Failed)
            assertEquals(SendDelivery.POSSIBLY_SENT, (cut as ChatSendResult.Failed).delivery)
            delay(settleMs)
            assertEquals(listOf("second"), h.fake.rawPrompts.map { it.second })
        }
    }

    @Test fun `a new routing session gets Hermes' settings, and after a 4513 refusal the user's own choice for it is still there`() = runBlocking<Unit> {
        CoreHarness().use { h ->
            val work = session(h)
            h.fake.sourceScripts[AppSources.ROUTER] = { listOf(FakeHermesDashboard.complete("""{"destination":"work","ack":"On it."}""")) }
            val first = h.core.orchestrator.run(routed("t97-routed-01"))
            assertTrue("$first", first is VoiceTurnOutcome.Completed)
            val router = h.registry.router()!!.storedSessionId
            assertEquals("a new routing session runs on the profile's settings", h.fake.profileDefault, h.fake.turnModels.first { it.first == router }.second)

            val chosen = FakeHermesDashboard.Runtime("user-chosen-model", "user-chosen-provider", "high")
            h.fake.runtimes[router] = chosen
            refuse(h)
            val refused = h.core.orchestrator.run(routed("t97-routed-02"))
            assertTrue("$refused", refused is VoiceTurnOutcome.NotDelivered && !refused.possiblySent)
            assertEquals(notice, VoiceOutcomeText.describe(refused))
            h.fake.socketRefusal = null
            delay(settleMs)
            assertEquals("the refused request reached neither session, then or later", 2, h.fake.rawPrompts.size)

            val next = h.core.orchestrator.run(routed("t97-routed-03"))
            assertTrue("$next", next is VoiceTurnOutcome.Completed)
            assertEquals("the same routing session", router, h.registry.router()!!.storedSessionId)
            assertEquals(chosen, h.fake.turnModels.last { it.first == router }.second)
            assertEquals(chosen, h.fake.runtimes[router])
            assertEquals(listOf(router, work, router, work), h.fake.rawPrompts.map { it.first })

            val calls = h.fake.rpcLog.toList().map { it.getString("method") to it.getJSONObject("params") }
            val creates = calls.filter { it.first == "session.create" }.map { it.second }
            assertEquals("one conversation and one routing session", 2, creates.size)
            creates.forEach { create ->
                listOf("model", "provider", "reasoning", "reasoning_effort", "service_tier", "fast").forEach { assertFalse("$it in $create", create.has(it)) }
            }
            assertTrue("$calls", calls.none { it.first == "config.set" })
            assertTrue("$calls", calls.filter { it.first == "session.mutate" }.all { it.second.optString("operation") == "rename" })
            assertTrue(h.fake.globalConfigWrites.isEmpty())
        }
    }
}
