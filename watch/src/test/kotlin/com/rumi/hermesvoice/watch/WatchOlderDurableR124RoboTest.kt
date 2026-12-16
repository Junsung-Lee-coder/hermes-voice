package com.rumi.hermesvoice.watch

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.net.SuppressedRow
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * R124 (R121 F10/F11/F06, Owner94): every page this Watch showed of a conversation, older pages too, stays on its own disk and is read
 * again from it offline by a cold application object; older pages keep loading past the in-memory window of 200 rows; a row the Phone
 * named hidden never comes back from the Watch's disk (a person quoting such text is kept); and a page read asked for before "Delete saved
 * chats" is not shown after it (a read after it shows and stores again). The real WatchApp reader and store with a synthetic Phone link
 * (mockk Data Layer, answered here as the Phone would, with an account scope); synthetic rows only. "Offline": no Phone node is found.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchOlderDurableR124RoboTest {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class R124Setup(message: String) : IllegalStateException(message)

    private lateinit var original: WatchApp
    private val requests = ConcurrentLinkedQueue<ReaderRequest>()
    private val sentPaths = ConcurrentLinkedQueue<String>()
    @Volatile private var online = true
    private val namespace = "e".repeat(64)

    @Before fun setup() {
        original = RuntimeEnvironment.getApplication() as WatchApp
        mockkStatic(Wearable::class)
        val capabilities = mockk<CapabilityClient>()
        val node = mockk<Node>(); every { node.id } returns PHONE; every { node.isNearby } returns true; every { node.displayName } returns "phone"
        val info = mockk<CapabilityInfo>()
        every { info.nodes } answers { if (online) setOf(node) else emptySet() }
        every { info.name } returns WatchLinkPaths.CAPABILITY_PHONE
        every { capabilities.addListener(any<CapabilityClient.OnCapabilityChangedListener>(), any<String>()) } returns Tasks.forResult(null)
        every { capabilities.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            sentPaths += secondArg<String>()
            if (!online) Tasks.forException<Int>(IOException("r124 harness: no Phone"))
            else {
                if (secondArg<String>() == WatchLinkPaths.READER_REQUEST) ReaderRequest.decode(thirdArg<ByteArray>())?.let { requests += it }
                Tasks.forResult(1)
            }
        }
        every { Wearable.getCapabilityClient(any<Context>()) } returns capabilities
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }

    @After fun cleanup() = unmockkAll()

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

    /** A fresh Watch application object over this Watch's files that is its own application context: what a new process builds. */
    private fun cold(): WatchApp {
        val fresh = WatchApp()
        val context = object : ContextWrapper(original.baseContext) { override fun getApplicationContext(): Context = fresh }
        ReflectionHelpers.callInstanceMethod<Void>(fresh, "attach", ClassParameter.from(Context::class.java, context))
        fresh.onCreate()
        return fresh
    }

    /** Polls [done] for about [timeoutMs] of real time: each step lets the main looper run and then really pauses (a latch wait, which
     *  the paused Robolectric clock does not shorten), so disk writes on IO threads get real time. Bounded by steps, not by a clock. */
    private fun await(timeoutMs: Long, done: () -> Boolean): Boolean {
        val pause = java.util.concurrent.CountDownLatch(1)
        repeat((timeoutMs / STEP_MS).toInt().coerceAtLeast(1)) {
            if (done()) return true
            idle()
            pause.await(STEP_MS, TimeUnit.MILLISECONDS)
        }
        return done()
    }

    private fun until(what: String, timeoutMs: Long = 15_000, done: () -> Boolean) { if (!await(timeoutMs, done)) throw R124Setup("not reached: $what") }

    private fun respond(app: WatchApp, response: ReaderResponse) { app.onReaderResponse(PHONE, response.encode()); idle() }

    /** The next request of [kind] for [session] (and [offset], when given) this Watch sent, waiting for it; null when none came. */
    private fun next(kind: ReaderKind, session: String?, offset: Int?, timeoutMs: Long = 5_000): ReaderRequest? {
        var found: ReaderRequest? = null
        await(timeoutMs) {
            found = requests.firstOrNull { it.kind == kind && it.sessionId == session && (offset == null || it.offset == offset) }
            found != null
        }
        found?.let { requests.remove(it) }
        return found
    }

    private fun take(kind: ReaderKind, session: String?, offset: Int?): ReaderRequest = next(kind, session, offset)
        ?: throw R124Setup("no ${kind.wire} request for $session at offset $offset")

    private fun listed(app: WatchApp, vararg ids: String) {
        app.loadSessions(); idle()
        val r = take(ReaderKind.SESSIONS, null, null)
        respond(app, ReaderResponse(r.reqId, ReaderKind.SESSIONS, true, scope = namespace, sessions = ids.map { ReaderSessionRow(it, "Chat $it", "alias$it", "", 1.0) }))
    }

    private fun rows(prefix: String, count: Int, first: Long = 1_000L): List<ReaderMessageRow> =
        (0 until count).map { i -> ReaderMessageRow(first + i, if (i % 2 == 0) "user" else "assistant", "$prefix-$i", false, "uid-$prefix-$i") }

    /** The Phone's page for [request] of a conversation whose rows are [all] (oldest first): the rows it asked for (its limit, at most a
     *  Watch page) counted back from the newest. */
    private fun serve(app: WatchApp, request: ReaderRequest, all: List<ReaderMessageRow>, hidden: List<SuppressedRow> = emptyList()) {
        val end = (all.size - request.offset).coerceAtLeast(0)
        val start = (end - request.limit).coerceAtLeast(0)
        val page = all.subList(start, end)
        respond(app, ReaderResponse(request.reqId, ReaderKind.HISTORY, true, scope = namespace, sessionId = request.sessionId, messages = page,
            offset = request.offset, nextOffset = request.offset + page.size, hasOlder = start > 0, hidden = hidden))
    }

    private fun texts(app: WatchApp) = app.reader.value.selectedHistory?.messages.orEmpty().map { it.text }

    private fun onDisk(text: String): Boolean {
        val needle = String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        return File(original.noBackupFilesDir, "messages_v1").walkTopDown().filter { it.isFile }
            .any { f -> runCatching { String(f.readBytes(), Charsets.ISO_8859_1).contains(needle) }.getOrDefault(false) }
    }

    private fun settledHistory(app: WatchApp) = await(30_000) { app.reader.value.selectedHistory?.pendingReqId == null }

    @Test fun W01_olderPagesShownOnThisWatchAreReadAgainFromItsOwnDiskOfflineAfterAColdStart() {
        val id = "20260101_120100_r124older"
        val all = rows("w124o", 120)
        val app = cold(); listed(app, id)
        app.selectSession(id); idle()
        var request = take(ReaderKind.HISTORY, id, 0)
        serve(app, request, all)
        // Online, every older page is asked for and shown, page by page, down to the oldest row.
        while (texts(app).size < all.size) {
            val asked = request.offset + request.limit
            settledHistory(app)
            app.loadOlder(); idle()
            request = take(ReaderKind.HISTORY, id, asked)
            serve(app, request, all)
        }
        if (texts(app).toSet() != all.map { it.text }.toSet()) throw R124Setup("not every page was shown online: ${texts(app).size}")
        until("the newest page is saved") { original.localStore.getString("reader_bodies_v1")?.contains(all.last().text) == true }
        await(5_000) { onDisk(all.first().text) }
        online = false
        val next = cold(); next.selectSession(id); idle()
        val seen = LinkedHashSet(texts(next))
        repeat(all.size / 20 + 2) {
            settledHistory(next)
            next.loadOlder(); idle()
            settledHistory(next)
            seen += texts(next)
        }
        assertEquals("every message this Watch showed, older pages too, is read again offline from its own disk",
            all.map { it.text }.toSet(), seen.toSet())
    }

    @Test fun W02_olderPagesKeepLoadingPastTheTwoHundredRowsKeptInMemory() {
        val id = "20260101_120200_r124deep"
        val all = rows("w124d", 300)
        val app = cold(); listed(app, id)
        app.selectSession(id); idle()
        val first = take(ReaderKind.HISTORY, id, 0)
        serve(app, first, all)
        val seen = LinkedHashSet(texts(app))
        var asked = first.limit
        repeat(all.size / first.limit + 2) {
            settledHistory(app)
            app.loadOlder(); idle()
            val r = next(ReaderKind.HISTORY, id, asked, 3_000) ?: return@repeat
            serve(app, r, all); seen += texts(app); asked += r.limit
        }
        assertTrue("an older page past the first two hundred rows is asked for (asked up to offset $asked)", asked > 200)
        assertEquals("every row of the conversation was reached", all.map { it.text }.toSet(), seen.toSet())
    }

    @Test fun W03_aRowThePhoneNamedHiddenNeverComesBackFromThisWatchsDisk() {
        val id = "20260101_120300_r124hidden"
        val all = rows("w124h", 21, first = 10L)
        val app = cold(); listed(app, id)
        app.selectSession(id); idle(); serve(app, take(ReaderKind.HISTORY, id, 0), all)
        if (!texts(app).contains("w124h-7")) throw R124Setup("row 17 was not shown first")
        until("the page is saved") { original.localStore.getString("reader_bodies_v1")?.contains("w124h-20") == true }
        // The Phone now names row 17 hidden (an internal notice it can now identify) and shows the rows from 20 up.
        app.refreshSelected(); idle()
        val r = take(ReaderKind.HISTORY, id, 0)
        respond(app, ReaderResponse(r.reqId, ReaderKind.HISTORY, true, scope = namespace, sessionId = id, messages = all.filter { it.rowId >= 20 },
            offset = 0, nextOffset = all.size, hasOlder = false, hidden = listOf(SuppressedRow(17L, "uid-w124h-7"))))
        if (texts(app).contains("w124h-7")) throw R124Setup("the hidden row is still shown on the open screen")
        await(5_000) { !onDisk("w124h-7") }
        online = false
        val next = cold(); next.selectSession(id); idle()
        assertTrue("the hidden row does not come back from this Watch's disk: ${texts(next)}", texts(next).none { it == "w124h-7" })
        assertTrue("the rows around it do", texts(next).contains("w124h-6") && texts(next).contains("w124h-8"))
    }

    @Test fun W04_aPersonQuotingAnInternalNoticeIsKeptOnThisWatchsDisk() {
        val id = "20260101_120400_r124quote"
        val quote = ReaderMessageRow(500L, "user", "r124 I saw this: [Background process completed] build finished", false, "uid-r124-quote")
        val all = rows("w124q", 4, first = 496L).take(4) + quote
        val app = cold(); listed(app, id)
        app.selectSession(id); idle(); serve(app, take(ReaderKind.HISTORY, id, 0), all)
        until("the page is saved") { original.localStore.getString("reader_bodies_v1")?.contains("build finished") == true }
        online = false
        val next = cold(); next.selectSession(id); idle()
        assertTrue("the person's own quote stays: ${texts(next)}", texts(next).contains(quote.text))
    }

    @Test fun W05_aPageReadAskedForBeforeDeletingSavedChatsIsNotShownAfterIt() {
        val id = "20260101_120500_r124fence"
        val all = rows("w124pre", 10)
        val app = cold(); listed(app, id)
        app.selectSession(id); idle(); serve(app, take(ReaderKind.HISTORY, id, 0), all)
        app.refreshSelected(); idle()
        val held = take(ReaderKind.HISTORY, id, 0)
        if (!runBlocking { app.deleteStoredChats() }) throw R124Setup("the delete did not commit")
        idle()
        serve(app, held, all + rows("w124pre-late", 2, first = 1_100L))
        idle()
        assertTrue("rows of a read asked for before the delete are not shown after it: ${texts(app)}", texts(app).none { it.startsWith("w124pre") })
    }

    @Test fun W06_aReadAfterDeletingSavedChatsShowsAndStoresAgain() {
        val id = "20260101_120600_r124again"
        val all = rows("w124again", 6)
        val app = cold(); listed(app, id)
        app.selectSession(id); idle(); serve(app, take(ReaderKind.HISTORY, id, 0), all)
        if (!runBlocking { app.deleteStoredChats() }) throw R124Setup("the delete did not commit")
        idle()
        app.refreshSelected(); idle()
        serve(app, take(ReaderKind.HISTORY, id, 0), all)
        assertTrue("a read after the delete is shown", texts(app).contains("w124again-5"))
        assertTrue("and stored again", await(10_000) { onDisk("w124again-5") })
    }

    companion object {
        private const val PHONE = "phone-node"
        private const val STEP_MS = 10L
    }
}
