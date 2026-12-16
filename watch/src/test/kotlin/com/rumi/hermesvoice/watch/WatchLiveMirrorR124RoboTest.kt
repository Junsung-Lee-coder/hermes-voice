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
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderMessageRow
import com.rumi.hermesvoice.core.watchlink.ReaderRequest
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * R124 (R121 F17, Owner94/95): the Live transcript this Watch showed (the Phone's Live record, read through the fixed Live reader) stays on
 * the Watch's own disk, apart from its ordinary chat store: a cold Watch application object shows it again without the Phone, the
 * Watch's own "Delete saved chats" leaves it, and another Phone account never sees it. Restoring it starts no recording, provider or Live.
 * The real WatchApp reader with a synthetic Phone link (mockk Data Layer, answered here as the Phone would); synthetic rows only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchLiveMirrorR124RoboTest {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class R124Setup(message: String) : IllegalStateException(message)

    private lateinit var original: WatchApp
    private val requests = ConcurrentLinkedQueue<ReaderRequest>()
    private val sentPaths = ConcurrentLinkedQueue<String>()
    @Volatile private var online = true
    private val namespace = "f".repeat(64)
    private val other = "9".repeat(64)
    private val live = (0 until 6).map { i -> ReaderMessageRow(7_000L + i, if (i % 2 == 0) "user" else "assistant", "r124 live mirror words $i", false) }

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

    /** Real time for work already queued on IO threads (no condition to wait for). */
    private fun pauseReal(ms: Long) { await(ms) { false } }

    /** [text] is in some file of this Watch's private no-backup storage (positive presence only). */
    private fun onWatchDisk(text: String): Boolean {
        val needle = String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        return original.noBackupFilesDir.walkTopDown().filter { it.isFile }
            .any { f -> runCatching { String(f.readBytes(), Charsets.ISO_8859_1).contains(needle) }.getOrDefault(false) }
    }

    private fun take(kind: ReaderKind): ReaderRequest {
        var found: ReaderRequest? = null
        await(5_000) { found = requests.firstOrNull { it.kind == kind }; found != null }
        return found?.also { requests.remove(it) } ?: throw R124Setup("no ${kind.wire} request")
    }

    private fun respond(app: WatchApp, response: ReaderResponse) { app.onReaderResponse(PHONE, response.encode()); idle() }

    private fun listed(app: WatchApp, scope: String) {
        app.loadSessions(); idle()
        val r = take(ReaderKind.SESSIONS)
        respond(app, ReaderResponse(r.reqId, ReaderKind.SESSIONS, true, scope = scope, sessions = listOf(ReaderSessionRow("20260101_130000_r124live", "Chat", "chat124", "", 1.0))))
    }

    private fun fixedTexts(app: WatchApp) = app.reader.value.fixed?.history?.messages.orEmpty().map { it.text }

    /** The Live record shown once on this Watch while the Phone answers, then the Phone gone. */
    private fun shownOnceThenOffline() {
        val app = cold(); listed(app, namespace)
        app.openFixedReader(FixedReader.LIVE); idle()
        val r = take(ReaderKind.LIVE)
        respond(app, ReaderResponse(r.reqId, ReaderKind.LIVE, true, scope = namespace, messages = live, offset = 0, nextOffset = live.size, hasOlder = false))
        if (fixedTexts(app) != live.map { it.text }) throw R124Setup("the Live page was not shown: ${fixedTexts(app)}")
        app.closeFixedReader(); idle()
        // Real time for a write the shown page may have queued (bounded; nothing is required of it here).
        await(5_000) { onWatchDisk(live.last().text) }
        pauseReal(300)
        online = false
    }

    @Test fun M01_theLiveTranscriptShownOnThisWatchComesBackFromItsOwnDiskWithoutThePhone() {
        shownOnceThenOffline()
        val next = cold()
        next.openFixedReader(FixedReader.LIVE); idle()
        assertTrue("the Live transcript this Watch showed is back from its own disk without the Phone: ${fixedTexts(next)}",
            await(5_000) { fixedTexts(next) == live.map { it.text } })
        assertFalse("restoring it records nothing", next.talk.value.phase == WatchPhase.RECORDING)
        assertFalse("nor starts Live", next.live.state.value.active)
    }

    @Test fun M02_deletingSavedChatsOnThisWatchKeepsItsLiveTranscript() {
        shownOnceThenOffline()
        val next = cold()
        if (!runBlocking { next.deleteStoredChats() }) throw R124Setup("the delete did not commit")
        idle()
        next.openFixedReader(FixedReader.LIVE); idle()
        assertTrue("the Live transcript is kept by the ordinary delete: ${fixedTexts(next)}", await(5_000) { fixedTexts(next) == live.map { it.text } })
    }

    @Test fun M03_anotherPhoneAccountNeverSeesThisAccountsLiveTranscript() {
        shownOnceThenOffline()
        online = true
        val next = cold(); listed(next, other)
        next.openFixedReader(FixedReader.LIVE); idle()
        pauseReal(500)
        assertTrue("another account sees none of it: ${fixedTexts(next)}", fixedTexts(next).none { it in live.map { row -> row.text } })
        assertEquals("nothing of it is answered for the other account either", 0, fixedTexts(next).count { it.startsWith("r124 live mirror words") })
    }

    companion object {
        private const val PHONE = "phone-node"
        private const val STEP_MS = 10L
    }
}
