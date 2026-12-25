package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedRole
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.sessions.RouterKind
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.RoutingContract
import com.rumi.hermesvoice.core.voice.TurnRouting
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnRequest
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An existing routing session whose agent Hermes has not built yet, or could not build (tui_gateway's cold, starting and
 * failed records, as [FakeHermesDashboard] models them). The app sets nothing up on it: it neither waits for the build nor
 * reads the session's model, it submits the request, and building the agent stays Hermes's part of that turn.
 */
class RouterColdStartTest {
    private val runtime = FakeHermesDashboard.Runtime("gpt-6.1-sol", "openai-codex", "high")
    private val create = """{"action":"create","title":"Garden plans","alias":"garden","description":"Plants","ack":"x"}"""

    private fun CoreHarness.router(): String {
        val id = fake.addStoredSession(AppSources.CANONICAL_ROUTER, "Hermes Voice router", hidden = true) { listOf(FakeHermesDashboard.complete(create)) }
        fake.runtimes[id] = runtime
        registry.put(OwnedSession(id, OwnedRole.ROUTER, "Hermes Voice router", "", "", archived = false, createdAtMs = 1,
            contract = RoutingContract.VERSION, locallyCreated = true, routerKind = RouterKind.GUI))
        return id
    }

    private fun CoreHarness.resumes(id: String) = fake.rpcLog.toList().count {
        it.optString("method") == "session.resume" && it.getJSONObject("params").optString("session_id") == id
    }

    private fun phoneTurn(h: CoreHarness, id: String, routing: TurnRouting = TurnRouting.Model): Pair<VoiceTurnOutcome?, List<String>> {
        val played: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val outcome = runBlocking {
            withTimeoutOrNull(20_000) {
                h.core.orchestrator.run(VoiceTurnRequest(id, VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav",
                    PlaybackSink { audio, cue -> played += "${cue.role}:${h.fake.decodeSpoken(audio)}" }, routing = routing))
            }
        }
        return outcome to played
    }

    @Test
    fun `the first request reaches a cold, still building or failed router once, and is routed and answered on the runtime it has`() {
        for (state in listOf("built on the next read", "built after three reads", "never seen built", "failed earlier")) CoreHarness().use { h ->
            val router = h.router()
            val reads = when (state) { "built on the next read" -> 0; "built after three reads" -> 3; else -> -1 }
            h.fake.coldResumesBeforeBuild = { if (it == router) reads else null }
            if (state == "failed earlier") h.fake.failedLiveBuild(router)
            val (outcome, played) = phoneTurn(h, "cold-turn-1")
            assertTrue("$state: $outcome", outcome is VoiceTurnOutcome.Completed)
            val made = h.registry.all().single { it.role == OwnedRole.CONVERSATION }.storedSessionId
            assertEquals(state, listOf("ACK:Sending to new chat Garden plans, alias garden.", "FINAL:reply from $made"), played)
            assertEquals("$state: resumed for the submit only, never polled", 1, h.resumes(router))
            assertEquals(state, router, h.registry.router()!!.storedSessionId)
            assertEquals(state, runtime, h.fake.turnModels.single { it.first == router }.second)
            assertEquals(state, h.fake.profileDefault, h.fake.turnModels.single { it.first == made }.second)
            assertEquals("$state: the request was submitted once", 1, h.fake.prompts.count { it.first == made })
            assertEquals(state, emptyList<String>(), h.fake.runtimeWrites())
        }
    }

    @Test
    fun `a routing turn whose agent can't start ends promptly with nothing sent on, and routing off and the next request still work`() {
        CoreHarness().use { h ->
            val router = h.router()
            h.fake.turnBehavior = { if (it == router) "init_failed" else "start_first" }
            val started = System.nanoTime()
            val (outcome, played) = phoneTurn(h, "cold-fail-1")
            assertTrue((System.nanoTime() - started) / 1_000_000 < 8_000)
            assertNotNull("the turn never ended", outcome)
            assertFalse("$outcome", outcome is VoiceTurnOutcome.Completed)
            assertTrue("$played", played.none { it.startsWith("FINAL") })
            assertEquals("nothing went on to a conversation", listOf(router), h.fake.prompts.map { it.first }.distinct())
            assertTrue(h.registry.all().none { it.role == OwnedRole.CONVERSATION })
            // Routing off never touches the router.
            val direct = runBlocking { h.core.sessions.createConversation("Notes", "notes", "notes") }.storedSessionId
            val resumes = h.resumes(router)
            assertTrue(phoneTurn(h, "cold-fail-2", TurnRouting.Direct(direct)).first is VoiceTurnOutcome.Completed)
            assertEquals(resumes, h.resumes(router))
            h.fake.turnBehavior = { "start_first" }
            assertTrue(phoneTurn(h, "cold-fail-3").first is VoiceTurnOutcome.Completed)
            assertEquals(router, h.registry.router()!!.storedSessionId)
            assertEquals(emptyList<String>(), h.fake.runtimeWrites())
        }
    }

    @Test
    fun `a lost create answer ends promptly as intended (graceful close frame)`() {
        CoreHarness().use { h ->
            h.fake.createBehavior = { p -> if (!p.getBoolean("hidden")) "drop_after_create" else "ok" }
            h.fake.sourceScripts[AppSources.ROUTER] = { listOf(FakeHermesDashboard.complete(create)) }
            val started = System.nanoTime()
            val (outcome, _) = phoneTurn(h, "drop-create-1")
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
            assertTrue("$outcome", outcome is VoiceTurnOutcome.NotDelivered && outcome.reason.contains("create_ambiguous"))
        }
    }
}
