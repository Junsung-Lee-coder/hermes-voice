package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.R8WireFaults
import com.rumi.hermesvoice.core.auth.HermesBearerSession
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedSession
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
 * R102 (Owner102 TextSends): an ordinary typed message shown once as a provisional bubble or failed row is kept on this phone's private
 * disk with its id, words and state, and a fresh application object over the same files (a new process) shows it again: an accepted one
 * as Sent, one that died before any answer or ended uncertain as not confirmed, a definitely unsent one with its Retry. Nothing is ever
 * sent, created or started again on its own; the counter that issues request ids does not reuse a kept id; another account never sees
 * them and an explicit sign-out still ends their Retry; deleting chat messages removes their words but keeps Live data.
 * The real PhoneViewModel send/retry, TextSends, PhoneApp and Settings against the dashboard contract double; synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneProvisionalSendsR102RoboTest : PhoneNavRoboBase() {
    class R102Setup(message: String) : IllegalStateException(message)

    private val stores = ArrayList<ViewModelStore>()
    private val colds = ArrayList<PhoneApp>()
    private val latches = ArrayList<CountDownLatch>()

    @After fun r102Close() {
        latches.forEach { it.countDown() }
        fake.messagesHook = null
        fake.beforeResumeReply = null
        fake.submitReplyFault = null
        stores.forEach { it.clear() }
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R102Setup("not reached: $what")
    }

    /** A fresh application object over this app's files that is its own application context (R29's construction): what a new process
     *  builds, so a screen model made from it ([PhoneApp.from]) uses only it and what it reads from disk, never the first object's memory. */
    private fun coldApp(): PhoneApp {
        storeWritten()
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(fresh) !== fresh) throw R102Setup("the cold application is not its own application context")
        fresh.onCreate()
        colds += fresh
        return fresh
    }

    private fun model(owner: PhoneApp): PhoneViewModel {
        val store = ViewModelStore(); stores += store
        return ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(owner))[PhoneViewModel::class.java]
    }

    private fun owned(id: String): OwnedSession = app.wiring().core.sessions.registry.find(id) ?: throw R102Setup("$id is not owned")

    /** A conversation shown on screen, then its UI history reads held from now on (the cold app's included). */
    private fun shown(alias: String): Pair<String, PhoneViewModel> {
        val id = titled("Provisional $alias", alias)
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
    private fun creates() = fake.rpcLog.toList().count { it.optString("method") == "session.create" && !it.getJSONObject("params").getBoolean("hidden") }

    @Test fun P01_anAcceptedMessageShownOnceComesBackAfterTheProcessWithItsIdAndStateAndIsNeverSentAgain() {
        val (id, m) = shown("r102-accepted")
        fake.turnBehavior = { stored -> if (stored == id) "hold" else "start_first" }
        val entered = AtomicInteger()
        holdReads(entered) { stored -> stored == id && prompts("r102 accepted words") > 0 }
        m.setDraft("r102 accepted words"); m.send()
        until("accepted and shown as Sent while its history reload waits") {
            m.state.value.pendingSends.any { it.send.text == "r102 accepted words" && it.delivered } && entered.get() > 0
        }
        val sent = m.state.value.pendingSends.single { it.send.text == "r102 accepted words" }.send
        settle()
        val (next, restored) = restoredOpen(id, entered)
        val kept = restored.state.value.pendingSends.firstOrNull { it.send.id == sent.id }
        assertTrue("the accepted message is back with its own id and words: ${restored.state.value.pendingSends.map { it.send.id }}",
            kept != null && kept.send.text == "r102 accepted words")
        assertTrue("it is still shown as Sent", kept!!.delivered)
        assertTrue("the new process's request ids do not reuse a kept id", next.textSends.ids.get() >= sent.id)
        idle(1_000); settle()
        assertEquals("nothing is sent again on its own", 1, prompts("r102 accepted words"))
        fake.finishHeldTurn(id)
    }

    @Test fun P02_aMessageWhoseProcessEndedBeforeAnyAnswerComesBackAsNotConfirmedAndIsNeverSentAgain() {
        val (id, m) = shown("r102-pending")
        val reached = CountDownLatch(1); val release = CountDownLatch(1); latches += release
        fake.beforeResumeReply = { result -> if (result.optString("stored_session_id") == id) { reached.countDown(); release.await(30, TimeUnit.SECONDS) } }
        m.setDraft("r102 words in flight"); m.send()
        until("the send waits before Hermes could accept it") { reached.count == 0L && m.state.value.pendingSends.any { it.send.text == "r102 words in flight" && !it.delivered } }
        val sent = m.state.value.pendingSends.single { it.send.text == "r102 words in flight" }.send
        settle()
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        val (_, restored) = restoredOpen(id, entered)
        val kept = restored.state.value.pendingSends.firstOrNull { it.send.id == sent.id }
        assertTrue("the message is back with its id and words: ${restored.state.value.pendingSends.map { it.send.id }}", kept != null && kept.send.text == "r102 words in flight")
        assertFalse("it is not shown as Sent", kept!!.delivered)
        assertTrue("it says it is not confirmed and will not be sent again: ${restored.state.value.failure}",
            restored.state.value.failure.orEmpty().contains("won't be sent again"))
        assertTrue("no Retry is offered for it", restored.state.value.failedSends.none { it.send.id == sent.id })
        fake.beforeResumeReply = null
        release.countDown()
        idle(1_000); settle()
        assertTrue("the restored copy never submitted anything", prompts("r102 words in flight") <= 1)
    }

    @Test fun P03_anUncertainMessageComesBackAsNotConfirmedWithoutRetryAndIsNeverSentAgain() {
        val (id, m) = shown("r102-uncertain")
        fake.turnBehavior = { stored -> if (stored == id) "async_hold" else "start_first" }
        fake.submitReplyFault = { frame -> R8WireFaults.mutate(frame, "rpcGeneric") }
        m.setDraft("r102 uncertain words"); m.send()
        val sentId = app.textSends.ids.get()
        until("the send ends uncertain") { m.state.value.sendsInFlight == 0 && m.state.value.status.startsWith("Acceptance uncertain") }
        fake.submitReplyFault = null
        settle()
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        val (_, restored) = restoredOpen(id, entered)
        val kept = restored.state.value.pendingSends.firstOrNull { it.send.id == sentId }
        assertTrue("the uncertain message is back with its id and words", kept != null && kept.send.text == "r102 uncertain words")
        assertFalse("never shown as Sent", kept!!.delivered)
        assertTrue("never offered for Retry", restored.state.value.failedSends.none { it.send.id == sentId })
        assertTrue(restored.state.value.failure.orEmpty().contains("won't be sent again"))
        idle(1_000); settle()
        assertEquals("sent once, never again", 1, prompts("r102 uncertain words"))
    }

    @Test fun P04_aDefinitelyUnsentMessageKeepsItsWordsAndUserRetryAfterTheProcessAndSendsOnce() {
        val (id, m) = shown("r102-notsent")
        fake.turnBehavior = { stored -> if (stored == id) "not_owned" else "start_first" }
        m.setDraft("r102 unsent words"); m.send()
        until("the send is definitely not sent") { m.state.value.failedSends.any { it.send.text == "r102 unsent words" } && m.state.value.sendsInFlight == 0 }
        val sent = m.state.value.failedSends.single { it.send.text == "r102 unsent words" }.send
        settle()
        val entered = AtomicInteger(); holdReads(entered) { stored -> stored == id && prompts("r102 unsent words") == 0 }
        val (_, restored) = restoredOpen(id, entered)
        assertTrue("the unsent message is back with its id, words and Retry: ${restored.state.value.failedSends.map { it.send.id }}",
            restored.state.value.failedSends.any { it.send.id == sent.id && it.send.text == "r102 unsent words" })
        idle(1_000); settle()
        assertEquals("nothing sent on its own", 0, prompts("r102 unsent words"))
        fake.turnBehavior = { "start_first" }
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("answer after retry")) }
        restored.retryFailedSend(sent.id); restored.retryFailedSend(sent.id)
        assertTrue("the user's Retry sends it exactly once", await(20_000) { prompts("r102 unsent words") == 1 && restored.state.value.sendsInFlight == 0 })
        idle(1_000); settle()
        assertEquals(1, prompts("r102 unsent words"))
    }

    @Test fun P05_anotherAccountNeverSeesKeptMessagesTheSameAccountSeesThemAndASignOutStillEndsTheirRetry() {
        val (id, m) = shown("r102-accounts")
        val session = owned(id)
        fake.turnBehavior = { stored -> if (stored == id) "not_owned" else "start_first" }
        m.setDraft("r102 account words"); m.send()
        until("the send is definitely not sent") { m.state.value.failedSends.any { it.send.text == "r102 account words" } && m.state.value.sendsInFlight == 0 }
        val sent = m.state.value.failedSends.single { it.send.text == "r102 account words" }.send
        settle()
        m.signOut(); settle()
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "r102-other-account"))
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        val other = model(coldApp())
        val first = entered.get()
        other.open(session)
        until("the other account's read waits") { entered.get() > first }
        assertTrue("another account never sees them", other.state.value.failedSends.none { it.send.id == sent.id } && other.state.value.pendingSends.none { it.send.id == sent.id })
        app.tokens.clear()
        app.tokens.save(HermesBearerSession(fake.accessToken, fake.refreshToken, null, "basic", "jun"))
        val again = model(coldApp())
        val second = entered.get()
        again.open(session)
        until("the same account's read waits") { entered.get() > second }
        assertTrue("the same account signed in again sees its kept unsent words", again.state.value.failedSends.any { it.send.id == sent.id && it.send.text == "r102 account words" })
        fake.turnBehavior = { "start_first" }
        again.retryFailedSend(sent.id)
        idle(1_000); settle()
        assertEquals("an explicit sign-out still ends that request's Retry", 0, prompts("r102 account words"))
    }

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun liveFiles(): List<File> = app.dataDir.walkTopDown().filter { it.isFile }.filter { f ->
        f.path.contains(File(app.noBackupFilesDir, "live_transcripts_v1").path) || (f.parentFile == app.noBackupFilesDir && f.name.startsWith("live_text_context_v1"))
    }.toList()
    private fun holds(file: File, text: String) = String(file.readBytes(), Charsets.ISO_8859_1).contains(String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1))

    @Test fun P06_deletingChatMessagesRemovesKeptProvisionalWordsKeepsLiveDataAndStartsNothing() {
        val (id, m) = shown("r102-delete")
        val createsBefore = creates()
        fake.turnBehavior = { stored -> if (stored == id) "not_owned" else "start_first" }
        m.setDraft("r102 delete these words"); m.send()
        until("the send is definitely not sent") { m.state.value.failedSends.any { it.send.text == "r102 delete these words" } && m.state.value.sendsInFlight == 0 }
        val sent = m.state.value.failedSends.single { it.send.text == "r102 delete these words" }.send
        val ns = app.bodyScope() ?: throw R102Setup("not signed in")
        val call = app.liveTranscript.begin(ns)
        call.record(LiveTranscriptFragment(true, "r102 delete these words", 0L, 10L))
        call.finish()
        runBlocking { app.liveTranscript.flush() }
        until("the Live copy is on disk") { liveFiles().any { holds(it, "r102 delete these words") } }
        val live = liveFiles().associate { it.path to it.readBytes().joinToString(",") }
        settle()
        systemBack()
        until("the conversation list is shown") { exists("settings_button") }
        rule.onNodeWithTag("settings_button").performClick(); settle()
        assertTrue("Settings has the saved chats entry", exists("manage_saved_chats"))
        rule.onNodeWithTag("manage_saved_chats").performScrollTo().performClick(); settle()
        rule.onNodeWithTag("saved_chats_phone").performScrollTo().performClick(); settle()
        rule.onNodeWithTag("delete_chat_messages_confirm").performScrollTo().performClick(); settle()
        await(20_000) { textShown("Chat messages stored on this phone were deleted.") }
        assertTrue(textShown("Chat messages stored on this phone were deleted."))
        assertTrue("the open screen no longer holds the deleted words", m.state.value.failedSends.none { it.send.id == sent.id })
        assertEquals("Live files are byte for byte unchanged", live, liveFiles().associate { it.path to it.readBytes().joinToString(",") })
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        val (next, restored) = restoredOpen(id, entered)
        assertTrue("a cold app has no kept copy of the deleted words",
            restored.state.value.failedSends.none { it.send.id == sent.id } && restored.state.value.pendingSends.none { it.send.id == sent.id })
        idle(1_000); settle()
        assertEquals("nothing was sent", 0, prompts("r102 delete these words"))
        assertEquals("nothing was created", createsBefore, creates())
        assertFalse("Live was not started", next.live.state.value.ready || app.live.state.value.ready)
    }
}
