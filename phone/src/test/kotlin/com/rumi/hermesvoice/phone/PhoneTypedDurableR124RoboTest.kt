package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.chat.DispatchedSend
import com.rumi.hermesvoice.core.chat.PendingSend
import com.rumi.hermesvoice.core.sessions.OwnedSession
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * R124 (R121 F02/F03/F04/F14, Owner94): typed requests through the real PhoneViewModel send, TextSends and PhoneApp against the dashboard
 * contract double; synthetic data only.
 * - F02: a request with an attachment (with or without words) shown once is kept on this phone's private disk with its id, words, the
 *   attachment's name and state, and a fresh application object over the same files shows it again; a delivered one keeps its local copy
 *   while the conversation's own row could not be read and saved yet. Nothing is ever sent again on its own.
 * - F03: when the kept-request store refuses a write, the existing storage line says so; the request is not made "not sent" and is not
 *   sent again.
 * - F04: the tap that sends never waits on the message store on the main thread; no store file holds every kept unsent request.
 * - F14: the exact-request observer used by the auth tests ([exactSendOf]) does not report completion while the screen is still hearing
 *   the request's outcome.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneTypedDurableR124RoboTest : PhoneNavRoboBase() {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class R124Setup(message: String) : IllegalStateException(message)

    private val stores = ArrayList<ViewModelStore>()
    private val colds = ArrayList<PhoneApp>()
    private val latches = ArrayList<CountDownLatch>()

    @After fun r124Close() {
        latches.forEach { it.countDown() }
        fake.messagesHook = null
        fake.beforeResumeReply = null
        fake.readFault = null
        stores.forEach { it.clear() }
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R124Setup("not reached: $what")
    }

    /** A fresh application object over this app's files that is its own application context: what a new process builds. */
    private fun coldApp(): PhoneApp {
        storeWritten()
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(fresh) !== fresh) throw R124Setup("the cold application is not its own application context")
        fresh.onCreate()
        colds += fresh
        return fresh
    }

    private fun model(owner: PhoneApp): PhoneViewModel {
        val store = ViewModelStore(); stores += store
        return ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(owner))[PhoneViewModel::class.java]
    }

    private fun owned(id: String): OwnedSession = app.wiring().core.sessions.registry.find(id) ?: throw R124Setup("$id is not owned")

    private fun shown(alias: String): Pair<String, PhoneViewModel> {
        val id = titled("Typed $alias", alias)
        seed(id, 2, alias)
        val m = showWith(id); openSettled(m, id)
        return id to m
    }

    private fun holdReads(entered: AtomicInteger, which: (String) -> Boolean) {
        val release = CountDownLatch(1); latches += release
        fake.messagesHook = { stored, _, _ -> if (which(stored)) { entered.incrementAndGet(); check(release.await(30, TimeUnit.SECONDS)) }; 0 }
    }

    /** The cold app's model with [id] opened and its own newest read waiting at the server. */
    private fun restoredOpen(id: String, entered: AtomicInteger): Pair<PhoneApp, PhoneViewModel> {
        val next = coldApp()
        val restored = model(next)
        val before = entered.get()
        restored.open(owned(id))
        until("the cold app's own read waits for the server") { entered.get() > before }
        return next to restored
    }

    private fun prompts(text: String) = fake.rawPrompts.count { it.second.contains(text) }

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** A synthetic file through the composer's real picker path; returns the name the composer shows for it (the platform resolver's
     *  display name: Robolectric's resolver reports none for a file Uri, so the composer's own fallback name is what is shown and sent). */
    private fun attach(m: PhoneViewModel, name: String): String {
        val before = m.state.value.attachments.size
        val file = File(app.cacheDir, name).apply { writeText("r124 synthetic attachment body of $name") }
        m.addAttachment(Uri.fromFile(file))
        until("the composer holds $name") { m.state.value.attachments.size > before }
        return m.state.value.attachments.last().name
    }

    /** Positive presence only (polled until true): a file being replaced at this instant is simply read again on the next poll. */
    private fun holds(file: File, text: String) = runCatching {
        String(file.readBytes(), Charsets.ISO_8859_1).contains(String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1))
    }.getOrDefault(false)

    /** Every file of the ordinary message store except its shown-message bodies. */
    private fun keptStoreFiles(): List<File> = File(app.noBackupFilesDir, "messages_v1").walkTopDown()
        .filter { it.isFile && !it.path.contains(File.separator + "bodies" + File.separator) }.toList()

    @Test fun T01_aTextWithAnAttachmentShownOnceComesBackWithItAfterTheProcessAndIsNeverSentAgain() {
        val (id, m) = shown("r124-attached")
        fake.turnBehavior = { stored -> if (stored == id) "hold" else "start_first" }
        val attached = attach(m, "r124-note.txt")
        until("the conversation is ready to send") { !m.state.value.opening }
        // C138 (review137 F4): this conversation's own history is held at the server from before the send (the send itself reads none), so the
        // canonical row that carries the request cannot replace its provisional bubble before the bubble was seen shown. That replacement is
        // correct behaviour; observing the bubble after it was a race, not a lifecycle.
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        m.setDraft("r124 words with a file"); m.send()
        until("shown as its provisional bubble") { m.state.value.pendingSends.any { it.send.text == "r124 words with a file" } }
        // Its acceptance (Sent) usually follows at once; shown once is what is kept either way, so this wait is bounded and not required.
        await(30_000) { m.state.value.pendingSends.any { it.send.text == "r124 words with a file" && it.delivered } }
        val sent = m.state.value.pendingSends.firstOrNull { it.send.text == "r124 words with a file" }?.send ?: throw R124Setup("the request is no longer shown")
        settle()
        val (_, restored) = restoredOpen(id, entered)
        val kept = restored.state.value.pendingSends.firstOrNull { it.send.id == sent.id }
        assertTrue("the message is back with its id and words: ${restored.state.value.pendingSends.map { it.send.id }}",
            kept != null && kept.send.text == "r124 words with a file")
        assertEquals("and with its attachment", listOf(attached), kept!!.send.attachments.map { it.name })
        idle(1_000); settle()
        assertEquals("nothing is sent again on its own", 1, prompts("r124 words with a file"))
        fake.finishHeldTurn(id)
    }

    @Test fun T02_anAttachmentOnlySendShownOnceComesBackAfterTheProcess() {
        val (id, m) = shown("r124-only")
        fake.turnBehavior = { stored -> if (stored == id) "hold" else "start_first" }
        val attached = attach(m, "r124-only-picture.txt")
        until("the conversation is ready to send") { !m.state.value.opening }
        // C138 (review137 F4): this conversation's own history is held at the server from before the send (the send itself reads none), so the
        // canonical row that carries the request cannot replace its provisional bubble before the bubble was seen shown. That replacement is
        // correct behaviour; observing the bubble after it was a race, not a lifecycle.
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        m.send()
        val mine = { p: com.rumi.hermesvoice.core.chat.PendingSend -> p.send.text.isBlank() && p.send.attachments.any { it.name == attached } }
        until("shown as its provisional bubble") { m.state.value.pendingSends.any(mine) }
        // Its acceptance (Sent) usually follows at once; shown once is what is kept either way, so this wait is bounded and not required.
        await(30_000) { m.state.value.pendingSends.any { p -> p.delivered && mine(p) } }
        val sent = m.state.value.pendingSends.firstOrNull(mine)?.send ?: throw R124Setup("the request is no longer shown")
        settle()
        val (_, restored) = restoredOpen(id, entered)
        val kept = restored.state.value.pendingSends.firstOrNull { it.send.id == sent.id }
        assertTrue("the attachment-only message is back with its id: ${restored.state.value.pendingSends.map { it.send.id }}", kept != null)
        assertEquals(listOf(attached), kept!!.send.attachments.map { it.name })
        fake.finishHeldTurn(id)
    }

    @Test fun T03_aDeliveredMessageKeepsItsLocalCopyWhileTheConversationsOwnRowCouldNotBeReadAndSaved() {
        val (id, m) = shown("r124-handoff")
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("r124 handoff answer")) }
        val failing = AtomicBoolean(true)
        fake.readFault = { kind, _ -> if (kind == "messages" && failing.get()) MockResponse().setResponseCode(503) else null }
        m.setDraft("r124 delivered words"); m.send()
        until("the send was answered") { m.state.value.sendsInFlight == 0 && prompts("r124 delivered words") == 1 }
        val sentId = app.textSends.ids.get()
        idle(1_000); settle()
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        failing.set(false)
        val (_, restored) = restoredOpen(id, entered)
        assertTrue("the delivered message is still shown from this phone's disk: pending=${restored.state.value.pendingSends.map { it.send.text }} " +
            "history=${restored.state.value.history.map { it.text }}",
            restored.state.value.pendingSends.any { it.send.id == sentId && it.send.text == "r124 delivered words" } ||
                restored.state.value.history.any { it.role == "user" && it.text.contains("r124 delivered words") })
        idle(1_000); settle()
        assertEquals("nothing is sent again on its own", 1, prompts("r124 delivered words"))
    }

    @Test fun T04_aRefusedSaveIsSaidInTheExistingStorageLineAndTheMessageIsStillSentOnceWithoutRetry() {
        val dir = File(app.noBackupFilesDir, "messages_v1").apply { mkdirs() }
        // The kept-request store refuses: this build's (sends/) and the earlier build's (its sends.json temporary file).
        File(dir, "sends").apply { deleteRecursively(); writeText("not a directory") }
        File(dir, "sends.json.tmp").apply { delete(); mkdirs() }
        val (id, m) = shown("r124-full")
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("r124 answer despite the disk")) }
        m.setDraft("r124 words the disk refused"); m.send()
        until("the send was answered") { m.state.value.sendsInFlight == 0 && prompts("r124 words the disk refused") == 1 }
        assertTrue("the refused save is said in the existing storage line", await(20_000) { textShown("Couldn't save messages on this phone") })
        assertTrue("never a false not-sent", m.state.value.failedSends.none { it.send.text == "r124 words the disk refused" })
        idle(1_000); settle()
        assertEquals("sent exactly once: a storage failure is no reason to send again", 1, prompts("r124 words the disk refused"))
    }

    @Test fun T05_theTapThatSendsNeverWaitsOnTheMessageStoreOnTheMainThread() {
        val (id, m) = shown("r124-main")
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("r124 main answer")) }
        val holding = CountDownLatch(1); val released = CountDownLatch(1); latches += released
        val store = app.messageArchive
        val holder = Thread { synchronized(store) { holding.countDown(); released.await(3, TimeUnit.SECONDS) } }.apply { isDaemon = true; start() }
        if (!holding.await(5, TimeUnit.SECONDS)) throw R124Setup("the store was not held")
        val started = System.nanoTime()
        m.setDraft("r124 main thread words"); m.send()
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        released.countDown(); holder.join(5_000)
        assertTrue("the tap returned without waiting for the message store (it waited $waitedMs ms)", waitedMs < 1_000)
        assertTrue("and the message is sent", await(20_000) { prompts("r124 main thread words") == 1 })
    }

    @Test fun T06_noMessageStoreFileHoldsEveryUnsentRequestItKeeps() {
        val (id, _) = shown("r124-many")
        fake.turnBehavior = { stored -> if (stored == id) "not_owned" else "start_first" }
        val wiring = app.wiring(); val origin = app.asyncActionOrigin(wiring)
        val refusals = fake.notOwnedRefusals.size
        repeat(120) { i ->
            val rid = app.textSends.ids.incrementAndGet()
            app.textSends.start(wiring.core.chat, PendingSend(DispatchedSend(rid, id, "r124 unsent request number $i with words", emptyList()), 0L), origin)
        }
        until("every request ended definitely unsent", 90_000) { app.textSends.activeIds().isEmpty() && fake.notOwnedRefusals.size - refusals >= 120 }
        idle(1_000); settle()
        until("the last unsent request is kept") { keptStoreFiles().any { holds(it, "r124 unsent request number 119 with words") } }
        until("the first unsent request is kept") { keptStoreFiles().any { holds(it, "r124 unsent request number 0 with words") } }
        val largest = keptStoreFiles().maxOfOrNull { it.length() } ?: 0L
        assertTrue("no store file holds every kept request: the largest has $largest bytes for 120 requests", largest <= 8 * 1024)
    }

    @Test fun T07_theExactRequestObserverDoesNotReportCompletionWhileTheScreenIsStillHearingTheOutcome() {
        val (id, m) = shown("r124-observer")
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("r124 observed answer")) }
        val heard = CountDownLatch(1); val release = CountDownLatch(1); latches += release
        val field = TextSends::class.java.getDeclaredField("screen").also { it.isAccessible = true }
        val original = field.get(app.textSends) as? TextSends.Screen ?: throw R124Setup("no screen observes the sends")
        field.set(app.textSends, object : TextSends.Screen {
            override fun accepted(send: DispatchedSend, origin: PhoneApp.AsyncActionOrigin) = original.accepted(send, origin)
            override fun finished(send: DispatchedSend, result: ChatSendResult, origin: PhoneApp.AsyncActionOrigin) {
                heard.countDown()
                release.await(20, TimeUnit.SECONDS)
                original.finished(send, result, origin)
            }
        })
        val job = exactSendOf(app, m, "r124 observed words")
        if (!heard.await(20, TimeUnit.SECONDS)) throw R124Setup("the outcome never reached the screen")
        Thread.sleep(500)
        val early = job.isCompleted
        release.countDown()
        until("the observed send completes") { job.isCompleted }
        assertFalse("the observer did not report completion while the screen was still hearing the outcome", early)
        assertFalse("and it completed normally, not by timing out", job.isCancelled)
    }
}
