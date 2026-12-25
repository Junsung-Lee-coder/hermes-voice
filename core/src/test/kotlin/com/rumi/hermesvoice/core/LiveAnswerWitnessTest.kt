package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.live.LiveAnswerWitness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A lost receipt is replaced only by the answer's own words, heard on this call after it was offered. */
class LiveAnswerWitnessTest {
    private val answer = "The meeting moved to Thursday at three in the large room."
    private val witness = LiveAnswerWitness<String>()
    private fun offer(id: Long = 1, body: String = answer, at: Long = 10, earlier: List<String> = emptyList()) {
        witness.track(id, "item-$id", body, earlier); witness.offered(id, at)
    }
    private val none = emptyList<String>()

    @Test fun itsOwnWordsSettleItOnce() {
        offer()
        assertEquals(none, witness.output("The meeting ", 11))
        assertEquals("a good part of it is enough", listOf("item-1"), witness.output("moved to Thursday at three ", 12))
        assertEquals(none, witness.output("$answer ", 13))
    }

    @Test fun wordsBeforeTheOfferOrWithoutOneProveNothing() {
        witness.track(1, "item-1", answer)
        assertEquals(none, witness.output("$answer ", 11))
        witness.offered(1, 12)
        assertEquals(none, witness.output("$answer ", 12))
        assertEquals(none, witness.quiet())
        witness.refused(1)
        assertEquals(none, witness.output("$answer ", 13))
    }

    @Test fun aLastWordCountsOnlyWhenItIsOver() {
        offer(body = "Yes.")
        assertEquals("it could still become another word", none, witness.output("Yes", 11))
        assertEquals(listOf("item-1"), witness.quiet())
    }

    @Test fun twoTurnsAreNeverJoined() {
        offer()
        witness.output("The meeting ", 11)
        assertEquals(none, witness.turnEnded(complete = true))
        assertEquals(none, witness.output("moved to Thursday ", 12))
        assertEquals(none, witness.quiet())
    }

    @Test fun theSameWordsOfferedTwiceSettleOnlyTheFirst() {
        offer(1); offer(2)
        assertEquals(listOf("item-1"), witness.output("$answer ", 11))
        assertEquals(none, witness.output("$answer ", 12))
        witness.alsoOffered("A report about the garden fence.")
        offer(4, "A report about the garden fence.", 12)
        assertEquals(none, witness.output("A report about the garden fence. ", 13))
        offer(3, "Short other answer about lunch.", 12, listOf("Short other answer about lunch."))
        assertEquals(none, witness.output("Short other answer about lunch. ", 13))
    }

    /** Two similar answers on one call, in either order: the words they share settle neither. */
    @Test fun oneAnswerIsNeverSettledByAnothersWords() {
        val monday = "The review on Monday starts at three in the large room."; val tuesday = "The review on Tuesday starts at three in the large room."
        offer(1, monday); offer(2, tuesday)
        assertEquals(none, witness.output("It starts at three in the large room. ", 11))
        assertEquals(listOf("item-2"), witness.output("$tuesday ", 12))
        assertEquals(listOf("item-1"), witness.output("$monday ", 13))
        offer(3, "The garden report on Friday is ready to read.", 14)
        witness.alsoOffered("The garden report on Sunday is ready to read.")
        assertEquals("a later report shares them", none, witness.output("The garden report on Sunday is ready to read. ", 15))
    }

    @Test fun whatWasHeardStaysWhenAnotherAnswerArrivesMeanwhile() {
        offer(1, "The review on Monday starts at three in the large room.")
        assertEquals(none, witness.output("The review on Mon", 11))
        offer(2, "The review on Tuesday starts at three in the large room.", 11)
        assertEquals(listOf("item-1"), witness.output("day starts at three ", 12))
    }

    @Test fun aShortAnswerInsideALongerOneIsNotSettledByWords() {
        offer(1, "Yes."); offer(2, "Yes, the review moved to Thursday at three.")
        assertEquals(none, witness.output("Yes, ", 11))
        assertEquals(listOf("item-2"), witness.output("the review moved to Thursday at three. ", 12))
        assertEquals(none, witness.quiet())
    }

    @Test fun aReceiptOrARetractionEndsIt() {
        offer(); witness.drop(1)
        assertEquals(none, witness.output("$answer ", 11))
        offer(1, at = 11) // the same row prepared again keeps its own words
        assertEquals(listOf("item-1"), witness.output("$answer ", 12))
        offer(3, "The review on Monday starts at three.", 12); witness.drop(3)
        offer(3, "The review on Monday starts at three in the large room.", 12) // and in full after an excerpt of it
        assertEquals(listOf("item-3"), witness.output("The review on Monday starts at three ", 13))
        offer(2, "Another answer about the budget."); witness.clear()
        assertEquals(none, witness.output("Another answer about the budget. ", 14))
    }

    @Test fun aCorrectedCaptionReplacesItsProvisionalWords() {
        offer()
        witness.output("The meat ", 11)
        witness.corrected("$answer ", runStart = 11)
        assertEquals(listOf("item-1"), witness.turnEnded(complete = true))
        offer(2, "Another answer about the budget.", 20)
        witness.output("words of ", 21)
        witness.corrected("Another answer about the budget. ", runStart = 19) // the run began before the offer
        assertEquals(none, witness.turnEnded(complete = true))
    }

    @Test fun theCallerSpeakingOverAShortAnswerLeavesItOpen() {
        offer(1, "Yes.")
        witness.input(11, null, null)
        assertEquals(none, witness.output("Yes. ", 12))
        assertEquals(none, witness.quiet())
    }

    @Test fun anEndingCallAcceptsOnlyAnUnambiguousLastWord() {
        offer(1, "Yes")
        witness.output("Yes", 11)
        assertTrue(witness.ending(listOf("What about yesterday?")).isEmpty())
        assertEquals(listOf("item-1"), witness.ending(listOf("Is it done?")))
    }

    @Test fun itStaysBounded() {
        val names = listOf("apple", "bridge", "candle", "desert", "engine", "forest", "garden", "harbour", "island", "jacket", "kitchen", "ladder", "mirror", "needle", "orange", "pencil", "quarry", "river")
        names.forEachIndexed { i, name -> offer(i + 1L, "Everything about the $name was settled this morning.") }
        assertEquals("the oldest keeps its one more offer", none, witness.output("Everything about the apple was settled this morning. ", 11))
        assertEquals(listOf("item-18"), witness.output("Everything about the river was settled this morning. ", 12))
        for (i in 1..300) witness.alsoOffered("Other text $i")
        assertEquals("too many texts to tell apart", none, witness.output("Everything about the pencil was settled this morning. ", 13))
        offer(400, "A new answer about something else entirely.", 13)
        assertEquals(none, witness.output("A new answer about something else entirely. ", 14))
    }
}
