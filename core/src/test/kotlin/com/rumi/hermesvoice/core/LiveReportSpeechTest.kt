package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveReportSpeech
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveDialogue
import com.rumi.hermesvoice.core.live.LiveEvent
import com.rumi.hermesvoice.core.live.WatchDirectLive
import com.rumi.hermesvoice.core.live.LiveWire
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*

class LiveReportSpeechTest {
    @Test fun aConversationalReportNeedsItsOwnWordsAfterSend() {
        val report = LiveReportSpeech("The final report is ready for review.")
        assertFalse(report.matches("The final report is ready for review."))
        report.sent = true
        assertFalse(report.matches("Welcome back."))
        assertFalse(report.matches("The final"))
        assertTrue(report.matches(" report is ready for review."))
    }

    @Test fun newTurnClearsThePartialMatchAndOnlyAnIsolatedCallUsesGenericOutput() {
        val report = LiveReportSpeech("Earlier result")
        report.sent = true
        assertFalse(report.matches("Earlier"))
        report.newTurn()
        assertFalse(report.matches("result"))
        report.exclusive = true
        assertTrue(report.matches("The task has finished."))
    }

    @Test fun cardinalAndYearReadingsMatchInEitherSpelling() {
        val forms = listOf("2026", "twenty twenty-six", "two thousand and twenty six")
        for (body in forms) for (caption in forms) {
            val speech = LiveReportSpeech(body)
            speech.sent = true
            assertFalse(speech.matches("twenty twenty-seven."))
            speech.newTurn()
            assertTrue(speech.matches("$caption."))
        }
        for ((digits, spoken) in listOf("9" to "nine", "21" to "twenty-one")) {
            for ((body, caption) in listOf(digits to spoken, spoken to digits)) {
                val speech = LiveReportSpeech(body)
                speech.sent = true
                assertTrue(speech.matches("$caption."))
            }
        }
    }

    @Test fun incompleteNumberOrWordCannotWitnessAShortReport() {
        for ((body, prefix, tail) in listOf(Triple("9", "Count: 9", "0."), Triple("OK", "ok", "ayish."))) {
            val speech = LiveReportSpeech(body)
            speech.sent = true
            assertFalse(speech.matches(prefix))
            assertFalse(speech.matches(tail))
            assertFalse(speech.matchesAccumulated(quiet = true))
            speech.newTurn()
            assertFalse(speech.matches(body))
            assertTrue(speech.matchesAccumulated(quiet = true))
        }
    }

    @Test fun mixedTextDoesNotRequireFormalSymbolNames() {
        for ((body, captions) in listOf(
            "Total: $5." to listOf("Total: 5 dollars.", "Total: five dollars.", "Total: $5."),
            "$5" to listOf("5 dollars.", "five dollars.", "$5."),
            "Done 👍" to listOf("Done, thumbs up.", "Done.")
        )) {
            for (caption in captions) {
                val speech = LiveReportSpeech(body)
                speech.sent = true
                assertTrue("$body / $caption", speech.matches(caption))
            }
        }
    }

    @Test fun rawWhitespaceDeltaSeparatesNumericTokens() {
        val speech = LiveReportSpeech("12 34")
        speech.sent = true
        assertFalse(speech.matches("12"))
        assertFalse(speech.matches(" "))
        assertFalse(speech.matches("34"))
        assertTrue(speech.matchesAccumulated(quiet = true))
    }

    @Test fun compactFirstLabelRequiresFollowingBody() {
        val label = "A reply from conversation inprogress: "
        val speech = LiveReportSpeech("in progress", label = label)
        speech.sent = true
        assertFalse(speech.matches("A reply from conversation in progress."))
        assertFalse(speech.matchesAccumulated(quiet = true))
        assertTrue(speech.matches(" In progress."))
        val repeated = LiveReportSpeech("A reply from conversation booking.", label = "A reply from conversation booking: ")
        repeated.sent = true
        assertFalse(repeated.matches("A reply from conversation booking."))
        assertTrue(repeated.matches(" A reply from conversation booking."))
    }

    @Test fun labelSubstringDoesNotRequireNewWording() {
        val label = "A reply from conversation booking: "
        val report = LiveReportSpeech("OK", label = label)
        report.sent = true
        assertFalse(report.matches("booking"))
        report.newTurn()
        assertFalse(report.matches(label))
        assertTrue(report.matches("OK."))
    }

    @Test fun ownAppendStartFiltersEarlierTimedFragmentsIncludingBeforeReceipt() {
        val speech = LiveReportSpeech("Yes.")
        speech.sent = true
        speech.arm(10, publicTiming = true)
        assertFalse(speech.matches("Yes.", 10))
        assertTrue(speech.matchesAccumulated(quiet = true))
        speech.appended(30)
        assertFalse(speech.matchesAccumulated(quiet = true))
        assertFalse(speech.matches("Yes.", 20))
        assertTrue(speech.matches("Yes.", 30))
    }

    @Test fun newerInputInvalidatesWitnessUntilActualNewStimulus() {
        val speech = LiveReportSpeech("Yes.")
        speech.sent = true
        speech.arm(10, publicTiming = false)
        assertFalse(speech.matches("Ye"))
        speech.newerInput()
        speech.newTurn()
        assertFalse(speech.matches("Yes."))
        assertFalse(speech.matchesAccumulated(quiet = true))
        val read = speech.exactReadObserver(20, publicTiming = false)
        assertTrue(read.matches("Yes."))
        assertFalse(speech.matches("Yes."))
    }

    @Test fun documentedTimelineSurvivesDirectRelayAndAlternateCaptionsStayUntimed() {
        val ack = """{"type":"session.commentary.appended","client_event_id":"report","start_ms":50,"end_ms":80}"""
        val caption = """{"type":"session.output_transcript.delta","event_id":"output","start_ms":60,"end_ms":70,"delta":"Yes."}"""
        val relay = WatchDirectLive.EventRelay(0, normalizeTranscripts = true)
        assertEquals(50L, LiveWire.appendedStartMs(ack))
        assertEquals(50L, LiveWire.appendedStartMs(requireNotNull(relay.forward(ack, 90))))
        assertNull(LiveWire.appendedStartMs("""{"type":"session.commentary.appended","client_event_id":"report"}"""))
        for (raw in listOf(caption, requireNotNull(relay.forward(caption, 90)))) {
            val output = LiveDialogue("call", "scope").receive(raw) as LiveEvent.Transcript
            assertEquals(60L, output.sessionStartMs)
            assertEquals(70L, output.sessionEndMs)
            assertFalse(output.displayOnly)
        }
        val frameless = LiveDialogue("call", "scope").apply { dialect = LiveDialect.FRAMELESS }
        val final = """{"type":"turn.done","turn":{"role":"assistant","id":"turn","transcript":"Yes."}}"""
        val output = frameless.receive(final) as LiveEvent.Transcript
        assertNull(output.sessionStartMs)
        assertFalse(output.displayOnly)
        val realtime = """{"type":"response.output_audio_transcript.delta","event_id":"alt","item_id":"item","delta":"Yes."}"""
        val alternate = WatchDirectLive.EventRelay(0, normalizeTranscripts = true)
        for (raw in listOf(realtime, requireNotNull(alternate.forward(realtime, 90)))) {
            val display = LiveDialogue("call", "scope").receive(raw) as LiveEvent.Transcript
            assertNull(display.sessionStartMs)
            assertTrue(display.displayOnly)
        }
    }

    @Test fun repeatedFramelessFinalNeedsANewAssistantTurnIdentity() {
        val dialogue = LiveDialogue("call", "scope").apply { dialect = LiveDialect.FRAMELESS }
        val relay = WatchDirectLive.EventRelay(0, normalizeTranscripts = true,
            framelessTurns = true, framelessControl = true)
        fun receive(raw: String) = dialogue.receive(requireNotNull(relay.forward(raw, 10)))
        fun finalFor(id: String) = """{"type":"turn.done","turn":{"id":"$id","role":"assistant","transcript":"Yes."}}"""
        assertNotNull(receive(finalFor("one")))
        assertNull(receive(finalFor("echo")))
        assertNull(receive("""{"type":"turn.created","turn":{"id":"two","role":"assistant"}}"""))
        val second = finalFor("two")
        val output = receive(second) as LiveEvent.Transcript
        assertEquals("Yes.", output.fragment?.text)
        assertNull(output.sessionStartMs)
        assertNull(receive(second))
    }

    @Test fun earlierOfferedProseExcludesSharedWindowsAcrossSpokenForms() {
        val cases = listOf(
            Triple("The migration completed successfully. Full details are in the conversation.",
                "Full details are in the conversation. Purchase orders require manager approval.",
                "Full details are in the conversation."),
            Triple("The next delivery is scheduled for 8 PM.", "The next delivery is scheduled for 9 PM.",
                "The next delivery is scheduled for eight PM."),
            Triple("The migration completed successfully. The deadline is 2026.",
                "The deadline is twenty twenty-six. Purchase orders require manager approval.",
                "The deadline is twenty twenty-six.")
        )
        for ((earlier, body, tail) in cases) {
            val speech = LiveReportSpeech(body, earlierReports = listOf(earlier))
            speech.sent = true
            speech.arm(10, publicTiming = true)
            assertFalse(speech.matches(tail, 110, 200))
            assertFalse(speech.matchesAccumulated(quiet = true))
            speech.appended(100)
            assertFalse(speech.matchesAccumulated(quiet = true))
            assertTrue(speech.matches(" $body", 210, 300))
        }
    }

    @Test fun earlierContextCannotWitnessSharedShortValueOnLaterTimeline() {
        for ((earlier, body, tail) in listOf(
            Triple("The migration completed successfully. The deadline is 2026.",
                "twenty twenty-six", "The deadline is twenty twenty-six."),
            Triple("The migration completed successfully. The deadline is two thousand twenty six.",
                "twenty twenty-six", "The deadline is twenty twenty-six."),
            Triple("The migration completed successfully. Status: ✅", "✅", "Status: check mark."),
            Triple("The migration completed successfully. Total: $5.", "5 dollars", "Total: five dollars.")
        )) {
            val speech = LiveReportSpeech(body, symbol = body.takeIf { it == "✅" }, earlierReports = listOf(earlier))
            speech.sent = true
            speech.arm(10, publicTiming = true)
            speech.appended(100)
            assertFalse(speech.matches(tail, 110, 200))
            assertFalse(speech.matchesAccumulated(quiet = true))
            assertTrue(speech.matches(" $body.", 300, 400))
        }
    }

    @Test fun faithfulMixedAmountWitnessesEvenWhenAnEarlierResultContainedIt() {
        val speech = LiveReportSpeech("Total: $5.",
            earlierReports = listOf("The migration completed successfully. Total: $5."))
        speech.sent = true
        assertTrue(speech.matches("Total: five dollars."))
    }

    @Test fun inputTimingAndDistinctiveOutputPreserveAttribution() {
        for (beforeAck in listOf(true, false)) {
            val short = LiveReportSpeech("Yes.")
            short.sent = true
            short.arm(10, publicTiming = true)
            if (!beforeAck) short.appended(1000)
            short.newerInput(900)
            if (beforeAck) {
                assertFalse(short.matches("Yes.", 1100, 1200))
                short.appended(1000)
                assertTrue(short.matchesAccumulated())
            } else assertTrue(short.matches("Yes.", 1100, 1200))
        }
        val long = LiveReportSpeech("The migration completed successfully.")
        long.sent = true
        long.arm(10, publicTiming = true)
        long.appended(1000)
        long.newerInput(1100)
        assertTrue(long.matches("The migration completed successfully.", 1200, 1300))

        val short = LiveReportSpeech("Yes.")
        short.sent = true
        short.arm(10, publicTiming = true)
        short.newerInput(1100)
        short.appended(1000)
        assertFalse(short.matches("Yes.", 1200, 1300))
        val read = short.exactReadObserver(20, publicTiming = true)
        read.appended(1400)
        read.newerInput(1500)
        assertFalse(read.matches("Yes.", 1600, 1700))
        assertFalse(read.matchesAccumulated(quiet = true))
    }

    @Test fun approximateOutputIntervalOverlappingAppendMatchesBeforeOrAfterReceipt() {
        val body = "The migration completed successfully."
        for (beforeAck in listOf(true, false)) {
            val speech = LiveReportSpeech(body)
            speech.sent = true
            speech.arm(10, publicTiming = true)
            if (!beforeAck) speech.appended(1000)
            assertEquals(!beforeAck, speech.matches(body, 995, 1600))
            if (beforeAck) speech.appended(1000)
            assertTrue(speech.matchesAccumulated())
            speech.newTurn()
            assertFalse(speech.matches(body, 900, 994))
            assertTrue(speech.matches(body, 990, 995))
        }
    }

    @Test fun delimitersSeparateSpokenNumberListsFromYears() {
        for (body in listOf("18, 20", "eighteen, twenty")) {
            val speech = LiveReportSpeech(body)
            speech.sent = true
            assertTrue(speech.matches("Eighteen, twenty."))
            speech.newTurn()
            assertFalse(speech.matches("1820."))
        }
        val year = LiveReportSpeech("1820")
        year.sent = true
        for (delimiter in listOf(", ", "; ", ". ")) {
            assertFalse(year.matches("Eighteen${delimiter}twenty."))
            year.newTurn()
        }
        assertTrue(year.matches("Eighteen twenty."))
    }

    @Test fun wholeBodyComparisonPreservesSpacingAndOkaySpelling() {
        for ((body, caption) in listOf("OK" to "Okay.", "okay" to "OK.",
            "web site" to "website.", "website" to "web site.", "완료 되었습니다" to "완료되었습니다.")) {
            val speech = LiveReportSpeech(body)
            speech.sent = true
            assertTrue("$body / $caption", speech.matches(caption))
        }
        for ((body, unrelated) in listOf("9" to "90.", "OK" to "okayish.", "web site" to "web sites.")) {
            val speech = LiveReportSpeech(body)
            speech.sent = true
            assertFalse(speech.matches(unrelated))
            assertFalse(speech.matchesAccumulated(quiet = true))
        }
    }

    @Test fun variedConversationIntroductionCannotWitnessBodyInsideAlias() {
        for (alias in listOf("inprogress", "projectinprogressstatus", "the projectinprogressstatus")) {
            val separated = if (alias == "inprogress") "in progress" else "project in progress status"
            for (intro in listOf("A reply from the conversation", "Reply from conversation", "")) {
                val speech = LiveReportSpeech("in progress", label = "A reply from conversation $alias: ")
                speech.sent = true
                assertFalse(speech.matches("$intro $separated."))
                assertFalse(speech.matchesAccumulated(quiet = true))
                if (alias != "inprogress") assertFalse(speech.matches(" Again, $separated."))
                assertTrue(speech.matches(" In progress."))
            }
        }
    }

    @Test fun delayedRepeatedFramelessFinalCannotConsumeNewerPrefix() {
        val dialogue = LiveDialogue("call", "scope").apply { dialect = LiveDialect.FRAMELESS }
        val relay = WatchDirectLive.EventRelay(0, normalizeTranscripts = true,
            framelessTurns = true, framelessControl = true)
        fun receive(raw: String) = dialogue.receiveAll(requireNotNull(relay.forward(raw, 10)))
        fun created(id: String) = receive("""{"type":"turn.created","turn":{"id":"$id","role":"assistant"}}""")
        fun final(id: String, text: String) =
            receive("""{"type":"turn.done","turn":{"id":"$id","role":"assistant","transcript":"$text"}}""")
        created("a")
        assertEquals(1, final("a", "Yes.").size)
        created("b")
        created("c")
        receive("""{"type":"output_transcript.added","item":{"text":"No"}}""")
        assertTrue(final("b", "Yes.").isEmpty())
        assertFalse(dialogue.completedAssistantCaption)
        assertEquals("No", dialogue.voiceContext().last().text)
        assertEquals(" thanks.", (final("c", "No thanks.").single() as LiveEvent.Transcript).fragment?.text)
        assertEquals("No thanks.", dialogue.voiceContext().last().text)
    }

    @Test fun fullySharedLongReportNeedsWholeBodyWithoutEarlierContext() {
        val body = "Purchase orders require manager approval."
        val earlier = "The migration completed successfully. For staging only, purchase orders require manager approval."
        val speech = LiveReportSpeech(body, earlierReports = listOf(earlier))
        speech.sent = true
        speech.arm(10, publicTiming = true)
        speech.appended(10_500)
        assertFalse(speech.matches("For staging only, purchase orders require ", 10_600, 10_900))
        assertFalse(speech.matchesAccumulated(quiet = true))
        assertFalse(speech.matches("manager approval.", 10_900, 11_000))
        assertFalse(speech.matchesAccumulated(quiet = true))
        assertTrue(speech.matches(" $body", 11_100, 11_900))
        speech.newTurn()
        assertFalse(speech.matches("Purchase orders require "))
        assertTrue(speech.matches("manager approval."))
    }

    @Test fun earlierMixedGlyphIsExcludedForPlainSpokenBody() {
        val body = "check mark"
        val speech = LiveReportSpeech(body,
            earlierReports = listOf("The migration completed successfully. Status: ✅"))
        speech.sent = true
        assertFalse(speech.matches("Status: check mark."))
        assertFalse(speech.matchesAccumulated(quiet = true))
        assertTrue(speech.matches(" Check mark."))
    }

    @Test fun longAmountReportMatchesItsDistinctiveNaturalCurrencyReading() {
        val earlier = "$5 is the shipping charge for this order."
        for (caption in listOf("Six dollars is the shipping charge for this order.",
            "A reply from conversation booking: Six dollars is the shipping charge for this order.",
            "$6 is the shipping charge for this order.")) {
            val speech = LiveReportSpeech("$6 is the shipping charge for this order.",
                label = "A reply from conversation booking: ",
                earlierReports = listOf(earlier, "Five dollars is the shipping charge for this order."))
            speech.sent = true
            assertFalse(speech.matches("Five dollars is the shipping charge for this order."))
            speech.newTurn()
            assertTrue(caption, speech.matches(caption))
        }
    }

    @Test fun overlappingInputIntervalInterruptsShortBodyBeforeOrAfterAck() {
        for (beforeAck in listOf(true, false)) {
            for (end in listOf(994L, 995L, 1300L)) {
                val speech = LiveReportSpeech("Yes.")
                speech.sent = true
                speech.arm(10, publicTiming = true)
                if (!beforeAck) speech.appended(1000)
                speech.newerInput(900, end)
                if (beforeAck) {
                    assertFalse(speech.matches("Yes.", 1400, 1500))
                    speech.appended(1000)
                    assertEquals(end == 994L, speech.matchesAccumulated())
                } else assertEquals(end == 994L, speech.matches("Yes.", 1400, 1500))
            }
        }
    }

    @Test fun bodyBeforeConversationAliasWitnessesOnWholeTokens() {
        for ((body, alias, caption) in listOf(
            Triple("OK", "booking", "Okay, for booking."),
            Triple("in progress", "projectinprogressstatus", "In progress, for project in progress status."))) {
            val speech = LiveReportSpeech(body, label = "A reply from conversation $alias: ")
            speech.sent = true
            assertFalse(speech.matches("A reply from conversation $alias."))
            speech.newTurn()
            assertTrue(caption, speech.matches(caption))
        }
    }

    @Test fun exactReadKeepsOriginalTimelineAndAccumulatedWords() {
        val original = LiveReportSpeech("The migration completed successfully.")
        original.sent = true
        original.arm(10, publicTiming = true)
        original.appended(1000)
        val read = original.exactReadObserver(20, publicTiming = true)
        read.appended(7000)
        assertFalse(read.matches("The migration completed successfully.", 5000, 6400))
        assertTrue(original.matches("The migration completed successfully.", 5000, 6400))

        val split = LiveReportSpeech("Purchase order")
        split.sent = true
        split.arm(10, publicTiming = true)
        split.appended(1000)
        assertFalse(split.matches("Purchase ", 5000, 5500))
        val splitRead = split.exactReadObserver(20, publicTiming = true)
        splitRead.appended(7000)
        assertFalse(splitRead.matches("order.", 5600, 6400))
        assertTrue(split.matches("order.", 5600, 6400))
        assertTrue(splitRead.matches("Purchase order.", 7100, 7300))
    }

    @Test fun knownOlderFramelessFinalCannotConsumeCompatibleNewerPrefix() {
        val dialogue = LiveDialogue("call", "scope").apply { dialect = LiveDialect.FRAMELESS }
        val relay = WatchDirectLive.EventRelay(0, normalizeTranscripts = true,
            framelessTurns = true, framelessControl = true)
        fun receive(raw: String) = dialogue.receiveAll(requireNotNull(relay.forward(raw, 10)))
        fun created(id: String) = receive("""{"type":"turn.created","turn":{"id":"$id","role":"assistant"}}""")
        fun final(id: String, text: String) =
            receive("""{"type":"turn.done","turn":{"id":"$id","role":"assistant","transcript":"$text"}}""")
        created("a")
        assertEquals(1, final("a", "Yes.").size)
        created("b")
        created("c")
        receive("""{"type":"output_transcript.added","item":{"text":"Ye"}}""")
        assertTrue(final("b", "Yes.").isEmpty())
        assertFalse(dialogue.completedAssistantCaption)
        assertEquals("Ye", dialogue.voiceContext().last().text)
        assertEquals("sterday was sunny.", (final("c", "Yesterday was sunny.").single() as LiveEvent.Transcript).fragment?.text)
        assertEquals("Yesterday was sunny.", dialogue.voiceContext().last().text)
    }

    @Test fun instructionUsesExistingDialectAndByteBound() {
        val text = "Read the following exactly, without an introduction or explanation: <say>" +
            "보고 결과입니다. ".repeat(100) + "</say>"
        for (dialect in LiveDialect.values()) {
            val pieces = LiveWire.append("instructions", null, text, dialect).map(::JSONObject)
            assertTrue(pieces.size > 1)
            val contents = pieces.map {
                if (dialect == LiveDialect.FRAMELESS) {
                    assertEquals("session.context.append", it.getString("type"))
                    assertEquals("commentary", it.getString("channel"))
                    it.getJSONArray("content").getJSONObject(0).getString("text")
                } else {
                    assertEquals("session.instructions.append", it.getString("type"))
                    it.getString("content")
                }
            }
            assertTrue(contents.all { it.toByteArray(Charsets.UTF_8).size <= 480 })
            assertEquals(text, contents.joinToString(""))
        }
    }
}
