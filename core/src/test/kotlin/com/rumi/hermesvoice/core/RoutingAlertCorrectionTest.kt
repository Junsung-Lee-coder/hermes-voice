package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.core.voice.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RoutingAlertCorrectionTest {
    private val own = RoutingContract.buildRoutingPrompt("own", DestinationAllowlist.create(emptyList(), null))
    private fun user(id: Long, body: String) = HistoryMessage(id, "user", body, 0.0)
    private fun reply(id: Long, body: String, reason: String? = "stop") =
        HistoryMessage(id, "assistant", body, 0.0, finishReason = reason)

    @Test fun optionalDescriptionAndContextIndependentShapes() {
        assertTrue(RoutingContract.isStructuredDecision("""{"action":"create","title":"Work","alias":"work","request":"check"}"""))
        assertTrue(RoutingContract.isStructuredDecision("""{"ref":"stale","action":"route","destination":"retired","request":"check"}"""))
        assertFalse(RoutingContract.isStructuredDecision("""{"action":"no_work","question":"Why?"}"""))
        assertFalse(RoutingContract.isStructuredDecision("""{"action":"no_work"} trailing"""))
    }

    @Test fun hiddenPromptAndBlankAssistantAreRetainedForRouting() {
        val rows = JSONArray().put(JSONObject().put("id", 1).put("role", "user").put("content", own).put("display_kind", "hidden"))
            .put(JSONObject().put("id", 2).put("role", "assistant").put("content", ""))
        val json = JSONObject().put("session_id", "router").put("messages", rows)
        assertTrue(HistoryPage.parse(json).messages.isEmpty())
        val raw = HistoryPage.parse(json, rawRouting = true).messages
        assertEquals(listOf(1L, 2L), raw.map { it.rowId })
        assertTrue(RoutingContract.isOwnPrompt(raw.first().text))
        rows.put(JSONObject().put("id", 3).put("role", "user").put("content", "[System: recovery]").put("display_kind", "hidden"))
        assertTrue(HistoryPage.parse(json, rawRouting = true).messages.last().scaffold)
    }

    @Test fun mixedInterleavedBoundariesNeverAuthorizeSpeech() {
        for ((first, second) in listOf(own to "foreign", "foreign" to own)) {
            val entries = RoutingAlertCursor(0, false).scan(listOf(user(1, first), user(2, second),
                reply(3, "first"), reply(4, "second")))
            assertFalse(entries.any { it.kind == RoutingAlertKind.ACTUAL })
        }
    }

    @Test fun blankBecomesFinalBehindFrontier() {
        val first = RoutingAlertCursor(0, false).scan(listOf(user(1, "foreign"), reply(2, "", null), reply(3, "other")))
        val next = first.last().cursor.scan(listOf(reply(2, "finished"), reply(3, "other")))
        assertEquals(listOf(2L), next.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
    }

    @Test fun queuedBoundaryDoesNotStealRunningTurnAndExactOwnReceiptWins() {
        val cursor = RoutingAlertCursor(0, false)
        val rows = listOf(user(1, "foreign"), user(2, own).copy(queuedPrompt = true),
            reply(3, "foreign final"), user(4, own), reply(5, "own final"))
        val entries = cursor.scan(rows) { it.rowId == 5L }
        assertEquals(listOf(3L), entries.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
        assertEquals(listOf(5L), entries.filter { it.kind == RoutingAlertKind.OWN }.map { it.row.rowId })
        val reverse = cursor.scan(listOf(user(1, own), user(2, "foreign").copy(queuedPrompt = true),
            reply(3, "own final"), user(4, "foreign"), reply(5, "foreign final"))) { it.rowId == 3L }
        assertEquals(listOf(5L), reverse.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
    }

    @Test fun unavailableRawBoundaryIsAmbiguous() {
        val rows = listOf(user(1, "projected own").copy(rawKnown = false), reply(2, "plain"))
        assertEquals(RoutingAlertKind.AMBIGUOUS, RoutingAlertCursor(0, false).scan(rows).last().kind)
    }

    @Test fun unresolvedOverflowDoesNotBlockLaterFinals() {
        val entries = RoutingAlertCursor(0, false).scan(listOf(user(1, "foreign")) +
            (2L..130L).map { reply(it, "", null) })
        assertEquals(RoutingAlertKind.OVERFLOW, entries.last().kind)
        assertEquals(130L, entries.last().cursor.through)
        val recovered = entries.last().cursor.scan(listOf(reply(2, "finished"), reply(131, "later")))
        assertEquals(listOf(2L, 131L), recovered.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
        assertEquals(131L, recovered.last().cursor.through)
    }

    @Test fun terminalOwnTurnAndScaffoldDoNotPoisonForeignBoundary() {
        for ((body, reason) in listOf("" to "error", "" to "interrupted", "" to "cancelled", "[SILENT]" to "stop")) {
            val entries = RoutingAlertCursor(0, false).scan(listOf(user(1, own), reply(2, body, reason),
                user(3, "foreign"), user(4, "[System: recovery]").copy(hidden = true, scaffold = true),
                reply(5, "actual")))
            assertEquals(RoutingAlertKind.ACTUAL, entries.last().kind)
            assertTrue(entries.last().cursor.pending.isEmpty())
        }
    }

    @Test fun ambiguousFinalRetainedUntilExactReceipt() {
        val rows = listOf(user(1, own), user(2, "foreign"), reply(3, "same"))
        val first = RoutingAlertCursor(0, false).scan(rows).last()
        assertEquals(RoutingAlertKind.AMBIGUOUS, first.kind)
        assertTrue(3L in first.cursor.ambiguousPending)
        val resolved = first.cursor.scan(rows) { it.rowId == 3L }.last()
        assertEquals(RoutingAlertKind.OWN, resolved.kind)
        assertTrue(resolved.cursor.pending.isEmpty())
    }

    @Test fun completedOwnFrameDoesNotSuppressUnrelatedPlainAssistantWithoutReceipt() {
        val entries = RoutingAlertCursor(0, false).scan(listOf(user(1, own),
            reply(2, "own terminal"), reply(3, "possibly foreign")))
        assertEquals(RoutingAlertKind.OWN, entries[1].kind)
        assertEquals(RoutingAlertKind.AMBIGUOUS, entries[2].kind)
        assertTrue(3L in entries.last().cursor.ambiguousPending)
    }

    @Test fun completedToolStepsDoNotFillPendingCapacity() {
        val rows = listOf(user(1, "foreign")) +
            (2L..150L).map { reply(it, "", "tool_calls").copy(hasToolCalls = true) } +
            listOf(reply(151, "actual"), reply(152, "", null))
        val entries = RoutingAlertCursor(0, false).scan(rows)
        assertEquals(listOf(151L), entries.filter { it.kind == RoutingAlertKind.ACTUAL }.map { it.row.rowId })
        assertEquals(setOf(152L), entries.last().cursor.pending.keys)
        assertEquals(RoutingAlertKind.ACTUAL, entries.last().cursor.scan(listOf(reply(152, "finished"))).last().kind)
    }

    @Test fun ownProvisionalClosesOnlyItsBoundaryAcrossPollsAndBaseline() {
        val rows = listOf(user(10, own), reply(11, "working", null))
        for (baseline in listOf(false, true)) {
            val initial = RoutingAlertCursor(0, false).scan(rows).last().cursor
            val state = RoutingAlertState(InMemoryKeyValueStore())
            state.accept("scope", 0, 100)
            if (baseline) state.baseline("scope", "router", 11, true, awaiting = true, context = initial)
            else {
                state.baseline("scope", "router", 0, false)
                state.advance("scope", "router", initial)
            }
            val complete = state.cursor("scope", "router")!!.scan(listOf(rows[0], reply(11, "own final")))
            assertFalse(complete.last().cursor.awaitingFinal)
            state.advance("scope", "router", complete.last().cursor)
            val foreign = listOf(user(12, "foreign"), reply(13, "actual"))
            for (entry in state.cursor("scope", "router")!!.scan(foreign)) {
                state.advance("scope", "router", entry.cursor, entry.row.takeIf { entry.kind == RoutingAlertKind.ACTUAL })
            }
            assertEquals(listOf(13L), state.pending("scope", "router").map { it.row.rowId })
            state.settle("scope", "router", 13)
            assertTrue(state.cursor("scope", "router")!!.scan(foreign).none { it.kind == RoutingAlertKind.ACTUAL })
        }
        val newer = RoutingAlertCursor(0, false).scan(rows + user(12, own)).last().cursor
        assertTrue(newer.scan(listOf(reply(11, "old final"))).last().cursor.awaitingFinal)
    }

    @Test fun correctedProjectionAndExactReceiptReclassifyPendingRows() {
        val projected = user(1, "foreign").copy(rawKnown = false)
        val answer = reply(2, "actual")
        val parked = RoutingAlertCursor(0, false).scan(listOf(projected, answer)).last().cursor
        val corrected = parked.scan(listOf(projected.copy(rawKnown = true), answer))
        assertEquals(RoutingAlertKind.ACTUAL, corrected.last().kind)
        assertFalse(corrected.last().cursor.awaitingFinal)
        val interleaved = listOf(user(3, own), user(4, "foreign"), reply(5, "actual"))
        val unknown = RoutingAlertCursor(2, false).scan(interleaved).last().cursor
        assertEquals(RoutingAlertKind.ACTUAL, unknown.scan(interleaved.dropLast(1) + interleaved.last().copy(completedUserRowId = 4)).last().kind)
    }

    @Test fun successfulNullReasonReceiptDoesNotPromoteProvisionalOrStructuredRows() {
        val rows = listOf(user(10, "foreign"), reply(11, "working", null),
            reply(12, "recovered", null).copy(persistedFinal = true, completedUserRowId = 10),
            user(13, "foreign"), reply(14, """{"action":"create","title":"Work","alias":"work","request":"check"}""", null)
                .copy(persistedFinal = true, completedUserRowId = 13))
        val entries = RoutingAlertCursor(0, false).scan(rows)
        assertEquals(RoutingAlertKind.NONFINAL, entries[1].kind)
        assertEquals(RoutingAlertKind.ACTUAL, entries[2].kind)
        assertEquals(RoutingAlertKind.STRUCTURED, entries[4].kind)
        assertFalse(reply(20, "length continuation", "length").final)
        assertTrue(reply(20, "successful committed tail", "length").copy(persistedFinal = true).final)
        assertFalse(reply(20, "tool", "tool_calls").copy(persistedFinal = true).final)
    }

    @Test fun pendingOfferAndSettlementSurviveReconstruction() {
        val store = InMemoryKeyValueStore()
        val state = RoutingAlertState(store)
        val phone = OutputOwner(VoiceOrigin.PHONE)
        val watch = OutputOwner(VoiceOrigin.WATCH, "watch")
        state.accept("scope", 0, 100, phone)
        state.baseline("scope", "router", 1, false)
        val row = reply(2, "alert")
        assertTrue(state.advance("scope", "router", RoutingAlertCursor(2, false), row))
        val restored = RoutingAlertState(store)
        assertNull(restored.pending("scope", "router").single().offeredOwner)
        assertTrue(restored.offer("scope", "router", 2, watch, ProactiveDeliveryMode.TTS))
        val offered = RoutingAlertState(store)
        assertEquals(watch, offered.pending("scope", "router").single().offeredOwner)
        assertFalse(offered.offer("scope", "router", 2, phone, ProactiveDeliveryMode.SILENT))
        assertTrue(offered.settle("scope", "router", 2))
        assertTrue(RoutingAlertState(store).pending("scope", "router").isEmpty())
        assertEquals(2L, RoutingAlertState(store).cursor("scope", "router")!!.through)
    }

    @Test fun onlyMatchingProvenUnplayedAttemptCanTransferCustody() {
        val store = InMemoryKeyValueStore()
        val state = RoutingAlertState(store)
        val phone = OutputOwner(VoiceOrigin.PHONE)
        val watch = OutputOwner(VoiceOrigin.WATCH, "watch")
        state.accept("scope", 0, 100, watch)
        state.baseline("scope", "router", 1, false)
        state.advance("scope", "router", RoutingAlertCursor(2, false), reply(2, "body"))
        assertTrue(state.offer("scope", "router", 2, watch, ProactiveDeliveryMode.NOTIFICATION, "attempt-1"))
        val restored = RoutingAlertState(store)
        assertFalse(restored.releaseOffer("scope", "router", 2, watch, "wrong-attempt"))
        assertFalse(restored.offer("scope", "router", 2, phone, ProactiveDeliveryMode.SILENT))
        assertTrue(restored.releaseOffer("scope", "router", 2, watch, "attempt-1"))
        assertTrue(restored.offer("scope", "router", 2, phone, ProactiveDeliveryMode.TTS))
        assertTrue(restored.offer("scope", "router", 2, phone, ProactiveDeliveryMode.TTS, "text-recovery"))
        assertFalse(restored.releaseOffer("scope", "router", 2, phone, "text-recovery"))
    }

    @Test fun firstAudioRefusalRequiresExactOutstandingAttempt() {
        val state = RoutingAlertState(InMemoryKeyValueStore())
        val watch = OutputOwner(VoiceOrigin.WATCH, "watch")
        val phone = OutputOwner(VoiceOrigin.PHONE)
        state.accept("scope", 0, 100, watch)
        state.baseline("scope", "router", 1, false)
        state.advance("scope", "router", RoutingAlertCursor(2, false), reply(2, "actual"))
        assertTrue(state.offer("scope", "router", 2, watch, ProactiveDeliveryMode.TTS, audioAttempt = "first"))
        assertFalse(state.releaseAudioOffer("scope", "router", 2, watch, "old"))
        assertTrue(state.releaseAudioOffer("scope", "router", 2, watch, "first"))
        assertTrue(state.offer("scope", "router", 2, phone, ProactiveDeliveryMode.LIVE, audioAttempt = "second"))
        assertFalse(state.releaseAudioOffer("scope", "router", 2, phone, "first"))
        assertTrue(state.offer("scope", "router", 2, phone, ProactiveDeliveryMode.SILENT, "posted"))
        assertFalse(state.releaseAudioOffer("scope", "router", 2, phone, "second"))
    }

    @Test fun failedReservationRetainsCommittedCursorAndClearRetries() {
        val backing = InMemoryKeyValueStore()
        var fail = false
        val store = object : KeyValueStore by backing {
            override fun commitString(key: String, value: String): Boolean =
                !fail && backing.commitString(key, value)
        }
        val state = RoutingAlertState(store)
        state.accept("scope", 0, 100)
        state.baseline("scope", "router", 1, false)
        fail = true
        assertFalse(state.advance("scope", "router", RoutingAlertCursor(2, false), reply(2, "alert")))
        assertEquals(1L, state.cursor("scope", "router")!!.through)
        assertTrue(state.active("scope", 1))
        fail = false
        assertTrue(state.advance("scope", "router", RoutingAlertCursor(2, false), reply(2, "alert")))
        fail = true
        state.clear()
        assertFalse(state.active("scope", 1))
        assertFalse(state.retryClear())
        fail = false
        assertTrue(state.retryClear())
        assertFalse(RoutingAlertState(store).active("scope", 1))
    }

    @Test fun migratedRowlessDigestDoesNotSuppressSameTextForeignFinal() {
        val store = InMemoryKeyValueStore()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("same".toByteArray())
            .joinToString("") { "%02x".format(it) }
        store.putString("routing_receipts_v1", JSONArray().put(JSONObject().put("router", "router")
            .put("row", -1).put("digest", digest)).put(JSONObject().put("router", "router")
            .put("admission", "old-unproven").put("row", 13)).toString())
        CoreHarness(store = store).use { h ->
            val rows = listOf(user(12, "foreign"), reply(13, "same"))
            assertTrue(h.core.sessions.ownRoutingRows("router", rows).isEmpty())
            assertEquals(RoutingAlertKind.ACTUAL, RoutingAlertCursor(11, false).scan(rows).last().kind)
        }
    }

    @Test fun legacyQuietAndIdenticalBodyWithPositiveForeignIdentity() = kotlinx.coroutines.runBlocking {
        val body = """{"ref":"ref","action":"no_work"}"""
        CoreHarness().use { h ->
            val router = h.core.sessions.ensureRoutingSession().storedSessionId
            h.fake.scripts[router] = { listOf(FakeHermesDashboard.complete(body)) }
            assertTrue(h.core.routeTyped("ref", "quiet", emptyList(), {}) is TypedRouteOutcome.Decided)
        }
        CoreHarness().use { h ->
            val router = h.core.sessions.ensureRoutingSession().storedSessionId
            h.fake.scripts[router] = { listOf(FakeHermesDashboard.complete(body)) }
            h.fake.beforeAdmission = {
                h.fake.injectRow(router, "user", "foreign")
                h.fake.injectFinalRow(router, body, 1.0, "foreign-terminal")
                h.fake.pushLaterTurn(router, "message.complete" to JSONObject().put("text", body)
                    .put("status", "complete").put("message_uid", "foreign-terminal"))
            }
            assertTrue(h.core.routeTyped("ref", "own", emptyList(), {}) is TypedRouteOutcome.Unanswered)
        }
        Unit
    }
}
