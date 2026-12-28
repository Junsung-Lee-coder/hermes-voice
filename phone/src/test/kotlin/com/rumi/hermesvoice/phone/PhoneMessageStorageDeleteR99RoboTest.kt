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
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.sessions.OwnedSession
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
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
 * R99 (Owner94 settings delete, superseded in scope by Owner95): Settings > Manage saved chats offers this phone's delete beside "Live session data is kept.",
 * asks first, and deletes only this phone's stored ordinary chat messages. Live transcripts and context files stay byte for byte, the server
 * conversations, sign-in and settings are unchanged, nothing is sent, a cold app shows nothing stored, a read issued before the delete cannot
 * store its page, and a later reopen stores messages again. A refused disk write is said and a retry deletes.
 * The real MainActivity Settings, PhoneViewModel and PhoneApp against the dashboard contract double; synthetic rows and Live fixture only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneMessageStorageDeleteR99RoboTest : PhoneNavRoboBase() {
    class R99Setup(message: String) : IllegalStateException(message)

    private val stores = ArrayList<ViewModelStore>()
    private val colds = ArrayList<PhoneApp>()
    private val latches = ArrayList<CountDownLatch>()

    @After fun r99Close() {
        latches.forEach { it.countDown() }
        fake.messagesHook = null
        stores.forEach { it.clear() }
        colds.forEach { cold ->
            runCatching { cold.onTerminate() }
            runCatching { cold.appScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            runCatching { cold.mainScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    private fun until(what: String, timeoutMs: Long = 30_000, done: () -> Boolean) {
        if (!await(timeoutMs, done)) throw R99Setup("not reached: $what")
    }

    /** R102 fixture repair: a fresh application object over this app's files that is its own application context (R29's construction),
     *  so a screen model made from it ([PhoneApp.from]) uses only it and what it reads from disk, never the first object's memory. */
    private fun coldApp(): PhoneApp {
        val fresh = PhoneApp()
        val context = object : ContextWrapper(app.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        if (PhoneApp.from(fresh) !== fresh) throw R99Setup("the cold application is not its own application context")
        fresh.onCreate()
        colds += fresh
        return fresh
    }

    private fun model(owner: PhoneApp): PhoneViewModel {
        val store = ViewModelStore(); stores += store
        return ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(owner))[PhoneViewModel::class.java]
    }

    private fun owned(id: String): OwnedSession = app.wiring().core.sessions.registry.find(id) ?: throw R99Setup("$id is not owned")

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun tap(tag: String) {
        rule.onNodeWithTag(tag).performScrollTo().performClick()
        settle()
    }

    private fun every(): List<File> = app.dataDir.walkTopDown().filter { it.isFile }.toList()
    private fun liveFiles(): List<File> = every().filter { f ->
        f.path.contains(File(app.noBackupFilesDir, "live_transcripts_v1").path) || (f.parentFile == app.noBackupFilesDir && f.name.startsWith("live_text_context_v1"))
    }
    private fun bytesOf(files: List<File>): Map<String, String> = files.associate { it.path to it.readBytes().joinToString(",") }
    private fun holds(file: File, text: String) = String(file.readBytes(), Charsets.ISO_8859_1).contains(String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1))
    /** C136 (audit129 A01): the store syncs and moves its temporary files while this scans; a listed file that vanished while it was read
     *  (a `.tmp` moved over its target) decides nothing: the files are listed and scanned again, a bounded number of times, and a store
     *  that keeps changing under every scan fails the fixture (unknown), never counts as absence. A read of a file still there that fails
     *  is a real failure. */
    private fun anywhere(text: String, except: Set<String> = emptySet()): Boolean {
        repeat(8) { attempt ->
            var vanished = false
            val found = every().any { f ->
                f.path !in except && try { holds(f, text) } catch (error: java.io.IOException) { if (f.exists()) throw error; vanished = true; false }
            }
            if (found) return true
            if (!vanished) return false
            Thread.sleep(20L * (attempt + 1))
        }
        throw R99Setup("store files kept vanishing during every raw scan: content unknown, not absent")
    }

    /** A conversation of [count] rows shown on screen; its rows are "r99d-<i>;" plus padding. */
    private fun shownConversation(count: Int = 6): Pair<String, PhoneViewModel> {
        val id = titled("Stored", "stored-r99")
        val rows = fake.rows.getValue(id).messages
        synchronized(rows) { rows.clear() }
        for (i in 0 until count) fake.injectRow(id, if (i % 2 == 0) "user" else "assistant", "r99d-$i; ordinary body")
        val model = showWith(id)
        openSettled(model, id)
        until("the conversation is shown") { model.state.value.history.size == count }
        until("its page is on this phone's disk") { anywhere("r99d-${count - 1};") }
        settle()
        return id to model
    }

    /** Live transcript rows on disk: one only Live has, one repeating an ordinary chat body (a Live-owned copy). */
    private fun liveFixture(shared: String) {
        val ns = app.bodyScope() ?: throw R99Setup("not signed in")
        val call = app.liveTranscript.begin(ns)
        call.record(LiveTranscriptFragment(true, "r99-live-only words", 0L, 10L))
        call.record(LiveTranscriptFragment(false, shared, 10L, 20L))
        call.finish()
        runBlocking { app.liveTranscript.flush() }
        until("the Live transcript is on disk") { liveFiles().any { holds(it, "r99-live-only words") } && liveFiles().any { holds(it, shared) } }
    }

    private fun toSettings() {
        systemBack()
        until("the conversation list is shown") { exists("settings_button") }
        rule.onNodeWithTag("settings_button").performClick()
        settle()
    }

    /** Settings > Manage saved chats > Phone: the question is open. */
    private fun ask() {
        if (!exists("saved_chats_page")) tap("manage_saved_chats")
        tap("saved_chats_phone")
    }

    private fun deleteConfirmed() {
        ask()
        tap("delete_chat_messages_confirm")
    }

    @Test fun S01_theSavedChatsPageOffersThisPhonesDeleteBesideTheLiveDataNoteAndAsksFirst() {
        showing()
        rule.onNodeWithTag("settings_button").performClick()
        settle()
        assertTrue("Settings has the saved chats entry", exists("manage_saved_chats"))
        tap("manage_saved_chats")
        assertTrue(textShown("Received messages stay on each device until you delete them."))
        assertTrue("the Live note is beside the action", textShown("Live session data is kept."))
        ask()
        assertTrue("it asks first", textShown("Delete chat messages?"))
        assertTrue(textShown("Only non-Live chat messages stored on this phone are deleted."))
        assertTrue(textShown("Live sessions and transcripts are kept."))
        assertTrue(textShown("Server conversations and sign-in settings are unchanged."))
        assertTrue(textShown("Messages are saved again when received or reopened."))
        assertTrue(exists("delete_chat_messages_cancel") && exists("delete_chat_messages_confirm"))
        tap("delete_chat_messages_cancel")
        assertFalse("Cancel closes the question", textShown("Delete chat messages?"))
    }

    @Test fun S02_aConfirmedDeleteRemovesOnlyOrdinaryMessagesAndKeepsLiveServerAndSignIn() {
        val shared = "r99d-1; ordinary body"
        val (id, _) = shownConversation()
        liveFixture(shared)
        val live = bytesOf(liveFiles())
        val scope = app.sessionListScope(); val namespace = app.bodyScope(); val settings = app.settings.watchSettings()
        val serverRows = fake.rows.getValue(id).messages.size
        val prompts = fake.prompts.size
        toSettings()
        assertTrue("Settings has the saved chats entry", exists("manage_saved_chats"))
        deleteConfirmed()
        await(20_000) { textShown("Chat messages stored on this phone were deleted.") }
        assertTrue("an actual delete says so", textShown("Chat messages stored on this phone were deleted."))
        assertEquals("Live transcript and context files are byte for byte unchanged", live, bytesOf(liveFiles()))
        val livePaths = liveFiles().map { it.path }.toSet()
        assertFalse("no ordinary chat body is left in any other app file", (0 until 6).any { anywhere("r99d-$it;", livePaths) })
        assertTrue("the Live-owned copy of a chat body stays", liveFiles().any { holds(it, shared) })
        assertEquals("sign-in is unchanged", scope, app.sessionListScope())
        assertEquals(namespace, app.bodyScope())
        assertEquals("settings are unchanged", settings, app.settings.watchSettings())
        assertEquals("the server conversation is unchanged", serverRows, fake.rows.getValue(id).messages.size)
        assertEquals("nothing is sent", prompts, fake.prompts.size)
        val entered = AtomicInteger(); val release = CountDownLatch(1); latches += release
        fake.messagesHook = { _, _, _ -> entered.incrementAndGet(); check(release.await(30, TimeUnit.SECONDS)); 0 }
        val restored = model(coldApp())
        restored.open(owned(id))
        until("the cold app's read waits for the server") { entered.get() > 0 }
        assertTrue("a cold app finds nothing stored", restored.state.value.history.isEmpty())
        release.countDown(); fake.messagesHook = null
        until("the server's page is shown") { restored.state.value.history.size == 6 }
        assertTrue("messages received again are stored again", await(20_000) { anywhere("r99d-5;", livePaths) })
    }

    @Test fun S03_cancelDeletesNothing() {
        val (id, _) = shownConversation()
        toSettings()
        assertTrue("Settings has the saved chats entry", exists("manage_saved_chats"))
        ask()
        tap("delete_chat_messages_cancel")
        settle()
        assertTrue("Cancel deletes nothing", (0 until 6).all { anywhere("r99d-$it;") })
        assertFalse(textShown("Chat messages stored on this phone were deleted."))
        val entered = AtomicInteger(); val release = CountDownLatch(1); latches += release
        fake.messagesHook = { _, _, _ -> entered.incrementAndGet(); check(release.await(30, TimeUnit.SECONDS)); 0 }
        val restored = model(coldApp())
        restored.open(owned(id))
        until("the cold app's read waits for the server") { entered.get() > 0 }
        assertEquals("the stored messages are still there for a cold app", 6, restored.state.value.history.size)
    }

    @Test fun S04_aRefusedDiskWriteIsSaidNotHiddenAndARetryDeletes() {
        val (id, _) = shownConversation()
        val local = app.localStore
        val refused = AtomicInteger()
        io.mockk.mockkObject(local)
        io.mockk.every { local.commitString(any(), "{}") } answers { refused.incrementAndGet(); false }
        ReflectionHelpers.setField(app, "localStore\$delegate", lazyOf(local))
        toSettings()
        assertTrue("Settings has the saved chats entry", exists("manage_saved_chats"))
        deleteConfirmed()
        await(20_000) { textShown("Couldn't delete the stored chat messages.") }
        assertTrue("the refused write is said", textShown("Couldn't delete the stored chat messages."))
        assertFalse("never a false success", textShown("Chat messages stored on this phone were deleted."))
        assertTrue("the refused write was really attempted", refused.get() > 0)
        io.mockk.unmockkObject(local)
        deleteConfirmed()
        await(20_000) { textShown("Chat messages stored on this phone were deleted.") }
        assertTrue("a retry deletes", textShown("Chat messages stored on this phone were deleted."))
        val entered = AtomicInteger(); val release = CountDownLatch(1); latches += release
        fake.messagesHook = { _, _, _ -> entered.incrementAndGet(); check(release.await(30, TimeUnit.SECONDS)); 0 }
        val restored = model(coldApp())
        restored.open(owned(id))
        until("the cold app's read waits for the server") { entered.get() > 0 }
        assertTrue("after the retry a cold app finds nothing stored", restored.state.value.history.isEmpty())
    }

    @Test fun S05_aReadIssuedBeforeTheDeleteCannotStoreItsPageButALaterReopenDoes() {
        val (id, _) = shownConversation()
        fake.injectRow(id, "assistant", "r99d-late; arrives with the held read")
        val reached = CountDownLatch(1); val release = CountDownLatch(1); latches += release
        fake.messagesHook = { _, _, _ -> reached.countDown(); check(release.await(30, TimeUnit.SECONDS)); 0 }
        // A reader that stays on the conversation while the user goes to Settings (the screen's own model leaves it).
        val reader = model(app)
        reader.open(owned(id))
        until("the read before the delete is held at the server") { reached.count == 0L }
        toSettings()
        assertTrue("Settings has the saved chats entry", exists("manage_saved_chats"))
        deleteConfirmed()
        await(20_000) { textShown("Chat messages stored on this phone were deleted.") }
        assertTrue(textShown("Chat messages stored on this phone were deleted."))
        fake.messagesHook = null
        release.countDown()
        until("the held page has landed") { reader.state.value.history.any { it.text.startsWith("r99d-late;") } }
        settle()
        val entered = AtomicInteger(); val hold = CountDownLatch(1); latches += hold
        fake.messagesHook = { _, _, _ -> entered.incrementAndGet(); check(hold.await(30, TimeUnit.SECONDS)); 0 }
        val restored = model(coldApp())
        restored.open(owned(id))
        until("the cold app's read waits for the server") { entered.get() > 0 }
        assertTrue("a page read before the delete is not stored after it", restored.state.value.history.isEmpty())
        hold.countDown(); fake.messagesHook = null
        reader.openOrResume(owned(id))
        assertTrue("a later reopen stores messages again", await(20_000) { anywhere("r99d-late;", liveFiles().map { it.path }.toSet()) })
    }
}
