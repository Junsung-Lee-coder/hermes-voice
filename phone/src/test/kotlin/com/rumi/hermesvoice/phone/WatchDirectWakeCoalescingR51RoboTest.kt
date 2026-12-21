package com.rumi.hermesvoice.phone

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchDirectWakeCoalescingR51RoboTest {
    private val call = DirectStartupFixture()

    @Before fun setUp() = call.setUp()
    @After fun tearDown() = call.tearDown()

    @Test fun wakesWithTheCompleteCatalogueWhenItFinishesAfterTheOffer() {
        val question = "What is two plus four?"
        call.open(recognized = question)
        call.queueOffer()
        call.advance(1_000)
        call.queueOffer() // neither consumes another dispatch nor restarts the wait
        assertNoDispatch()
        call.releaseCatalogue()
        assertTrue("verification releases the offer without needing the timer", call.awaitAnswer())
        val history = call.requests().single()
        assertEquals(2, history.length())
        val prompt = history.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(prompt.contains("Available conversation titles and aliases") && prompt.contains("Alpha"))
        assertTrue(prompt.contains("respond aloud to the last user message"))
        assertEquals("user", history.getJSONObject(1).getString("role"))
        assertEquals(question, history.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text"))
        call.startListening()
        call.queueOffer()
        call.advanceWithPings(12_000)
        assertTrue(call.ready())
        assertEquals(1, call.requests().size)
        assertTrue(call.instructions().isEmpty())
        assertTrue(call.setupRecords().single().contains("startup_catalog=VERIFIED wake_seed=true wake_cue=true"))
    }

    @Test fun j93BareWakeWaitsForVerificationThenStartsWithPartialDisplay() {
        call.addJ93Catalogue(84)
        call.open(recognized = null)
        call.queueOffer()
        call.advance(1_000)
        assertNoDispatch()
        call.releaseCatalogue()
        assertTrue(call.awaitAnswer())
        val history = call.requests().single()
        assertEquals(1, history.length())
        val prompt = history.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(prompt.contains("Showing "))
        assertTrue(prompt.contains("of 85 verified conversations"))
        assertFalse(prompt.contains("respond aloud to the last user message"))
        call.startListening()
        assertTrue(call.ready())
        assertEquals(85, call.app.live.state.value.choices.size)
        assertTrue(call.instructions().isEmpty())
        assertTrue(call.setupRecords().single().contains("startup_catalog=VERIFIED_PARTIAL"))
    }

    @Test fun bareWakeIncludesTheVerifiedCatalogueWithoutAnOpeningPrompt() {
        call.open(recognized = null)
        call.queueOffer()
        call.advance(1_000)
        assertNoDispatch()
        call.releaseCatalogue()
        assertTrue(call.awaitAnswer())
        val request = call.sessionRequests().single()
        assertEquals("v=0\r\ns=synthetic watch offer\r\n", request.getString("sdp"))
        val history = request.getJSONArray("history")
        assertEquals(1, history.length())
        val developer = history.getJSONObject(0)
        assertEquals("developer", developer.getString("role"))
        val part = developer.getJSONArray("content").getJSONObject(0)
        assertEquals("input_text", part.getString("type"))
        val text = part.getString("text")
        assertTrue(text.contains("Available conversation titles and aliases") && text.contains("Alpha"))
        assertFalse(text.contains("respond aloud to the last user message"))
        call.startListening()
        call.queueOffer()
        assertTrue(call.ready())
        assertTrue(call.providerCommands().isEmpty())
        assertEquals(1, call.requests().size)
        assertTrue(call.setupRecords().single().contains("startup_catalog=VERIFIED wake_seed=false wake_cue=false"))
    }

    @Test fun j80BareWakeVerifiesAfter5500msInOnePost() = verifySlowWake(null)

    @Test fun j80SeededWakeVerifiesAfter5500msInOnePost() = verifySlowWake("What is two plus four?")

    @Test fun j81BareWakeVerifiesAfter35SecondsInOnePost() = verifySlowWake(null, 35_000)

    @Test fun j81SeededWakeVerifiesAfter35SecondsInOnePost() = verifySlowWake("What is two plus four?", 35_000)

    private fun verifySlowWake(question: String?, waitMs: Long = 5_500) {
        call.open(recognized = question)
        call.queueOffer()
        call.advanceWithPings(waitMs)
        assertNoDispatch()
        call.releaseCatalogue()
        assertTrue("completion dispatches without advancing the clock", call.awaitAnswer())
        val history = call.requests().single()
        val seeded = question != null
        assertEquals(if (seeded) 2 else 1, history.length())
        val developer = history.getJSONObject(0)
        assertEquals("developer", developer.getString("role"))
        val prompt = developer.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(prompt.contains("Available conversation titles and aliases") && prompt.contains("Alpha"))
        assertEquals(seeded, prompt.contains("respond aloud to the last user message"))
        if (seeded) {
            val user = history.getJSONObject(1)
            assertEquals("user", user.getString("role"))
            assertEquals(question, user.getJSONArray("content").getJSONObject(0).getString("text"))
        }
        val setup = call.setupRecords().single()
        assertTrue(Regex("stage=SETUP path=WATCH_DIRECT startup_catalog=VERIFIED wake_seed=$seeded wake_cue=$seeded " +
            "offer_wait_ms=$waitMs catalog_elapsed_ms=[0-9]+ catalog_pages=[1-9][0-9]*").matches(setup))
        call.startListening()
        call.queueOffer()
        call.advanceWithPings(7_000)
        assertTrue(call.ready())
        assertTrue(call.instructions().isEmpty())
        assertEquals(1, call.sessionRequests().size)
    }

    @Test fun heldBareWakeCatalogueStaysUnavailableAfterTheOriginalOfferLimit() {
        call.open(recognized = null)
        call.queueOffer()
        call.advance(2_000)
        call.queueOffer()
        call.keepAlive()
        call.advanceWithPings(57_999)
        assertNoDispatch()
        call.advance(1)
        assertTrue("the call starts even though the catalogue remains held", call.awaitAnswer())
        val pending = call.requests().single()
        assertEquals(1, pending.length())
        val text = pending.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text.contains("conversation list is unavailable for this call"))
        assertFalse(text.contains("Alpha") || text.contains("respond aloud to the last user message"))
        call.startListening()
        assertFalse(call.ready())
        assertTrue(call.catalogueUnavailable())
        call.releaseCatalogue()
        call.advance(1_000)
        call.queueOffer()
        assertFalse(call.ready())
        assertTrue(call.catalogueUnavailable())
        assertTrue(call.choicesEmpty())
        assertTrue(call.providerCommands().isEmpty())
        assertEquals(pending.toString(), call.requests().single().toString())
        assertTrue(call.setupRecords().single().contains("startup_catalog=PENDING wake_seed=false wake_cue=false"))
    }

    @Test fun normalTalkDispatchesImmediatelyWithTheCatalogueHeld() {
        call.open(recognized = null, wake = false)
        call.queueOffer()
        assertTrue(call.awaitAnswer())
        assertTrue(call.setupRecords().single().contains("startup_catalog=PENDING wake_seed=false"))
        call.startListening()
        assertFalse(call.ready())
        call.verifyCatalogue()
        assertTrue(call.ready())
        assertTrue(call.instructions().joinToString("") { it.getString("content") }.contains("Alpha"))
        assertEquals(1, call.requests().size)
    }

    @Test fun blankWakeCoalescesWithoutASeed() {
        call.open(recognized = "  ")
        call.queueOffer()
        assertNoDispatch()
        call.releaseCatalogue()
        assertTrue(call.awaitAnswer())
        assertEquals(1, call.requests().single().length())
        assertTrue(call.setupRecords().single().contains("startup_catalog=VERIFIED wake_seed=false wake_cue=false"))
    }

    @Test fun stopWhileCoalescingDiscardsTheConsumedOfferAndLaterPackets() {
        call.open()
        call.queueOffer()
        call.stop()
        call.releaseCatalogue()
        call.queueOffer()
        call.advance(60_000)
        assertNoDispatch()
    }

    @Test fun failedCatalogueKeepsTheExistingSetupFailureAndDoesNotDispatch() {
        call.open()
        call.queueOffer()
        call.refuseCatalogue()
        assertTrue(call.awaitEnd())
        assertTrue(call.failed())
        call.advance(60_000)
        assertNoDispatch()
    }

    @Test fun transportDeadlineWinsOverTheCoalescingWindow() {
        call.open()
        call.advanceWithPings(179_000)
        assertTrue("transport still waiting for its first offer", call.active())
        call.keepAlive()
        call.queueOffer()
        call.advance(1_500)
        assertTrue(call.awaitEnd())
        assertTrue(call.failed())
        call.advance(60_000)
        assertNoDispatch()
    }

    private fun assertNoDispatch() {
        assertTrue("no dashboard request preparation", call.setupRecords().isEmpty())
        assertTrue("no dashboard request", call.requests().isEmpty())
    }
}
