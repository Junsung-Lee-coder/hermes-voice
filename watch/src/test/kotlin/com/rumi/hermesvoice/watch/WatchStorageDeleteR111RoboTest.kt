package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItemBuffer
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.background.DeviceLocalFlags
import com.rumi.hermesvoice.core.sessions.RecentBodies
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSpeechRecognizer

/**
 * R111 (Owner94/95, Watch104): the Watch's own "Delete saved chats". One Storage entry below the conversations of the selector and a
 * question in its own window. Only Delete there removes this Watch's stored ordinary chat messages (its recent pages and its durable
 * reader store) and the reader's memory of them; the first tap, Cancel, Back and a refused disk write remove nothing; a read asked for
 * before the delete cannot store its page, and reads after it store again; every other Watch preference (Live, settings, the
 * conversation list) stays as it was; nothing is sent to the Phone; a press on the entry or on the question is never the whole-screen
 * talk hold, which still records elsewhere. The ACTUAL WatchActivity / WatchApp / WatchVoiceRuntime under Robolectric, as
 * [WatchMinimalUiRoboTest]. Simulated: the Data Layer (mockk; reader pages are answered by this test as the Phone would, with an account
 * scope), AudioRecord PCM (synthetic noise), the platform service start. Synthetic rows only; no device and no real user data.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchStorageDeleteR111RoboTest {
    /** A scenario precondition that did not hold: a setup failure, never a behavioural result. */
    class R111Setup(message: String) : IllegalStateException(message)

    @get:Rule val compose = createEmptyComposeRule()

    private lateinit var app: WatchApp
    private var scenario: ActivityScenario<WatchActivity>? = null
    /** Every message this Watch sent to the Phone (node, path). */
    private val sent: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val requests = ConcurrentLinkedQueue<ReaderRequest>()
    /** The Phone answers reads only while this is true (a read can be held at the Phone). */
    @Volatile private var answering = true
    private val rows = (1..3).map { ReaderSessionRow("r111-chat-$it", "Saved chat $it", "r111c$it", "synthetic rows", 0.0) }

    private fun stubWearable() {
        mockkStatic(Wearable::class)
        val node = mockk<Node>()
        every { node.id } returns PHONE
        every { node.isNearby } returns true
        every { node.displayName } returns "phone"
        val info = mockk<CapabilityInfo>()
        every { info.nodes } returns setOf(node)
        every { info.name } returns WatchLinkPaths.CAPABILITY_PHONE
        val capability = mockk<CapabilityClient>()
        every { capability.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (secondArg<String>() == WatchLinkPaths.READER_REQUEST) ReaderRequest.decode(thirdArg<ByteArray>())?.let(requests::add)
            sent += firstArg<String>() to secondArg<String>()
            Tasks.forResult(1)
        }
        val channels = mockk<ChannelClient>()
        every { channels.openChannel(any(), any()) } answers {
            val c = mockk<ChannelClient.Channel>()
            every { c.path } returns secondArg()
            every { c.nodeId } returns PHONE
            Tasks.forResult(c)
        }
        every { channels.getOutputStream(any()) } answers { Tasks.forResult(ByteArrayOutputStream()) }
        val data = mockk<DataClient>()
        every { data.getDataItems(any<Uri>()) } returns Tasks.forException<DataItemBuffer>(IllegalStateException("harness: no data item"))
        every { Wearable.getCapabilityClient(any<Context>()) } returns capability
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        every { Wearable.getChannelClient(any<Context>()) } returns channels
        every { Wearable.getDataClient(any<Context>()) } returns data
        every { Wearable.getDataClient(any<Activity>()) } returns data
    }

    @Before fun setUp() {
        WatchVoiceService.running?.finish()
        ShadowLog.stream = System.out
        RecordingVibratorShadow.events.clear()
        app = RuntimeEnvironment.getApplication() as WatchApp
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        stubWearable()
        app.applySettings(WatchSettings(WakeLocation.WATCH, "루미", revision = 1).toJson())
        idle(50)
    }

    @After fun tearDown() { scenario?.close(); WatchVoiceService.running?.finish(); unmockkAll() }

    /** The Phone's side of the reader, synthetic, with an account scope: three conversations, and two messages for any history read. */
    private fun answerReads() {
        if (!answering) return
        while (true) {
            val r = requests.poll() ?: break
            val response = if (r.kind == ReaderKind.SESSIONS) ReaderResponse(r.reqId, r.kind, true, scope = NS, sessions = rows)
                else ReaderResponse(r.reqId, r.kind, true, scope = NS, sessionId = r.sessionId, nextOffset = 2,
                    messages = listOf(ReaderMessageRow(1, "user", "question of ${r.sessionId}", false), ReaderMessageRow(2, "assistant", "answer of ${r.sessionId}", false)))
            app.onReaderResponse(PHONE, response.encode())
        }
    }

    private fun idle(ms: Long) { answerReads(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); answerReads() }
    private fun launch() { scenario = ActivityScenario.launch(WatchActivity::class.java); idle(500) }
    private fun deliverService(): Boolean {
        val intent = shadowOf(app).nextStartedService ?: return false
        Robolectric.buildService(WatchVoiceService::class.java, intent).create().startCommand(0, 1)
        idle(200)
        return true
    }
    private fun startNoisePcm() {
        val random = Random(11)
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
                    for (i in 0 until sizeInBytes / 2) {
                        val s = random.nextInt(-40, 40)
                        audioData[offsetInBytes + 2 * i] = (s and 0xff).toByte()
                        audioData[offsetInBytes + 2 * i + 1] = (s shr 8 and 0xff).toByte()
                    }
                    return sizeInBytes
                }
            }
        }
    }
    private fun has(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun shown(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun onSelector() = app.reader.value.surface == ReaderSurface.SESSIONS && has("session_list") && !has("chat_list")
    private fun back() { scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }; idle(300) }
    private fun hides() = ShadowLog.getLogsForTag(TAG).count { it.msg.contains("task moved to back") }
    private fun recording() = app.voice.capturing || app.talk.value.phase == WatchPhase.RECORDING
    private fun await(timeoutMs: Long = 8_000, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return true; idle(50); Thread.sleep(10) }
        return condition()
    }
    private fun until(what: String, condition: () -> Boolean) { if (!await(10_000, condition)) throw R111Setup("not reached: $what") }

    private fun recentPages() = app.localStore.getString("reader_bodies_v1").orEmpty()
    private fun storeFiles(): List<File> = File(app.noBackupFilesDir, "messages_v1").walkTopDown().filter { it.isFile }.toList()
    /** [text] is on this Watch's disk: in its recent pages or anywhere in its durable reader store. R124 (R121 F13): every store file is
     *  observed strictly ([anyStoreHolds]): a read refused for a moment (a file being moved over) is tried again a bounded number of times,
     *  and one that never completes fails the check: unknown is never counted as absence. C136 (A08): a file that vanished while it was
     *  read (moved over its target) has the store listed and scanned again, never counted as absence. */
    private fun onDisk(text: String) = recentPages().contains(text) || anyStoreHolds(::storeFiles, text)

    /** A fresh reader store over this Watch's files, as a new process opens it: what it gives back for [id]. */
    private fun reopened(id: String): List<String> {
        val ns = "$PHONE|$NS"
        val store = RecentBodies(app.localStore, "reader_bodies_v1", { ns }, CoroutineScope(Dispatchers.Unconfined),
            WatchMessageArchive(File(app.noBackupFilesDir, "messages_v1")), { ns })
        return store.load(id)?.page?.messages.orEmpty().map { it.text }
    }

    /** Every Watch preference but the recent chat pages: Live state, settings, the conversation list and the rest. */
    private fun otherPreferences(): Map<String, Any?> =
        app.getSharedPreferences(DeviceLocalFlags.WATCH_PREFERENCES, Context.MODE_PRIVATE).all.filterKeys { it != "reader_bodies_v1" }.toMap()

    /** Opens [row] from the selector so the Phone's page is shown (and so stored), then goes back to the selector. */
    private fun show(row: ReaderSessionRow) {
        if (!onSelector()) back()
        compose.onNodeWithTag("session_${row.alias}").performScrollTo().performClick(); idle(300)
        until("${row.id} is shown") { app.reader.value.selectedHistory?.messages?.any { it.text == "answer of ${row.id}" } == true }
        back()
        until("the selector is back") { onSelector() }
    }

    private fun storedTwo() {
        launch()
        until("the conversations are listed") { onSelector() && has("session_${rows[0].alias}") }
        show(rows[0]); show(rows[1])
        until("both shown conversations are on the Watch's disk") { onDisk("answer of ${rows[0].id}") && onDisk("answer of ${rows[1].id}") }
    }

    private fun ask() {
        compose.onNodeWithTag("watch_storage").performScrollTo().performClick(); idle(300)
        until("the question is open") { has("watch_storage_question") }
    }

    private fun tapInQuestion(tag: String) { compose.onNodeWithTag(tag).performScrollTo().performClick(); idle(300) }

    @Test fun W111_01_theStorageEntrySitsBelowTheConversationsAndItsFirstTapOnlyAsks() {
        storedTwo()
        assertTrue("one Storage entry on the selector", has("watch_storage"))
        assertTrue("it says what it is about", shown("Saved on this watch"))
        compose.onNodeWithTag("watch_storage").performScrollTo(); idle(100)
        // Both measured in the same scroll position: the last conversation is the item right above the entry.
        val storage = compose.onNodeWithTag("watch_storage").fetchSemanticsNode().boundsInRoot
        val lastChat = compose.onNodeWithTag("session_${rows[2].alias}").fetchSemanticsNode().boundsInRoot
        assertTrue("below every conversation: $storage under $lastChat", storage.top >= lastChat.bottom)
        assertFalse("nothing asks before the tap", has("watch_storage_question"))
        val before = sent.size
        ask()
        for (line in listOf("Delete saved chats?", "This watch only.", "Live sessions and transcripts are kept.", "Phone and server chats stay."))
            assertTrue("the question says '$line'", shown(line))
        assertTrue("Cancel and Delete are separate actions", has("watch_storage_cancel") && has("watch_storage_delete"))
        assertTrue("the first tap deletes nothing", onDisk("answer of ${rows[0].id}") && onDisk("answer of ${rows[1].id}"))
        assertEquals("asking sends nothing to the Phone", before, sent.size)
        assertFalse("nor records", recording())
        tapInQuestion("watch_storage_cancel")
        assertFalse("Cancel closes the question", has("watch_storage_question"))
        assertTrue("Cancel deletes nothing", onDisk("answer of ${rows[0].id}") && onDisk("answer of ${rows[1].id}"))
        assertEquals("a reopened store still has the messages", listOf("question of ${rows[0].id}", "answer of ${rows[0].id}"), reopened(rows[0].id))
        assertTrue(onSelector())
    }

    @Test fun W111_02_backAndARefusedDiskWriteDeleteNothing() {
        storedTwo()
        ask()
        val question = ShadowDialog.getLatestDialog() ?: throw R111Setup("the question is not its own window")
        question.onBackPressed(); idle(300)
        assertFalse("Back closes the question", has("watch_storage_question"))
        assertTrue("Back deletes nothing", onDisk("answer of ${rows[0].id}") && onDisk("answer of ${rows[1].id}"))
        assertEquals("Back on the question does not send the app to the background", 0, hides())
        assertTrue(onSelector())
        val store = app.localStore
        mockkObject(store)
        every { store.commitString("reader_bodies_v1", "{}") } returns false
        try {
            ask()
            tapInQuestion("watch_storage_delete")
            assertTrue("the refused write is said", await { shown("Couldn't delete the saved chats.") })
            assertFalse("never a false success", shown("Chat messages stored on this watch were deleted."))
        } finally { unmockkObject(store) }
        assertTrue("a refused write deletes nothing", onDisk("answer of ${rows[0].id}") && onDisk("answer of ${rows[1].id}"))
        assertEquals(listOf("question of ${rows[1].id}", "answer of ${rows[1].id}"), reopened(rows[1].id))
        assertFalse(recording())
    }

    @Test fun W111_03_deleteRemovesOnlyThisWatchsSavedChatsKeepsEverythingElseAndSendsNothing() {
        storedTwo()
        val kept = otherPreferences()
        ask()
        val before = sent.size
        tapInQuestion("watch_storage_delete")
        assertTrue("an actual delete is said", await { shown("Chat messages stored on this watch were deleted.") })
        assertFalse("the question closed", has("watch_storage_question"))
        assertEquals("nothing is sent to the Phone (no remote delete)", before, sent.size)
        for (row in rows.take(2)) assertFalse("no stored message of ${row.id} is left on the Watch's disk", onDisk("question of ${row.id}") || onDisk("answer of ${row.id}"))
        assertTrue("a reopened store has nothing", reopened(rows[0].id).isEmpty() && reopened(rows[1].id).isEmpty())
        assertEquals("every other preference (Live, settings, the conversation list) is unchanged", kept, otherPreferences())
        assertTrue("the conversation list stays", has("session_${rows[0].alias}") && has("session_${rows[2].alias}"))
        assertFalse("nothing records", recording())
        answering = false
        compose.onNodeWithTag("session_${rows[0].alias}").performScrollTo().performClick(); idle(300)
        assertTrue("reopened before the Phone answers, the conversation shows nothing kept",
            app.reader.value.selectedHistory?.messages.orEmpty().isEmpty())
        answering = true; idle(300)
        assertTrue("messages received again are stored again", await { onDisk("answer of ${rows[0].id}") })
    }

    @Test fun W111_04_aReadAskedForBeforeTheDeleteCannotStoreItsPage() {
        storedTwo()
        answering = false
        compose.onNodeWithTag("session_${rows[2].alias}").performScrollTo().performClick(); idle(300)
        until("the read of ${rows[2].id} waits at the Phone") { requests.any { it.kind == ReaderKind.HISTORY && it.sessionId == rows[2].id } }
        back()
        until("the selector") { onSelector() }
        ask()
        tapInQuestion("watch_storage_delete")
        assertTrue(await { shown("Chat messages stored on this watch were deleted.") })
        answering = true; idle(500); idle(500)
        assertFalse("the page of a read asked for before the delete is not stored after it", onDisk("answer of ${rows[2].id}"))
        assertTrue(reopened(rows[2].id).isEmpty())
        show(rows[2])
        assertTrue("a read after the delete stores again", await { onDisk("answer of ${rows[2].id}") })
    }

    @Test fun W111_05_holdingTheStorageEntryOrTheQuestionNeverStartsARecordingWhileTheHoldStillWorksElsewhere() {
        startNoisePcm()
        launch()
        deliverService()
        until("the selector with its Storage entry") { onSelector() && has("watch_storage") }
        compose.onNodeWithTag("watch_storage").performScrollTo().performTouchInput { longClick(durationMillis = 1_300) }; idle(300)
        assertFalse("a hold on the Storage entry is not the talk hold", recording())
        if (!has("watch_storage_question")) ask()
        compose.onNodeWithTag("watch_storage_question").performTouchInput { longClick(durationMillis = 1_300) }; idle(300)
        assertFalse("a hold on the question is not the talk hold either", recording())
        assertTrue("the question is still open after the hold", has("watch_storage_question"))
        tapInQuestion("watch_storage_cancel")
        assertFalse(has("watch_storage_question"))
        assertFalse(recording())
        compose.onNodeWithTag("reader_root").performTouchInput { longClick(durationMillis = 1_300) }; idle(300)
        assertTrue("the whole-screen hold still records elsewhere", recording())
        compose.onNodeWithTag("reader_root").performTouchInput { longClick(durationMillis = 1_300) }; idle(300)
        assertFalse("and the next hold stops it", app.talk.value.phase == WatchPhase.RECORDING)
    }

    companion object {
        private const val TAG = "HermesVoiceWatch"
        private const val PHONE = "phone-node"
        private val NS = "c".repeat(64)
    }
}
