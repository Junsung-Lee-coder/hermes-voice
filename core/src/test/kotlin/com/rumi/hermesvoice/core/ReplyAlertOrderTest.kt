package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.notify.FinalReply
import com.rumi.hermesvoice.core.notify.FinalReplySource
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyAlertLedger
import com.rumi.hermesvoice.core.notify.ReplyAlertOrder
import com.rumi.hermesvoice.core.notify.ReplyAlertOrder.Post
import com.rumi.hermesvoice.core.notify.ReplyAlertPort
import com.rumi.hermesvoice.core.notify.ReplyAlertResult
import com.rumi.hermesvoice.core.notify.ReplyAlerts
import com.rumi.hermesvoice.core.notify.ReplyPreview
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One conversation has one alert slot on a device, filled both by history rows and by direct alerts: an older one never comes back over a newer one. */
class ReplyAlertOrderTest {
    private val store = InMemoryKeyValueStore()
    private var account: String? = "one"
    private var now = 1_000L
    private var order = open()
    private var allowed = true
    /** What the slot of each conversation shows. */
    private val slots = LinkedHashMap<String, String>()
    private val posted = ArrayList<String>()

    private fun open() = ReplyAlertOrder(store, clock = { now }) { account }
    private fun restart() { order = open() }
    private fun post(session: String, what: String): Boolean {
        if (allowed) { slots[session] = what; posted += what }
        return allowed
    }
    private fun direct(id: String, known: Long, session: String = "alpha", uid: String = "", text: String? = null) =
        order.direct(ReplyAlert(id, session), known, uid, text) { post(session, id) }
    private fun row(id: Long, session: String = "alpha") = order.row(session, id) { post(session, "row-$id") }
    private fun rows(vararg rows: Triple<Long, String, String>) = rows.map { ReplyAlertOrder.Row(it.first, it.second, it.third) }

    @Test fun aRefusedDirectAlertNeverReturnsOverANewerRow() {
        allowed = false
        assertEquals(Post.REFUSED, direct("notice", 5))
        allowed = true
        assertEquals(Post.SHOWN, row(6))
        restart()
        assertEquals(Post.PASSED, direct("notice", 6))
        assertEquals("row-6", slots["alpha"])
    }

    @Test fun aRefusedDirectAlertStillShowsAfterAnOlderRow() {
        allowed = false
        direct("notice", 5)
        allowed = true
        assertEquals(Post.SHOWN, row(5))
        assertEquals(Post.SHOWN, direct("notice", 5))
        assertEquals("notice", slots["alpha"])
    }

    @Test fun ofTwoRefusedDirectAlertsOnlyTheNewerMayFollow() {
        allowed = false
        direct("first", 5); direct("second", 5)
        allowed = true
        assertEquals(Post.SHOWN, direct("second", 5))
        restart()
        assertEquals(Post.PASSED, direct("first", 5))
        assertEquals(listOf("second"), posted)
    }

    @Test fun theOlderOfTwoRefusedDirectAlertsDoesNotSpendTheNewer() {
        allowed = false
        direct("first", 5); direct("second", 5)
        allowed = true
        assertEquals(Post.SHOWN, direct("first", 5))
        assertEquals(Post.SHOWN, direct("second", 5))
        assertEquals("second", slots["alpha"])
    }

    @Test fun aRowRefusedBeforeADirectAlertIsCoveredByItButANewRowIsNot() {
        allowed = false
        assertEquals(Post.REFUSED, row(6))
        allowed = true
        assertEquals(Post.SHOWN, direct("notice", 6))
        restart()
        assertEquals(Post.PASSED, row(6))
        assertEquals(Post.SHOWN, row(7))
        assertEquals(listOf("notice", "row-7"), posted)
    }

    @Test fun aRowRefusedAfterADirectAlertWasFirstTriedIsStillShown() {
        allowed = false
        direct("notice", 5); row(6)
        allowed = true
        assertEquals(Post.SHOWN, direct("notice", 5))
        assertEquals("the newer row was never covered by the older notice", Post.SHOWN, row(6))
        assertEquals("row-6", slots["alpha"])
    }

    @Test fun conversationsNeverShareAnOrder() {
        allowed = false
        direct("alpha-notice", 5); direct("beta-notice", 5, "beta")
        allowed = true
        row(9)
        assertEquals(Post.PASSED, direct("alpha-notice", 9))
        assertEquals(Post.SHOWN, direct("beta-notice", 5, "beta"))
        assertEquals(mapOf("alpha" to "row-9", "beta" to "beta-notice"), slots.toMap())
    }

    @Test fun anotherAccountStartsEmptyAndAnUnknownOneChangesNothing() {
        allowed = false
        direct("notice", 5)
        allowed = true
        row(6)
        account = null
        assertEquals(Post.PASSED, direct("notice", 5))
        account = "two"
        assertEquals(Post.SHOWN, direct("notice", 5))
    }

    @Test fun theAnswerShownDirectlyIsRecognisedByItsMessageId() {
        direct("turn#1", 5, uid = "m1", text = "Ready.")
        restart()
        assertNull("another message, although with the same words", order.ownRow("alpha", rows(Triple(6, "other", "Ready."))))
        assertEquals(7L, order.ownRow("alpha", rows(Triple(6, "other", "Ready."), Triple(7, "m1", "Ready."))))
        order.settled("alpha")
        assertNull(order.ownRow("alpha", rows(Triple(8, "m1", "Ready."))))
    }

    @Test fun withoutAMessageIdOnlyTheOldestNewRowWithTheSameWordsIsTheAnswer() {
        direct("turn#1", 5, text = " Ready. ")
        assertNull("a row known before it cannot be it", order.ownRow("alpha", rows(Triple(5, "a", "Ready."))))
        assertEquals(6L, order.ownRow("alpha", rows(Triple(8, "c", "Ready."), Triple(6, "b", "Ready."))))
        assertEquals("once found it stays that row", 6L, order.ownRow("alpha", rows(Triple(8, "c", "Ready."))))
    }

    @Test fun aLaterIdenticalAnswerIsNotTakenForTheOldOne() {
        direct("turn#1", 5, text = "Ready.")
        now += ReplyAlertOrder.OWN_ROW_MS
        assertNull(order.ownRow("alpha", rows(Triple(6, "", "Ready."))))
    }

    @Test fun aNoticeIsNeverTakenForAnAnswer() {
        direct("notice", 5)
        assertNull(order.ownRow("alpha", rows(Triple(6, "", ""), Triple(7, "m", "Ready."))))
    }

    @Test fun whatTheWatchAnnouncedIsNamedToItAndNotCountedAsShownHere() {
        order.handedOver(ReplyAlert("turn#1", "alpha"), 5, "m1", "Ready.")
        restart()
        assertNull(order.ownRow("alpha", rows(Triple(6, "m1", "Ready."))))
        assertNull(order.announcedAs("alpha", 6))
        assertEquals(6L, order.ownRow("alpha", rows(Triple(6, "m1", "Ready.")), watch = true))
        assertEquals("turn#1", order.announcedAs("alpha", 6))
        assertNull(order.announcedAs("alpha", 7))
    }

    @Test fun theRecordIsBoundedAndHoldsNoContent() {
        allowed = false
        repeat(ReplyAlertOrder.MAX_SESSIONS + 20) { s -> repeat(ReplyAlertOrder.MAX_ALERTS + 5) { direct("n$s-$it", 1, "session-$s") } }
        allowed = true
        direct("turn#1", 1, "session-1", uid = "message-id", text = "a private sentence")
        val raw = store.getString(ReplyAlertOrder.KEY)!!
        assertFalse("private sentence" in raw || "message-id" in raw)
        val saved = org.json.JSONObject(raw).getJSONArray("sessions")
        assertEquals(ReplyAlertOrder.MAX_SESSIONS, saved.length())
        for (i in 0 until saved.length()) assertTrue((saved.getJSONObject(i).optJSONArray("waiting")?.length() ?: 0) <= ReplyAlertOrder.MAX_ALERTS)
    }

    @Test fun anUnreadableRecordStartsEmptyAndARefusedWriteStillKeepsTheOrder() {
        store.putString(ReplyAlertOrder.KEY, "{broken")
        restart()
        assertEquals(Post.SHOWN, row(3))
        val full = object : KeyValueStore by InMemoryKeyValueStore() { override fun commitString(key: String, value: String) = error("full") }
        val kept = ReplyAlertOrder(full) { "one" }
        assertEquals(Post.REFUSED, kept.direct(ReplyAlert("notice", "alpha"), 5) { false })
        assertEquals(Post.SHOWN, kept.row("alpha", 6) { true })
        assertEquals(Post.PASSED, kept.direct(ReplyAlert("notice", "alpha"), 6) { true })
    }

    @Test fun removedConversationsAndSignOutForget() {
        allowed = false
        direct("alpha-notice", 5); direct("beta-notice", 5, "beta")
        allowed = true
        row(6); row(6, "beta")
        order.forget(listOf("alpha"))
        assertEquals(Post.SHOWN, direct("alpha-notice", 5))
        assertEquals(Post.PASSED, direct("beta-notice", 5, "beta"))
        order.clear(); restart()
        assertEquals(Post.SHOWN, direct("beta-notice", 5, "beta"))
    }

    // Through ReplyAlerts, the direct path of the Phone.

    private inner class Port(private val showing: () -> String? = { null }) : ReplyAlertPort {
        override fun show(alert: ReplyAlert) = post(alert.storedSessionId, alert.identity)
        override fun show(alert: ReplyAlert, preview: ReplyPreview?, quiet: Boolean) = show(alert)
        override fun isShowing(alert: ReplyAlert) = showing() == alert.identity
    }
    private fun alerts(port: ReplyAlertPort = Port(), known: Long = 5) =
        ReplyAlerts(ReplyAlertLedger(store), port, CoroutineScope(Dispatchers.Unconfined), everyFinal = true).also { it.order = order; it.knownRow = { known } }
    private fun reply(id: String, uid: String = "m1") = FinalReply(id, "alpha", VoiceOrigin.PHONE, false, false, FinalReplySource.OWN, text = "Ready.", messageUid = uid)

    @Test fun aRetriedDirectFinalStaysBehindTheRowThatPassedIt() = runBlocking {
        allowed = false
        assertEquals(ReplyAlertResult.NOT_SHOWN_HERE, alerts().dispatch(reply("turn#1")))
        allowed = true
        row(6)
        assertEquals(ReplyAlertResult.DUPLICATE, alerts(known = 6).dispatch(reply("turn#1")))
        assertEquals(listOf("row-6"), posted)
        assertTrue("it is taken care of for good", ReplyAlertLedger(store).isHandled("turn#1"))
    }

    /** The history sweep and a recovered turn run side by side after a restart: the row can be received, and announced, first. */
    @Test fun anAnswerWhoseRowWasReceivedFirstIsThatRow() = runBlocking {
        val received = ReceivedConversations(store) { "account" }
        assertTrue(received.ingest("alpha", listOf(HistoryMessage(6, "assistant", "Ready.", 100.0, messageUid = "m6", finishReason = "stop")), false, false))
        val rows = ArrayList<Long?>()
        val alerts = alerts(known = 6).also { it.rowOf = received::rowOf; it.canonicalFinal = { reply -> rows += reply.canonicalRowId; true } }
        fun final(id: String, uid: String, notice: String? = null, namespace: String? = "account") =
            FinalReply(id, "alpha", VoiceOrigin.PHONE, false, false, FinalReplySource.OWN, text = "Ready.", noticeTitle = notice, namespace = namespace, messageUid = uid)
        assertEquals(ReplyAlertResult.DURABLE_INTAKE, alerts.dispatch(final("turn#1", "m6")))
        assertEquals("the row keeps the answer's one alert", listOf<Long?>(6L), rows)
        assertTrue(posted.isEmpty())
        // The same words under another id, no id, no account and a notice are each their own alert.
        assertEquals(ReplyAlertResult.SHOWN_HERE, alerts.dispatch(final("turn#2", "m7")))
        assertEquals(ReplyAlertResult.SHOWN_HERE, alerts.dispatch(final("turn#3", "")))
        assertEquals(ReplyAlertResult.SHOWN_HERE, alerts.dispatch(final("turn#4", "m6", namespace = null)))
        assertEquals(ReplyAlertResult.SHOWN_HERE, alerts.dispatch(final("turn#5", "m6", notice = "Reply not received")))
        assertEquals("already announced directly", ReplyAlertResult.DUPLICATE, alerts.dispatch(final("turn#4", "m6")))
        assertEquals(1, rows.size)
        assertNull(received.rowOf("beta", "m6"))
    }

    @Test fun anAlertStillOnScreenAfterALostRecordDoesNotRingAgain() = runBlocking {
        assertEquals(ReplyAlertResult.SHOWN_HERE, alerts(Port { "turn#1" }).dispatch(reply("turn#1")))
        assertTrue(posted.isEmpty())
        assertEquals(6L, order.ownRow("alpha", rows(Triple(6, "m1", "Ready."))))
    }
}
