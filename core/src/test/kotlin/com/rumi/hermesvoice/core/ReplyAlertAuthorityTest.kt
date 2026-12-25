package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.notify.*
import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.voice.PlaybackSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The account can change while an alert waits for the visible conversation's refresh. Its preview must not follow the user out. */
class ReplyAlertAuthorityTest {
    private val posted = mutableListOf<String>()
    private val dismissed = mutableListOf<String>()
    private val cancelled = mutableListOf<ReplyAlert>()
    private var whilePosting: () -> Unit = {}
    private val surface = object : ReplyAlertPort {
        override fun show(alert: ReplyAlert): Boolean { posted += alert.identity; whilePosting(); return true }
        override fun dismissConversation(storedSessionId: String): Int { dismissed += storedSessionId; return 1 }
        override fun cancel(alert: ReplyAlert): Int { cancelled += alert; return 1 }
    }
    private var namespace: String? = "account-a"
    private var generation = 1L
    private val presence = ConversationPresence()
    private val ledger = ReplyAlertLedger(InMemoryKeyValueStore())
    private fun alertsFor(everyFinal: Boolean) = ReplyAlerts(ledger, surface, CoroutineScope(Dispatchers.Unconfined), presence, everyFinal).also {
        it.currentNamespace = { namespace }
        it.currentGeneration = { generation }
    }
    private val alerts = alertsFor(everyFinal = true)
    private fun reply() = FinalReply("turn-1#final", "s1", VoiceOrigin.PHONE, heard = false, cancelled = false, FinalReplySource.OWN,
        text = "private answer", namespace = "account-a", sourceGeneration = 1L)

    private fun duringRefresh(alerts: ReplyAlerts = this.alerts, shows: Boolean = false, change: () -> Unit): ReplyAlertResult = runBlocking {
        val refresh = CompletableDeferred<Boolean>()
        alerts.confirmDisplay = { refresh.await() }
        presence.setForeground(true); presence.setShown("s1")
        val attempt = async(Dispatchers.Unconfined) { alerts.dispatch(reply()) }
        assertFalse("waiting for the refresh", attempt.isCompleted)
        change()
        refresh.complete(shows)
        attempt.await()
    }

    @Test
    fun `signing out during the refresh posts nothing and spends nothing`() {
        assertEquals(ReplyAlertResult.NOT_SHOWN_HERE, duringRefresh { namespace = null; generation++ })
        assertEquals(emptyList<String>(), posted)
        assertFalse(ledger.isHandled("turn-1#final"))
        namespace = "account-a"
        assertEquals("the same account in a new generation does not take it either", ReplyAlertResult.NOT_SHOWN_HERE, runBlocking { alerts.dispatch(reply()) })
    }

    @Test
    fun `an unchanged account still gets its alert`() {
        assertEquals(ReplyAlertResult.SHOWN_HERE, duringRefresh { })
        assertEquals(listOf("turn-1#final"), posted)
        assertTrue(ledger.isHandled("turn-1#final"))
        assertEquals(emptyList<String>(), dismissed)
        assertEquals(emptyList<ReplyAlert>(), cancelled)
    }

    @Test
    fun `an account that changes while the system posts takes back exactly that alert`() {
        whilePosting = { generation++ }
        assertEquals(ReplyAlertResult.NOT_SHOWN_HERE, runBlocking { alerts.dispatch(reply()) })
        assertEquals(listOf(ReplyAlert("turn-1#final", "s1")), cancelled)
        assertEquals("the conversation's other alerts are not this attempt's to clear", emptyList<String>(), dismissed)
        assertFalse(ledger.isHandled("turn-1#final"))
    }

    @Test
    fun `a screen that shows the answer to an ended sign-in does not spend its identity`() {
        val phoneAlerts = alertsFor(everyFinal = false)
        assertEquals(ReplyAlertResult.NOT_SHOWN_HERE, duringRefresh(phoneAlerts, shows = true) { generation++ })
        assertEquals(emptyList<String>(), posted)
        assertFalse(ledger.isHandled("turn-1#final"))
        generation = 1L
        assertEquals("the same sign-in is still suppressed on screen", ReplyAlertResult.SUPPRESSED_VISIBLE, duringRefresh(phoneAlerts, shows = true) { })
        assertTrue(ledger.isHandled("turn-1#final"))
    }

    @Test
    fun `a Watch attempt that fails after sign-out does not fall back to this device`() {
        val sink = object : PlaybackSink {
            override suspend fun play(audio: SpokenAudio, cue: PlaybackCue) = fail("an alert plays nothing")
            override suspend fun deliverReplyAlert(alert: ReplyAlert): Boolean { generation++; return false }
        }
        val toWatch = FinalReply("turn-1#final", "s1", VoiceOrigin.WATCH, heard = false, cancelled = false, FinalReplySource.OWN,
            sink = sink, text = "private answer", namespace = "account-a", sourceGeneration = 1L)
        assertEquals(ReplyAlertResult.NOT_SHOWN_HERE, runBlocking { alerts.dispatch(toWatch) })
        assertEquals(emptyList<String>(), posted)
        assertFalse(ledger.isHandled("turn-1#final"))
    }
}
