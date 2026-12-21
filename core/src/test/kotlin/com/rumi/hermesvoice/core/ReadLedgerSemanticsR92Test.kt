package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R92 semantics a cheaper read path must keep at the receive/read ledger itself: a display that changes nothing is still a success
 * (callers read false as "not saved") and writes nothing; a read the store refuses is neither published nor lost, and a later display
 * saves it; a transaction frozen to one sign-in writes nothing once the sign-in changed. In-memory stores and synthetic rows only.
 */
class ReadLedgerSemanticsR92Test {
    private val ns = "ns-r92-ledger"

    private fun finals(vararg ids: Long): List<HistoryMessage> =
        ids.map { HistoryMessage(it, "assistant", "answer $it", 1_700_000_000.0 + it, messageUid = "uid-$it", finishReason = "stop") }

    @Test fun L01_aRepeatedDisplayOfRowsAlreadyReadIsStillASuccessAndWritesNothing() {
        val store = FailingKeyValueStore()
        val ledger = ReceivedConversations(store) { ns }
        val rows = finals(1, 2, 3)
        assertTrue(ledger.ingest("r92-a", rows, baseline = false, watch = false))
        assertTrue(ledger.unread("r92-a"))
        assertTrue(ledger.displayed("r92-a", rows))
        assertFalse(ledger.unread("r92-a"))
        val attempts = store.commitAttempts
        val persisted = store.persisted(ReceivedConversations.KEY)
        for (n in 1..5) assertTrue("a display of rows already read still succeeds", ledger.displayed("r92-a", rows.take(1 + n % 3)))
        assertTrue("a conversation the ledger does not track is not a failure", ledger.displayed("r92-untracked", rows))
        assertEquals("no disk commit for a display that changes nothing", attempts, store.commitAttempts)
        assertEquals(persisted, store.persisted(ReceivedConversations.KEY))
        assertFalse(ledger.unread("r92-a"))
    }

    @Test fun L02_aReadTheStoreRefusesIsNeitherPublishedNorLostAndALaterDisplaySavesIt() {
        val store = FailingKeyValueStore()
        val ledger = ReceivedConversations(store) { ns }
        val rows = finals(1, 2)
        assertTrue(ledger.ingest("r92-b", rows, baseline = false, watch = false))
        store.failing = true
        assertFalse("a refused write is reported as not saved", ledger.displayed("r92-b", rows))
        assertTrue("the unsaved read is not published", ledger.unread("r92-b"))
        assertTrue("nor kept for a restarted process", ReceivedConversations(store) { ns }.unread("r92-b"))
        store.failing = false
        assertTrue(ledger.displayed("r92-b", rows))
        assertFalse(ledger.unread("r92-b"))
        assertFalse(ReceivedConversations(store) { ns }.unread("r92-b"))
    }

    @Test fun L03_aTransactionFrozenToAnEarlierSignInWritesNothingForTheNextOne() {
        val store = FailingKeyValueStore()
        var current: String? = ns
        val ledger = ReceivedConversations(store) { current }
        val rows = finals(1)
        assertTrue(ledger.ingest("r92-c", rows, baseline = false, watch = false))
        val persisted = store.persisted(ReceivedConversations.KEY)
        current = "ns-r92-other"
        assertNull(ledger.scoped(ns) { displayed("r92-c", rows) })
        current = ns
        assertNull(ledger.scoped(ns) { current = null; displayed("r92-c", rows) })
        current = ns
        assertEquals(persisted, store.persisted(ReceivedConversations.KEY))
        assertTrue(ledger.unread("r92-c"))
    }
}
