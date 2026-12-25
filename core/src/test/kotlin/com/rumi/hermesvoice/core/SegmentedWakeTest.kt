package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.wake.*
import java.util.PriorityQueue
import org.junit.Assert.*
import org.junit.Test

class SegmentedWakeTest {
    private val phrase = listOf("루미 일정")
    private val expected = WakeOutcome.Handoff(WakeHandoff.RECOGNIZED_REQUEST, "일정")
    private fun session() = WakeSession().apply { open(1, 0, WakeContract.BACKGROUND_WINDOW_MS, segmented = true) }

    @Test fun ambientSegmentsKeepListeningAndOnlyOneGenerationCanHandOff() {
        val s = session()
        assertEquals(WakeOutcome.None, s.onResults(1, listOf("ambient"), true, 5_100, "루미", segment = true))
        assertEquals(WakeOutcome.None, s.onSegmentedEnd(0))
        assertEquals(30_000L, s.deadline())
        assertEquals(expected, s.onResults(1, phrase, true, 10_500, "루미", segment = true))
        assertEquals(WakeOutcome.None, s.onResults(1, phrase, true, 10_501, "루미"))
        assertEquals(WakeOutcome.None, s.onSegmentedEnd(1))
        assertEquals(WakeOutcome.Handoff(WakeHandoff.SECOND_UTTERANCE, ""),
            session().onResults(1, listOf("루미"), true, 1, "루미", segment = true))
    }

    @Test fun disagreementAndMissingFinalNeverSendAPartial() {
        for (end in 0..3) {
            val s = session()
            s.onResults(1, emptyList(), true, 500, "루미", segment = true)
            s.onResults(1, phrase, false, 1000, "루미")
            s.onSpeech(1, false, 1000)
            s.onResults(1, phrase, false, 2000, "루미")
            assertEquals(2800L, s.deadline())
            assertEquals(WakeOutcome.Finish, s.onDeadline(1, 2800))
            s.onResults(1, listOf("루미 변경"), false, 3000, "루미")
            assertEquals(4300L, s.deadline())
            assertEquals(WakeOutcome.Closed("unfinished_request"), when (end) {
                0 -> s.onSegmentedEnd(1)
                1 -> s.onResults(1, emptyList(), true, 3100, "루미", segment = true)
                2 -> s.onDeadline(1, 4300)
                else -> s.onError(1, 7)
            })
        }
    }

    @Test fun sparsePartialsAndLateWakeKeepTheOriginalInactivityBudget() {
        for (confirmed in listOf(false, true)) {
            val s = WakeSession().apply { open(1, 0, 5000, segmented = true) }
            if (confirmed) s.onResults(1, emptyList(), true, 500, "루미", segment = true)
            s.onResults(1, phrase, false, 1000, "루미")
            if (!confirmed) s.onSpeech(1, false, 1000)
            assertEquals(WakeOutcome.None, s.onDeadline(1, 2800))
            assertEquals(9000L, s.deadline())
            s.onResults(1, listOf("루미 내일"), false, 4800, "루미")
            assertEquals(WakeOutcome.None, s.onDeadline(1, 5000))
            assertEquals(12800L, s.deadline())
            assertEquals(WakeOutcome.Handoff(WakeHandoff.RECOGNIZED_REQUEST, "내일 일정"),
                s.onResults(1, listOf("루미 내일 일정"), true, 6800, "루미", segment = confirmed))
        }
        val late = WakeSession().apply { open(1, 0, 5000, segmented = true) }
        late.onResults(1, phrase, false, 4800, "루미")
        assertEquals(WakeOutcome.None, late.onDeadline(1, 5000))
        assertEquals(expected, late.onResults(1, phrase, true, 7000, "루미"))
    }

    @Test fun resumedSpeechOrChangedWordsCancelTheEarlyStop() {
        val s = session()
        s.onResults(1, emptyList(), true, 100, "루미", segment = true)
        s.onResults(1, phrase, false, 500, "루미")
        s.onSpeech(0, false, 600)
        assertEquals(30_000L, s.deadline())
        s.onSpeech(1, false, 1000)
        s.onSpeech(1, true, 2000)
        assertEquals(WakeOutcome.None, s.onDeadline(1, 2800))
        s.onSpeech(1, false, 3000)
        s.onResults(1, listOf("루미 내일 일정"), false, 4000, "루미")
        assertEquals(WakeOutcome.None, s.onDeadline(1, 4800))
        assertEquals(30_000L, s.deadline())
    }

    @Test fun aPendingRequestCanCrossTheLongWindowEnd() {
        val s = session()
        s.onResults(1, listOf("루미"), false, 27_500, "루미")
        s.onResults(1, phrase, false, 29_000, "루미")
        assertEquals(37_000L, s.deadline())
        assertEquals(WakeOutcome.None, s.onDeadline(1, 30_000))
        assertEquals(expected, s.onResults(1, phrase, true, 30_200, "루미"))
        val idle = session()
        assertEquals(WakeOutcome.Finish, idle.onDeadline(1, 30_000))
        assertEquals(31_500L, idle.deadline())
        assertEquals(WakeOutcome.Closed("timeout"), idle.onDeadline(1, 31_500))
        val fallback = WakeSession().apply { open(1, 0, WakeContract.BACKGROUND_WINDOW_MS) }
        assertEquals(WakeOutcome.Closed("timeout"), fallback.onDeadline(1, 30_000))
        assertEquals(WakeOutcome.Closed("segmented_end"), session().onSegmentedEnd(1))
        assertEquals(Rearm(300L, false), ContinuousWakePolicy.next("segmented_end", 8))
        assertEquals(Rearm(300L, false), ContinuousWakePolicy.next("recognizer_error_7", 8))
        assertEquals(Rearm(1000L, true), ContinuousWakePolicy.next("recognizer_error_8", 0))
    }

    @Test fun minimumOnlyFinalMayBeatTheTimerOrArriveAfterOneStop() {
        for (timerFirst in listOf(false, true)) {
            val s = session()
            assertEquals(WakeOutcome.None, s.onResults(1, phrase, false, 1000, "루미"))
            s.onSpeech(1, false, 2000)
            if (timerFirst) assertEquals(WakeOutcome.Finish, s.onDeadline(1, 30_000))
            assertEquals(WakeOutcome.Handoff(WakeHandoff.RECOGNIZED_REQUEST, "일정 확인"),
                s.onResults(1, listOf("루미 일정 확인"), true, 30_300, "루미"))
            assertEquals(WakeOutcome.None, s.onDeadline(1, 31_500))
            assertEquals(WakeOutcome.None, s.onResults(1, phrase, true, 31_501, "루미"))
        }
        val stalled = session()
        stalled.onResults(1, phrase, false, 1000, "루미")
        assertEquals(WakeOutcome.Finish, stalled.onDeadline(1, 30_000))
        assertEquals(WakeOutcome.Closed("unfinished_request"), stalled.onDeadline(1, 31_500))
        val late = session()
        late.onResults(1, phrase, false, 1000, "루미")
        assertEquals(WakeOutcome.Closed("unfinished_request"), late.onResults(1, phrase, true, 31_501, "루미"))
    }

    @Test fun minimumOnlyFinalNeedsNoMatchingPartialAndCannotOutliveItsGeneration() {
        for (timerFirst in listOf(false, true)) for (ambient in listOf(false, true)) {
            val s = session()
            if (ambient) assertEquals(WakeOutcome.None, s.onResults(1, listOf("ambient"), false, 2000, "루미"))
            assertFalse(s.hasPending())
            if (timerFirst) {
                assertEquals(WakeOutcome.Finish, s.onDeadline(1, 30_100))
                assertEquals(31_500L, s.deadline())
                assertEquals(WakeOutcome.None, s.onDeadline(1, 30_200))
            }
            assertEquals(expected, s.onResults(1, phrase, true, 30_300, "루미"))
            assertEquals(WakeOutcome.None, s.onResults(1, phrase, true, 30_301, "루미"))
            assertEquals(WakeOutcome.None, s.onDeadline(1, 31_500))
        }
        val cancelled = session()
        assertEquals(WakeOutcome.Finish, cancelled.onDeadline(1, 30_000))
        assertEquals(WakeOutcome.Closed("cancelled"), cancelled.cancel("cancelled"))
        assertEquals(WakeOutcome.None, cancelled.onResults(1, phrase, true, 30_300, "루미"))
        cancelled.open(2, 30_301, WakeContract.BACKGROUND_WINDOW_MS, segmented = true)
        assertEquals(WakeOutcome.None, cancelled.onResults(1, phrase, true, 30_302, "루미"))
        assertEquals(expected, cancelled.onResults(2, phrase, true, 30_303, "루미"))
        assertEquals(WakeOutcome.Closed("deadline"), session().onResults(1, phrase, true, 31_501, "루미"))
        val fallback = WakeSession().apply { open(1, 0, WakeContract.BACKGROUND_WINDOW_MS) }
        assertEquals(WakeOutcome.Closed("deadline"), fallback.onResults(1, phrase, true, 30_300, "루미"))
    }

    @Test fun theFinalCutoffIsTheSameWhicheverCallbackRunsFirst() {
        for (stopped in listOf(false, true)) for (pending in listOf(false, true)) {
            fun window() = session().also { s ->
                if (pending) s.onResults(1, phrase, false, 1000, "루미")
                if (stopped) assertEquals(WakeOutcome.Finish, s.onDeadline(1, 30_000))
            }
            val label = "stopped=$stopped pending=$pending"
            assertEquals(label, expected, window().onResults(1, phrase, true, 31_499, "루미"))
            val timerFirst = window()
            assertTrue(label, timerFirst.onDeadline(1, 31_500) is WakeOutcome.Closed)
            assertEquals(label, WakeOutcome.None, timerFirst.onResults(1, phrase, true, 31_500, "루미"))
            val resultFirst = window()
            assertTrue("$label: a final at the cutoff is refused like the timer refuses it",
                resultFirst.onResults(1, phrase, true, 31_500, "루미") is WakeOutcome.Closed)
        }
        // Unsegmented windows keep their inclusive boundary.
        val fallback = WakeSession().apply { open(1, 0, WakeContract.BACKGROUND_WINDOW_MS) }
        assertEquals(expected, fallback.onResults(1, phrase, true, 30_000, "루미"))
    }

    private enum class Model { ONE_SHOT, SEGMENTED, IGNORED, MIN_ONLY }
    private class Event(val at: Long, val run: () -> Unit)

    // A new recognizer takes 300 ms. Simulate a 1 s utterance whose onset the old service
    // misses if it cannot establish speech in its last 300 ms. The service then cuts at
    // ready + 5070 ms. A second session cannot recognize the tail without the leading token.
    private inner class Simulation(val model: Model, val onset: Long) : WakeRecognizerPort, WakeTimerPort, WakeHostPort {
        private val events = PriorityQueue<Event>(compareBy { it.at })
        private var timer: Event? = null
        private var now = 0L
        private var result: Long? = null
        private val window = WakeWindowCoordinator(this, this, this) { now }
        private var running = false
        var stops = 0
        private val handoffs = mutableListOf<Long>()
        fun verifyMinimum() {
            advance(32_000)
            assertEquals(listOf(1L), handoffs)
            assertEquals(30_300L - onset, result)
            assertEquals(1, stops)
        }
        private fun at(time: Long, run: () -> Unit) = Event(time, run).also { events += it }
        private fun open() {
            window.newGeneration("rearm")
            val inputs = WakeArmInputs(true, true, true, false, true, false, true, true, now, 0, 0, null)
            assertNull(window.requestArm(inputs, WakeContract.BACKGROUND_WINDOW_MS))
        }
        fun latency(): Long? {
            open()
            advance(onset + 5_000)
            return result
        }
        private fun advance(until: Long) {
            while (events.isNotEmpty() && events.peek().at <= until) {
                val event = events.remove()
                now = event.at
                event.run()
            }
        }
        override val segmented get() = model != Model.ONE_SHOT
        override fun available() = true
        override fun start(generation: Long): Boolean {
            check(!running)
            running = true
            val ready = now + 300
            val cutoff = ready + 5070
            if (model == Model.ONE_SHOT || model == Model.IGNORED) {
                if (onset < ready || onset + 300 >= cutoff) at(cutoff) { window.onError(generation, 7) }
                else at(onset + 1100) { window.onResults(generation, phrase, true, "루미") }
            } else if (onset >= ready) {
                if (model == Model.SEGMENTED) {
                    if (onset > cutoff) at(cutoff) { window.onResults(generation, emptyList(), true, "루미", segment = true) }
                    at(onset + 1100) { window.onResults(generation, phrase, true, "루미", segment = true) }
                } else {
                    at(onset + 1000) { window.onResults(generation, listOf("루미 일"), false, "루미") }
                    at(ready + WakeContract.BACKGROUND_WINDOW_MS) { window.onResults(generation, phrase, true, "루미") }
                }
            }
            return true
        }
        override fun stopListening(): Boolean {
            val gen = window.generation
            stops++
            if (model != Model.MIN_ONLY) at(now + 100) { window.onResults(gen, phrase, true, "루미") }
            return true
        }
        override fun schedule(delayMs: Long) { cancel(); timer = at(now + delayMs) { window.onTimer() } }
        override fun cancel() { timer?.let { events.remove(it) }; timer = null }
        override fun release() { check(running); running = false }
        override fun windowChanged(open: Boolean) = Unit
        override fun closed(reason: String) {
            check(!running)
            val next = requireNotNull(ContinuousWakePolicy.next(reason, 0))
            assertFalse(next.failure)
            at(now + next.delayMs) { open() }
        }
        override fun handoff(generation: Long, handoff: WakeOutcome.Handoff) {
            check(!running)
            assertEquals(expected, handoff)
            handoffs += generation
            result = now - onset
        }
    }

    @Test fun sweepTwoQuietBoundariesAtOneHundredMillisecondIntervals() {
        var misses = 0
        for (onset in 300L..13_000L step 100L) {
            val old = Simulation(Model.ONE_SHOT, onset).latency()
            if (old == null) misses++
            assertEquals("ignored at $onset", old, Simulation(Model.IGNORED, onset).latency())
            assertEquals("segmented at $onset", 1100L, Simulation(Model.SEGMENTED, onset).latency())
            val minimum = Simulation(Model.MIN_ONLY, onset)
            // An engine honouring only the minimum may delay its own final.
            // No endpoint or segment evidence permits forcing it within this 5 s sweep.
            assertNull("minimum at $onset", minimum.latency())
            assertEquals(0, minimum.stops)
            minimum.verifyMinimum()
        }
        assertEquals(18, misses)
    }
}
