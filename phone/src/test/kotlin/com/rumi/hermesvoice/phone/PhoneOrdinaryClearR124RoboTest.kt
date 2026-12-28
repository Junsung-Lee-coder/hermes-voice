package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.live.LiveTranscriptFragment
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.sessions.TurnCreateJournal
import com.rumi.hermesvoice.phone.live.LiveTextHistory
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * R124 (R121 F05/F15, Owner94/95): this phone's "Delete chat messages" takes every ordinary copy of the deleted words with it: its own
 * posted chat reply alerts (a Live notice stays), the words of a reply still waiting to be alerted (its identity stays for dedupe), the
 * request words of the create journal (its records stay for at-most-once creation), and what the open New chat and the open conversation
 * show. Live is never touched: with Live holding the very same words as the ordinary rows (a closed call, a call still being recorded and
 * the Live text context), every Live file is byte for byte unchanged and the active call goes on saving; nothing is created, sent or
 * started. A cold application object is made only after the old one's writers have finished (its store bytes no longer change) and reads
 * only the disk. The real MainActivity, PhoneViewModel, PhoneApp and Settings against the dashboard contract double; synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneOrdinaryClearR124RoboTest : PhoneNavRoboBase() {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class R124Setup(message: String) : IllegalStateException(message)

    private val latches = CopyOnWriteArrayList<CountDownLatch>()
    private val stores = ArrayList<ViewModelStore>()
    private val colds = ArrayList<PhoneApp>()
    @Volatile private var decide: (String) -> String = { ref -> JSONObject().put("ref", ref).put("action", "no_work").toString() }

    private fun refOf(prompt: String) = Regex("\"ref\":\"([^\"]+)\"").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun isRouter(stored: String) = fake.rows[stored]?.source == AppSources.ROUTER
    private fun routerPrompts() = fake.rawPrompts.toList().filter { isRouter(it.first) }.map { it.second }
    private fun creates() = fake.rpcLog.toList().count {
        it.optString("method") == "session.create" && !it.getJSONObject("params").getBoolean("hidden")
    }

    @Before fun routerStandIn() {
        fake.sourceScripts[AppSources.ROUTER] = { _ -> listOf(FakeHermesDashboard.complete(decide(refOf(routerPrompts().last())))) }
    }

    @After fun r124Close() {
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
        if (!await(timeoutMs, done)) throw R124Setup("not reached: $what")
    }

    private fun coldApp(): PhoneApp {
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

    private fun textShown(part: String) = rule.onAllNodes(SemanticsMatcher("text contains $part") { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part) } == true
    }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun holdReads(entered: AtomicInteger, which: (String) -> Boolean) {
        val release = CountDownLatch(1); latches += release
        fake.messagesHook = { stored, _, _ -> if (which(stored)) { entered.incrementAndGet(); check(release.await(30, TimeUnit.SECONDS)) }; 0 }
    }

    private fun holds(file: File, text: String) = runCatching {
        String(file.readBytes(), Charsets.ISO_8859_1).contains(String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1))
    }.getOrDefault(false)

    private fun storeFiles(): List<File> = File(app.noBackupFilesDir, "messages_v1").walkTopDown().filter { it.isFile }.toList()
    private fun storeHolds(text: String) = storeFiles().any { holds(it, text) }
    private fun storeSnapshot(): Map<String, String> = storeFiles().associate { it.path to runCatching { it.readBytes().contentHashCode().toString() }.getOrDefault("unread") }

    private fun liveFiles(): List<File> = app.noBackupFilesDir.walkTopDown().filter { it.isFile }.filter { f ->
        f.path.contains(File(app.noBackupFilesDir, "live_transcripts_v1").path) || (f.parentFile == app.noBackupFilesDir && f.name.startsWith("live_text_context_v1"))
    }.toList()
    private fun liveSnapshot(): Map<String, String> = liveFiles().associate { it.path to it.readBytes().joinToString(",") }

    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private fun replyAlerts() = manager.activeNotifications.filter { it.id == ReplyAlertNotifier.NOTIFICATION_ID && it.packageName == app.packageName }
    private fun liveNotices(tag: String) = manager.activeNotifications.filter { it.tag == tag && it.packageName == app.packageName }

    private fun ledger() = app.localStore.getString("received_conversations_v1").orEmpty()
    private fun ledgerRows(session: String): Int = runCatching {
        JSONObject(ledger()).getJSONObject("sessions").optJSONObject(session)?.optJSONObject("rows")?.length() ?: 0
    }.getOrDefault(0)

    private fun journal(): TurnCreateJournal {
        val sessions = app.wiring().core.sessions
        return sessions.javaClass.getDeclaredField("journal").also { it.isAccessible = true }.get(sessions) as TurnCreateJournal
    }

    /** Settings > Manage saved chats > Phone > Delete, from the conversation list. */
    private fun deleteFromSettings() {
        until("the conversation list is shown") { exists("settings_button") }
        rule.onNodeWithTag("settings_button").performClick(); settle()
        rule.onNodeWithTag("manage_saved_chats").performScrollTo().performClick(); settle()
        rule.onNodeWithTag("saved_chats_phone").performScrollTo().performClick(); settle()
        rule.onNodeWithTag("delete_chat_messages_confirm").performScrollTo().performClick(); settle()
        until("the delete is said") { textShown("Chat messages stored on this phone were deleted.") }
    }

    private fun openNew(model: PhoneViewModel) {
        rule.onNodeWithTag("new_conversation_button").performClick()
        settle()
        until("New shows the existing chat surface with its composer") { exists("chat_list") && exists("composer") && exists("send") && model.state.value.newChat != null }
    }

    private fun sendTyped(text: String) {
        rule.onNodeWithTag("composer").performTextInput(text)
        rule.onNodeWithTag("send").performClick()
        settle()
    }

    @Test fun C01_deleteRemovesThisPhonesPostedChatReplyAlertsAndKeepsTheRequestNotice() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val work = titled("Alerted r124", "r124-alerted")
        fake.scripts[work] = { listOf(FakeHermesDashboard.complete("r124 alerted reply words")) }
        if (runBlocking { app.wiring().core.chat.send(work, "r124 hello for an alert") } !is ChatSendResult.Replied) throw R124Setup("no reply")
        until("the reply alert is posted") { replyAlerts().isNotEmpty() }
        app.finalRecovery.requestNotice("r124-live-tag", ReplyAlertNotifier.NOT_SUBMITTED)
        until("the Live notice is posted") { liveNotices("request-r124-live-tag").isNotEmpty() }
        showing(); settle()
        deleteFromSettings()
        assertTrue("this phone's own chat reply alerts are gone with the deleted messages", await(10_000) { replyAlerts().isEmpty() })
        assertEquals("the Live notice stays", 1, liveNotices("request-r124-live-tag").size)
    }

    @Test fun C02_deleteEmptiesTheWordsOfAReplyStillWaitingToBeAlertedButKeepsItsIdentity() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val work = titled("Waiting r124", "r124-waiting")
        val messages = fake.rows.getValue(work).messages
        synchronized(messages) { messages.clear() }
        // As in R102's notified-final ingress: a final reply that arrives after the list was read is one the receive record owes an
        // alert for; while this phone may not post alerts it waits there with its words.
        val vm = showing()
        fake.injectFinalRow(work, "r124 waiting reply words", 500.0, "r124-waiting-final")
        vm.refresh()
        until("the reply waits in the receive record with its words") { ledger().contains("r124 waiting reply words") }
        val rows = ledgerRows(work)
        if (rows == 0) throw R124Setup("the receive record has no row for the reply")
        deleteFromSettings()
        assertTrue("its words leave the receive record", await(10_000) { !ledger().contains("r124 waiting reply words") })
        assertEquals("its identity stays for dedupe", rows, ledgerRows(work))
    }

    @Test fun C03_deleteEmptiesTheRequestWordsOfTheCreateJournalButKeepsItsRecords() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        decide = { ref ->
            JSONObject().put("ref", ref).put("action", "create").put("title", "Garden plans r124").put("alias", "garden124")
                .put("description", "garden124 things").put("request", "Plan the r124 tomato beds for spring").toString()
        }
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        openNew(model)
        sendTyped("plan my r124 tomato beds")
        until("the router's new conversation is created and open") { model.state.value.selected?.alias == "garden124" }
        until("its request reached it") { fake.rawPrompts.any { it.second.contains("Plan the r124 tomato beds for spring") } }
        val records = journal().all()
        if (records.none { it.request.contains("r124 tomato beds") }) throw R124Setup("the create journal holds no request words: ${records.map { it.turnId }}")
        systemBack()
        deleteFromSettings()
        val after = journal().all()
        assertTrue("no request words are left in the create journal: ${after.map { it.request }}", after.none { it.request.contains("r124 tomato beds") })
        assertEquals("its records stay for at-most-once creation", records.map { it.turnId to it.state }, after.map { it.turnId to it.state })
    }

    @Test fun C04_deleteTakesTheWordsOfTheOpenNewChatOffTheScreen() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        decide ={ ref -> JSONObject().put("ref", ref).put("action", "clarify").put("question", "Which r124 shelf do you mean?").toString() }
        val alpha = titled("Synthetic alpha", "alpha")
        val model = showWith(alpha)
        openNew(model)
        sendTyped("ask r124 about the shelf")
        until("the router's question is shown") { model.state.value.newChat?.turns?.any { it.phase == NewChatPhase.CLARIFY } == true }
        if (!runBlocking { model.deleteChatMessages() }) throw R124Setup("the delete did not commit")
        val left = model.state.value.newChat?.turns.orEmpty()
        assertTrue("the deleted words are not left on the screen: ${left.map { it.text to it.reply }}",
            left.none { it.text.contains("r124 about the shelf") || it.reply.orEmpty().contains("r124 shelf") })
    }

    @Test fun C05_deleteTakesTheShownWordsOfTheOpenConversationOffTheScreen() {
        val id = titled("Shown r124", "r124-shown")
        seed(id, 2, "r124shown")
        val m = showWith(id); openSettled(m, id)
        if (m.state.value.history.none { it.text.contains("r124shown") }) throw R124Setup("nothing of the conversation is shown")
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        if (!runBlocking { m.deleteChatMessages() }) throw R124Setup("the delete did not commit")
        settle()
        assertTrue("the deleted words are not left on the screen: ${m.state.value.history.map { it.text }}", m.state.value.history.none { it.text.contains("r124shown") })
    }

    @Test fun Q01_aColdAppMadeAfterTheOldWritersFinishedReadsOnlyTheDiskTheyLeft() {
        val id = titled("Quiescent r124", "r124-quiet")
        seed(id, 3, "r124quiet")
        val m = showWith(id); openSettled(m, id)
        val newest = m.state.value.history.lastOrNull()?.text ?: throw R124Setup("nothing shown")
        until("the shown page is on this phone's disk") { storeHolds(newest) }
        // Quiescent: the old application's store bytes no longer change.
        var before = storeSnapshot()
        until("the old writers have finished") { Thread.sleep(300); val now = storeSnapshot(); (now == before).also { before = now } }
        val next = coldApp()
        assertTrue("a fresh owner with its own store over the same root", next !== app && next.messageArchive !== app.messageArchive)
        val entered = AtomicInteger(); holdReads(entered) { it == id }
        val restored = model(next)
        restored.open(owned(id))
        until("the cold app's own read waits at the server") { entered.get() > 0 }
        assertTrue("the cold app shows what is on the disk before the server answers", restored.state.value.history.any { it.text == newest })
    }

    @Test fun Q02_deleteKeepsEveryLiveFileByteForByteWhileLiveHoldsTheSameWordsAsTheOrdinaryRows() {
        val id = titled("Shared r124", "r124-shared")
        seed(id, 2, "r124shared")
        val m = showWith(id); openSettled(m, id)
        // C138 (review137 F4): the open is complete only when the app has committed its navigation to this conversation. That commit
        // (PhoneViewModel.showNewest -> PhoneApp.selectedConversationId -> PhoneLiveVoiceController.navigationChanged) resets the Live text
        // context slot of the former selection, as designed; openSettled waits for the first page (opening=false), which can be published
        // before the commit (a page restored from disk is shown a whole network read earlier). A Live text context written before the commit
        // was reset to {} under it (the native timeouts of gpa4-a1, gpa4-a2 and diagnostic d01; the stack of that reset in diagnostic d03).
        until("the app committed its navigation to the opened conversation") { app.selectedConversationId == id }
        val shared = m.state.value.history.lastOrNull()?.text ?: throw R124Setup("nothing shown")
        until("the ordinary copy is on disk") { storeHolds(shared) }
        val ns = app.bodyScope() ?: throw R124Setup("not signed in")
        val closed = app.liveTranscript.begin(ns)
        closed.record(LiveTranscriptFragment(true, shared, 0L, 10L)); closed.finish()
        val active = app.liveTranscript.begin(ns)
        active.record(LiveTranscriptFragment(false, "r124 live answer still speaking", 20L, 30L))
        runBlocking { app.liveTranscript.flush() }
        File(app.noBackupFilesDir, LiveTextHistory.NAME).writeText(JSONObject().put("v", 1).put("scope", ns).put("selection", id)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("text", shared).put("at", System.currentTimeMillis()))).toString())
        until("Live holds the same words") { liveFiles().count { holds(it, shared) } >= 2 && liveFiles().any { holds(it, "r124 live answer still speaking") } }
        val live = liveSnapshot()
        val created = creates()
        systemBack()
        deleteFromSettings()
        assertEquals("every Live file is byte for byte unchanged", live, liveSnapshot())
        assertFalse("no ordinary copy of the words is left", storeHolds(shared))
        active.record(LiveTranscriptFragment(false, " and r124 more", 30L, 40L)); active.finish()
        runBlocking { app.liveTranscript.flush() }
        assertTrue("the Live call still being recorded goes on saving", await(10_000) { liveFiles().any { holds(it, "and r124 more") } })
        idle(1_000); settle()
        assertEquals("nothing was created", created, creates())
        assertFalse("Live was not started", app.live.state.value.ready)
    }
}
