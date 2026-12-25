package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.notify.PostedReplyAlert
import com.rumi.hermesvoice.core.notify.PostedReplyAlert.Companion.sessionTag
import com.rumi.hermesvoice.core.notify.ReplyAlert
import org.junit.Assert.*
import org.junit.Test

class PostedReplyAlertTest {
    private val first = ReplyAlert("turn-1#final", "Aa")
    private val next = ReplyAlert("turn-2#final", "Aa")
    private val other = ReplyAlert("turn-3#final", "BB")
    private val tag = sessionTag(first.storedSessionId)

    @Test fun sessionTagsAreStableDistinctAndOutsideTheLegacyAlphabet() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertEquals(tag, sessionTag(next.storedSessionId))
        assertNotEquals(tag, sessionTag(other.storedSessionId))
        for (session in listOf("Aa", "BB", "a", "A.1:_-", "x".repeat(128))) {
            assertFalse(ReplyAlert.isValidIdentity(sessionTag(session)))
        }
    }

    @Test fun onlyTheCurrentAnswerCanRevokeTheSessionNotification() {
        val active = PostedReplyAlert(tag, "Aa", next.identity)
        assertFalse(active.isLegacy)
        assertTrue(active.shows(next))
        assertFalse(active.shows(first))
        assertFalse(active.shows(next.copy(storedSessionId = "BB")))
        assertFalse(PostedReplyAlert(tag, "Aa", null).shows(next))
        assertFalse(PostedReplyAlert(tag, "BB", next.identity).shows(next))
        assertTrue(active.belongsTo("Aa") { error("unexpected probe") })
        assertFalse(active.belongsTo("BB") { true })
        assertFalse(PostedReplyAlert(tag, null, null).belongsTo("Aa") { true })
    }

    @Test fun legacyTagsWithSessionExtrasUseOnlyThatExtra() {
        val active = PostedReplyAlert(first.identity, "Aa", null)
        assertTrue(active.isLegacy)
        assertTrue(active.belongsTo("Aa") { error("unexpected probe") })
        assertFalse(active.belongsTo("BB") { true })
        assertTrue(active.shows(first))
        assertFalse(active.shows(next))
        assertFalse(active.shows(first.copy(storedSessionId = "BB")))
        for (invalid in listOf(null, "", "not a session")) {
            val malformed = PostedReplyAlert(first.identity, invalid, null, hasSessionExtra = true)
            assertFalse(malformed.belongsTo("Aa") { error("unexpected probe") })
            assertFalse(malformed.shows(first))
        }
    }

    @Test fun onlyAnExactIntentMatchAssociatesAnOlderAlertWithAConversation() {
        val active = PostedReplyAlert(first.identity, null, null)
        assertTrue(active.belongsTo("Aa") { it == first })
        assertFalse(active.belongsTo("BB") { it == first })
        assertFalse(active.belongsTo("Aa") { false })
        assertFalse(active.belongsTo("invalid session") { error("unexpected probe") })
        assertTrue(active.shows(first))
        assertFalse(active.shows(next))
    }

    @Test fun foreignAndProactiveTagsNeverMatchEvenWithReplyExtras() {
        for (foreign in listOf(null, "", "invalid tag", "x".repeat(161), "row#proactive", sessionTag("BB"))) {
            val active = PostedReplyAlert(foreign, "Aa", first.identity)
            assertFalse(active.isLegacy)
            assertFalse(active.belongsTo("Aa") { true })
            assertFalse(active.shows(first))
        }
        assertFalse(PostedReplyAlert("row#proactive", null, null).shows(ReplyAlert("row#proactive", "Aa")))
    }
}
