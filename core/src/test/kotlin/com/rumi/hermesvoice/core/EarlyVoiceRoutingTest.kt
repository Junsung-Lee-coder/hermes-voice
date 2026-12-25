package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.RoutingScenario.Companion.CREATE
import com.rumi.hermesvoice.core.RoutingScenario.Companion.ROUTE
import com.rumi.hermesvoice.core.RoutingScenario.Companion.WORDS
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.voice.RecipientEvent.Complete
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class EarlyVoiceRoutingTest {
    private fun RoutingScenario.before(first: String, second: String) {
        assertTrue("$first before $second in $events", first in events && events.indexOf(first) < events.indexOf(second))
    }

    @Test fun routeAndCreateWaitForCollectionBeforeAnySideEffect() = runBlocking {
        for (reply in listOf(ROUTE, CREATE)) {
            val results = listOf(false, true).map { fast ->
                val gate = CompletableDeferred<Unit>()
                val f = RoutingScenario(reply).apply { completionGate = gate; postMs = 0; delta = reply }
                val running = async { f.engine(fast).run(f.request()) }
                f.awaitEvent("pending0")
                assertTrue(f.lock.isLocked)
                assertFalse(running.isCompleted)
                assertTrue(f.creates.isEmpty() && f.destinations.isEmpty())
                assertTrue("routed" !in f.events && "ack" !in f.events)
                gate.complete(Unit)
                val outcome = running.await() as VoiceTurnOutcome.Completed
                f.before("real0", "release0")
                f.before("release0", "routed")
                if (reply == CREATE) f.before("release0", "create")
                f.before("routed", "ack")
                f.before("played", "verify")
                f.before("verify", "current")
                f.before("current", "destination")
                assertEquals(reply == CREATE, outcome.route.created)
                assertFalse(outcome.route.direct)
                assertEquals(RoutingContract.buildRoutingPrompt(WORDS, f.allowlist), f.prompts.single())
                assertEquals(outcome.route.destination.storedSessionId to VoiceTurnPrompt.compose(outcome.route.request), f.destinations.single())
                Triple(outcome, f.destinations.toList(), f.creates.toList())
            }
            assertEquals(results.first(), results.last())
        }
    }

    @Test fun equivalentRepliesAndNoEarlyRejections() = runBlocking {
        val replies = listOf(ROUTE, CREATE, ROUTE.replace("work", "unknown"), "{bad", "$ROUTE junk", "", "[]",
            ROUTE.replace("{", """{"title":"conflict","""), """{"action":"unknown"}""", """{"destination":"work","ack":"ok"}""")
        val cases = replies.map { Complete(it, "complete", 12, "reply") } +
            listOf("error", "interrupted", "cancelled", "").map { Complete(ROUTE, it, 12, "reply") } + listOf(null)
        for (real in cases) {
            val results = listOf(false, true).map { fast ->
                val f = RoutingScenario(real?.text.orEmpty()).apply {
                    postMs = 0
                    completion = real
                }
                val outcome = f.engine(fast).run(f.request())
                val parsed = real?.let { RoutingContract.parse(it.text, it.status, f.allowlist) }
                if (parsed !is RoutingParseResult.Accepted) {
                    assertTrue("finished before complete for $real", "real0" in f.events)
                    assertEquals(VoiceTurnOutcome.RoutingRejected(WORDS, (parsed as? RoutingParseResult.Rejected)?.reason
                        ?: "routing_reply_missing"), outcome)
                    assertTrue(f.destinations.isEmpty() && f.creates.isEmpty())
                } else assertTrue(outcome is VoiceTurnOutcome.Completed)
                f.awaitRelease()
                Triple(outcome, f.destinations.toList(), f.creates.toList())
            }
            assertEquals(real.toString(), results.first(), results.last())
        }
    }

    @Test fun errorsAfterAValidDeltaFailAtRoutingAndReleaseTheNextTurn() = runBlocking {
        for (error in listOf(HermesInactivityTimeoutException("expired"), HermesStreamEndedException("lost"),
            HermesReplyUnrecoverableException("unproven"), IOException("offline"))) {
            val f = RoutingScenario(CREATE).apply { collectError = error; delta = CREATE }
            val engine = f.engine()
            val result = withTimeout(2_000) { engine.run(f.request()) }
            assertTrue("$result", result is VoiceTurnOutcome.NotDelivered && result.stage == VoiceTurnStage.ROUTING)
            assertTrue(f.creates.isEmpty() && f.destinations.isEmpty() && "ack" !in f.events)
            assertFalse(f.lock.isLocked)
            assertEquals(1, f.releases.get())
            f.collectError = null
            f.completion = Complete(ROUTE, "complete")
            assertTrue(withTimeout(2_000) { engine.run(f.request("next")) } is VoiceTurnOutcome.Completed)
            f.before("release0", "router1")
            assertEquals(RoutingScenario.DEST, f.destinations.single().first)
        }
    }

    @Test fun onlyTheTerminalDecisionCanChooseTheDestination() = runBlocking {
        for (actual in listOf(Complete(ROUTE, "complete", 13), Complete(ROUTE, "complete", 12, "other"),
            Complete(CREATE, "complete"))) {
            val f = RoutingScenario().apply { completion = actual }
            val engine = f.engine()
            val result = engine.run(f.request()) as VoiceTurnOutcome.Completed
            f.before("real0", "ack")
            assertEquals(actual.text == CREATE, result.route.created)
            assertEquals(if (result.route.created) RoutingScenario.CREATED else RoutingScenario.DEST, f.destinations.single().first)
            assertTrue(engine.run(f.request()) is VoiceTurnOutcome.Duplicate)
            assertEquals(1, f.collects.get())
        }
    }

    @Test fun noReceiptNoStartOrQueuedSubmitUsesRealCompletion() = runBlocking {
        for (mode in listOf("none", "no-start", "queued")) {
            val f = RoutingScenario().apply {
                submitReceipt = mode != "none"
                start = mode != "no-start"
                if (mode == "queued") status = "queued"
            }
            assertTrue(f.engine().run(f.request()) is VoiceTurnOutcome.Completed)
            f.before("real0", "ack")
            assertEquals(1, f.releases.get())
        }
    }

    @Test fun stopWhileWaitingForCompletionCancelsAndReleasesOnlyThisTurn() = runBlocking {
        val f = RoutingScenario(CREATE).apply { completionGate = CompletableDeferred(); postMs = 0 }
        val engine = f.engine()
        val running = async { engine.run(f.request()) }
        f.awaitEvent("pending0")
        assertTrue(engine.stopTurn("voice"))
        assertEquals(VoiceTurnOutcome.Stopped, running.await())
        assertFalse(f.lock.isLocked)
        assertEquals(1, f.releases.get())
        assertFalse("real0" in f.events)
        assertTrue(f.creates.isEmpty() && f.destinations.isEmpty() && "ack" !in f.events)
        f.completionGate = null
        assertTrue(engine.run(f.request("second")) is VoiceTurnOutcome.Completed)
        f.before("release0", "router1")
        assertEquals(1, f.destinations.size)
    }
}
