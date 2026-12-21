package com.rumi.hermesvoice.phone

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.SendDelivery
import com.rumi.hermesvoice.core.attachments.AttachmentRefs
import com.rumi.hermesvoice.core.chat.DispatchedSend
import com.rumi.hermesvoice.core.chat.PendingSend
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.net.HistoryMessage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/**
 * C138 (review137 F5, F6): the real PhoneViewModel, TextSends, RecentBodies and PhoneApp against the dashboard contract double; synthetic
 * data only. Each repair has a positive case, a refusal and a regression control.
 * - F5: the viewed attachment bytes kept in memory leave with the sign-in (sign-out) and with a removed conversation; another conversation's
 *   entry stays; the Live record on disk is not touched by it.
 * - F6: a request Hermes accepted whose turn then failed leaves this phone's disk once the conversation's own row carrying it is durably kept
 *   here, so a new process shows that row and no second, provisional bubble; without such a row it stays; while in flight it stays.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class NarrowRepairsC138RoboTest : PhoneRoboBase() {
    class C138Setup(message: String) : IllegalStateException(message)

    private val stores = ArrayList<ViewModelStore>()
    @Before fun setup() = baseSetUp()
    @After fun cleanup() {
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        try { stores.forEach { it.clear() }; closeFixture130(app) { pump() } } finally { baseTearDown() }
    }
    private fun until(why: String, ms: Long = 15_000, done: () -> Boolean) { if (!await(ms, done)) throw C138Setup(why) }
    private fun disk() = MessageArchive(File(app.noBackupFilesDir, "messages_v1"))
    /** How many attachment entries the viewer's memory holds (its own map; read only). */
    private fun cached(): Int = ViewedAttachmentCache::class.java.getDeclaredField("entries").also { it.isAccessible = true }.get(app.viewedAttachments).let { it as Map<*, *> }.size
    private fun model(): PhoneViewModel = ViewModelStore().also { stores += it }.let { ViewModelProvider(it, ViewModelProvider.AndroidViewModelFactory(app))[PhoneViewModel::class.java] }

    /** One attachment of [target] opened in the real viewer (read whole, so kept in memory). */
    private fun viewed(alias: String): Pair<String, PhoneViewModel> {
        val target = conversation(alias); val path = "/synthetic/$alias.txt"
        fake.storedFiles[path] = "text/plain" to ("c138 attachment of $alias|" + "a".repeat(4096)).toByteArray()
        fake.injectRow(target, "assistant", "@file:$path")
        val m = model()
        m.open(app.wiring().core.sessions.registry.find(target) ?: throw C138Setup("$target not owned"))
        until("the attachment row is shown") { m.state.value.history.any { it.text.contains(path) } && !m.state.value.opening }
        val ref = AttachmentRefs.extract(m.state.value.history.first { it.text.contains(path) }.text).single()
        val before = cached()
        m.openAttachment(ref)
        until("the viewer received the file") { m.state.value.viewer?.phase == ViewerPhase.READY }
        m.closeViewer(); settle()
        if (cached() != before + 1) throw C138Setup("the received file was not kept in memory (before=$before after=${cached()})")
        return target to m
    }

    @Test fun V01_signOutEmptiesTheViewedAttachmentMemoryAndLeavesTheLiveRecord() {
        val (_, m) = viewed("c138-view")
        val ns = app.bodyScope() ?: throw C138Setup("not signed in")
        val call = app.liveTranscript.begin(ns); call.record(LiveTranscriptFragment(true, "c138 live words", 0L, 10L)); call.finish()
        runBlocking { app.liveTranscript.flush() }
        val liveRoot = File(app.noBackupFilesDir, "live_transcripts_v1")
        val live = liveRoot.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() }
        if (live.values.none { String(it.toByteArray()).contains("c138 live words") }) throw C138Setup("the Live record was not saved")
        m.signOut(); settle()
        assertEquals("signing out leaves no viewed attachment bytes in memory", 0, cached())
        assertEquals("the Live record on disk is untouched by it", live, liveRoot.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() })
    }

    @Test fun V02_aRemovedConversationsEntryLeavesAndAnotherConversationsEntryStays() {
        val (a, _) = viewed("c138-gone")
        val (b, _) = viewed("c138-kept")
        if (cached() != 2) throw C138Setup("two entries expected, ${cached()}")
        app.finalRecovery.remove(setOf(a)); settle()
        assertEquals("only the other conversation's entry stays", 1, cached())
        val keys = ViewedAttachmentCache::class.java.getDeclaredField("entries").also { it.isAccessible = true }.get(app.viewedAttachments).let { it as Map<*, *> }.keys
        assertTrue("it is the kept conversation's", keys.all { (it as String).split("\u0000")[1] == b })
    }

    @Test fun V03_deleteChatMessagesStillEmptiesIt_regression() {
        viewed("c138-delete")
        assertTrue(runBlocking { app.deleteChatMessages() })
        assertEquals(0, cached())
    }

    /** An accepted typed request whose turn then fails (the gateway's own failure event), with no history read before the failure. */
    private fun failedAccepted(alias: String, words: String): Pair<String, Long> {
        val target = conversation(alias); val wiring = app.wiring(); val origin = app.asyncActionOrigin(wiring)
        val id = app.textSends.ids.incrementAndGet()
        val result = AtomicReference<ChatSendResult?>()
        val screen = object : TextSends.Screen {
            override fun accepted(send: DispatchedSend, origin: PhoneApp.AsyncActionOrigin) = Unit
            override fun finished(send: DispatchedSend, value: ChatSendResult, origin: PhoneApp.AsyncActionOrigin) { result.set(value) }
        }
        app.textSends.attach(screen) { app.asyncActionCurrent(it) }
        fake.turnBehavior = { if (it == target) "hold" else "start_first" }
        fake.scripts[target] = { listOf("error" to JSONObject().put("message", "synthetic agent failure")) }
        fake.messagesHook = { s, _, _ -> if (s == target) 503 else 0 }; fake.reconciliationMessagesHook = fake.messagesHook
        app.textSends.start(wiring.core.chat, PendingSend(DispatchedSend(id, target, words, emptyList()), 0), origin)
        until("accepted and held") { fake.heldTurns.containsKey(target) && disk().keptSends().any { it.id == id && it.state == MessageArchive.ACCEPTED } }
        fake.finishHeldTurnWithoutCommit(target)
        until("its own completion") { app.textSends.completion(id)?.isCompleted == true && result.get() != null }
        if ((result.get() as? ChatSendResult.Failed)?.delivery != SendDelivery.ACCEPTED) throw C138Setup("not an accepted failure: ${result.get()}")
        if (disk().keptSends().none { it.id == id && it.state == MessageArchive.ACCEPTED && it.text == words }) throw C138Setup("the accepted failure is not kept")
        app.textSends.detach(screen)
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        return target to id
    }
    private fun userRow(target: String): HistoryMessage {
        val row = fake.rows.getValue(target).messages.last { it.optString("role") == "user" }
        return HistoryMessage(row.getLong("id"), "user", row.optString("content"), row.optDouble("timestamp", 1.0))
    }
    private fun restoredIds(): Set<Long> {
        val screen = object : TextSends.Screen {
            override fun accepted(send: DispatchedSend, origin: PhoneApp.AsyncActionOrigin) = Unit
            override fun finished(send: DispatchedSend, value: ChatSendResult, origin: PhoneApp.AsyncActionOrigin) = Unit
        }
        val cold = TextSends(app.appScope, app)
        return cold.attach(screen) { app.asyncActionCurrent(it) }.let { s -> (s.kept + s.active).map { it.send.id }.toSet() + s.failed.map { it.send.id } }.also { cold.detach(screen) }
    }

    @Test fun A01_aFailedAcceptedRequestLeavesOnceItsOwnRowIsDurableAndANewProcessShowsNoSecondBubble() {
        val words = "c138 accepted words whose turn then failed"
        val (target, id) = failedAccepted("c138-accepted", words)
        val stable = app.sessionListScope() ?: throw C138Setup("stable scope missing")
        val row = userRow(target)
        if (!row.text.contains(words)) throw C138Setup("the server row does not carry the words")
        // The conversation's own row is kept on this phone's disk through the product's own durable path (its handoff follows that write).
        app.recentBodies.rememberRow(target, row)
        until("the canonical row is durable") { disk().window(stable, target, Long.MAX_VALUE, 50)?.messages?.any { it.rowId == row.rowId && it.text.contains(words) } == true }
        assertTrue("the kept copy leaves once the same row is durable", await(10_000) { disk().keptSends().none { it.id == id } })
        assertFalse("a new process shows no second, provisional copy", id in restoredIds())
        assertTrue("the words stay on this phone in the conversation's own row", disk().window(stable, target, Long.MAX_VALUE, 50)!!.messages.any { it.text.contains(words) })
        assertEquals("nothing is sent again", 1, fake.rawPrompts.count { it.first == target })
    }

    @Test fun A02_withoutADurableRowCarryingItTheFailedAcceptedRequestStays_refusal() {
        val words = "c138 accepted words with no row of their own"
        val (target, id) = failedAccepted("c138-norow", words)
        val stable = app.sessionListScope() ?: throw C138Setup("stable scope missing")
        val other = HistoryMessage(userRow(target).rowId + 1000, "user", "c138 some other request", 2.0)
        app.recentBodies.rememberRow(target, other)
        until("the unrelated row is durable") { disk().window(stable, target, Long.MAX_VALUE, 50)?.messages?.any { it.rowId == other.rowId } == true }
        settle(); Thread.sleep(500); settle()
        assertTrue("its only local copy stays", disk().keptSends().any { it.id == id && it.text == words })
        assertTrue("and a new process shows it (never lost, never offered for Retry)", id in restoredIds())
    }

    @Test fun A03_anAcceptedRequestStillInFlightKeepsItsRecordWhenItsRowIsKept_regression() {
        val target = conversation("c138-inflight"); val wiring = app.wiring(); val origin = app.asyncActionOrigin(wiring)
        val words = "c138 words of a request still in flight"
        val id = app.textSends.ids.incrementAndGet()
        fake.turnBehavior = { if (it == target) "hold" else "start_first" }
        fake.scripts[target] = { listOf(com.rumi.hermesvoice.core.FakeHermesDashboard.complete("c138 in-flight answer")) }
        fake.messagesHook = { s, _, _ -> if (s == target) 503 else 0 }; fake.reconciliationMessagesHook = fake.messagesHook
        app.textSends.start(wiring.core.chat, PendingSend(DispatchedSend(id, target, words, emptyList()), 0), origin)
        until("accepted and held") { fake.heldTurns.containsKey(target) && disk().keptSends().any { it.id == id && it.state == MessageArchive.ACCEPTED } }
        val stable = app.sessionListScope() ?: throw C138Setup("stable scope missing")
        val row = userRow(target)
        app.recentBodies.rememberRow(target, row)
        until("the canonical row is durable") { disk().window(stable, target, Long.MAX_VALUE, 50)?.messages?.any { it.rowId == row.rowId } == true }
        settle(); Thread.sleep(500); settle()
        assertTrue("a request still waiting for its answer keeps its record", disk().keptSends().any { it.id == id })
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        fake.finishHeldTurn(target)
        assertTrue("answered, with its row already kept, it leaves", await(15_000) { disk().keptSends().none { it.id == id } })
    }
}
