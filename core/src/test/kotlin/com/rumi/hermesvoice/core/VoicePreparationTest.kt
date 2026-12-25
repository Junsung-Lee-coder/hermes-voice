package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.SttCode
import com.rumi.hermesvoice.core.voice.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class VoicePreparationTest {
    private val direct = TurnRouting.Direct(RoutingScenario.DEST)

    @Test fun immediateConfigRefusalDoesNotStartOptionalWorkOrUpload() = runBlocking {
        val f = RoutingScenario().apply { configFailure = true }
        val result = f.engine().run(f.request(recognized = false))
        assertEquals(VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, "config_invalid: bad config"), result)
        assertEquals(0, f.warmed.get())
        assertEquals(0, f.attempts.get())
        assertEquals(listOf("config"), f.events.toList())
    }

    @Test fun routerSetupMustSucceedBeforeAudioLeavesTheDevice() = runBlocking {
        for (refused in listOf(true, false)) {
            val f = RoutingScenario().apply { configMs = 50; configFailure = refused; sttMs = 100 }
            val result = f.engine().run(f.request(recognized = false))
            if (refused) {
                assertTrue(result is VoiceTurnOutcome.NotDelivered)
                assertEquals(listOf("config"), f.events.toList())
                assertEquals(0, f.attempts.get())
                assertEquals(0, f.warmed.get())
            } else {
                assertTrue(result is VoiceTurnOutcome.Completed)
                assertTrue(f.events.indexOf("configured") in 0 until f.events.indexOf("stt"))
                assertEquals(1, f.attempts.get())
                assertEquals(1, f.warmed.get())
                f.awaitRelease()
            }
        }
    }

    @Test fun onlyConnectionPreparationOverlapsTranscriptionOnEitherPath() = runBlocking {
        for (routing in listOf(direct, TurnRouting.Model)) {
            val warmed = CompletableDeferred<Unit>()
            val f = RoutingScenario().apply {
                configMs = 50
                warm = { events += "warm"; warmed.complete(Unit) }
                duringStt = { withTimeout(2_000) { warmed.await() } }
            }
            val result = f.engine().run(f.request(routing = routing, recognized = false)) as VoiceTurnOutcome.Completed
            assertEquals(routing == direct, result.route.direct)
            assertTrue(f.events.indexOf("configured") in 0 until f.events.indexOf("stt"))
            assertTrue(f.events.indexOf("warm") in 0 until f.events.indexOf("transcribed"))
            assertTrue(f.diagnostics.any { it.matches(Regex("prepare config_ms=[0-9]+ stt_ms=[0-9]+ overlap=false")) })
            assertEquals(1, f.warmed.get())
            assertEquals(1, f.attempts.get())
            if (routing == direct) assertTrue(f.prompts.isEmpty())
        }
    }

    @Test fun configAndTargetErrorsPrecedeAnyAttemptOrRecovery() = runBlocking {
        for (invalid in listOf(true, false)) {
            val f = RoutingScenario().apply { configMs = 50; configFailure = invalid }
            val result = f.engine().run(f.request(routing = TurnRouting.Direct("removed"), recognized = false))
            val expected = if (invalid) VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, "config_invalid: bad config")
                else VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, TurnRouting.TARGET_UNAVAILABLE)
            assertEquals(expected, result)
            assertEquals(0, f.attempts.get())
            assertTrue(f.recovery.isEmpty() && f.destinations.isEmpty() && f.prompts.isEmpty())
        }
    }

    @Test fun recoveryRetainsConfigAndBudgetAndDoesNotWarmOrSendTwice() = runBlocking {
        val f = RoutingScenario().apply {
            configMs = 100
            sttMs = 100
            policy = SttRecoveryPolicy(10_000, 2, listOf(1_000))
            sttError = { if (it == 1) HermesHttpException(400, "failed", SttCode.UNAVAILABLE) else null }
        }
        val engine = f.engine()
        assertTrue(engine.run(f.request(routing = direct, recognized = false)) is VoiceTurnOutcome.Completed)
        assertEquals(1, f.events.count { it == "config" })
        assertEquals(1, f.warmed.get())
        assertEquals(1, f.destinations.size)
        assertEquals(2, f.attempts.get())
        assertTrue(f.stages.contains(VoiceTurnStage.STT_RECOVERING))
        val attempts = f.recovery.filter { it.phase == SttPhase.ATTEMPT_STARTED }
        assertTrue(attempts[1].remainingMs!! <= attempts[0].remainingMs!! - 1_050)
        assertEquals(SttPhase.RECOVERED, f.recovery.last().phase)
        assertTrue(engine.run(f.request(routing = direct, recognized = false)) is VoiceTurnOutcome.Duplicate)
        assertEquals(2, f.attempts.get())
    }

    @Test fun failingOrStalledWarmupDoesNotHoldTheTurnAndReplaySkipsRouting() = runBlocking {
        for (fail in listOf(false, true)) {
            val began = CompletableDeferred<Unit>()
            val f = RoutingScenario().apply {
                sttMs = 100
                warm = { began.complete(Unit); if (fail) throw IOException("no socket") else awaitCancellation() }
                prior = PriorCreate(CreateIntent("Garden", "garden", "Plants"), false, "saved request")
            }
            val engine = f.engine()
            val result = withTimeout(2_000) { engine.run(f.request(recognized = false)) } as VoiceTurnOutcome.Completed
            assertTrue(began.isCompleted)
            assertEquals(1, f.warmed.get())
            assertEquals("saved request", result.route.request)
            assertTrue(f.prompts.isEmpty())
            assertEquals(1, f.destinations.size)
            assertEquals(1, f.events.count { it == "mark" })
        }
    }

    @Test fun staleSelectionAfterAckPreventsDeliveryAndPreviouslySubmittedCreatesNeverStart() = runBlocking {
        val f = RoutingScenario(RoutingScenario.CREATE).apply { deliveryCurrent = { false } }
        val engine = f.engine()
        assertEquals(VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, TurnRouting.SELECTION_EXPIRED), engine.run(f.request()))
        assertTrue("played" in f.events && "verify" in f.events && "current" in f.events)
        assertFalse("mark" in f.events)
        f.awaitRelease()
        assertTrue(f.destinations.isEmpty())
        f.prior = PriorCreate(CreateIntent("Garden", "garden", ""), true)
        assertTrue(engine.run(f.request("replay", recognized = false)) is VoiceTurnOutcome.Duplicate)
        assertEquals(0, f.attempts.get())
        assertEquals(1, f.prompts.size)
    }
}
