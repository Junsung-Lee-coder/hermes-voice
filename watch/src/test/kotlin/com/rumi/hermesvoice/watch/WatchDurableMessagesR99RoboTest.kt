package com.rumi.hermesvoice.watch

import android.content.Context
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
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
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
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
 * R99 (Owner94 Watch reader): every message this Watch showed from the Phone stays on the Watch's own disk without a conversation or size
 * bound, and a cold Watch application object over the same files shows it before the Phone answers. Same synthetic Phone link as
 * [DurableBodiesR10RoboTest]; synthetic rows only.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], shadows = [RecordingVibratorShadow::class])
class WatchDurableMessagesR99RoboTest {
    class R99Setup(message: String) : IllegalStateException(message)

    private lateinit var original: WatchApp
    private val requests = ConcurrentLinkedQueue<ReaderRequest>()
    private val namespace = "b".repeat(64)

    @Before fun setup() {
        original = RuntimeEnvironment.getApplication() as WatchApp
        mockkStatic(Wearable::class)
        val capabilities = mockk<CapabilityClient>()
        val node = mockk<Node>(); every { node.id } returns "phone-node"; every { node.isNearby } returns true
        val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(node)
        every { capabilities.addListener(any<CapabilityClient.OnCapabilityChangedListener>(), any<String>()) } returns Tasks.forResult(null)
        every { capabilities.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (secondArg<String>() == WatchLinkPaths.READER_REQUEST) ReaderRequest.decode(thirdArg<ByteArray>())?.let { requests += it }
            Tasks.forResult(1)
        }
        every { Wearable.getCapabilityClient(any<Context>()) } returns capabilities
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }

    @After fun cleanup() = unmockkAll()

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

    private fun cold() = WatchApp().also {
        ReflectionHelpers.callInstanceMethod<Void>(it, "attach", ClassParameter.from(Context::class.java, original.baseContext)); it.onCreate()
    }

    private fun respond(app: WatchApp, response: ReaderResponse) { app.onReaderResponse("phone-node", response.encode()); idle() }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < end) { idle(); Thread.yield() }
        if (!done()) throw R99Setup("not reached: $what")
    }

    private fun text(n: Int, i: Int) = "w99-$n-$i"

    @Test fun W01_aColdWatchShowsEveryMessageItShowedFromMoreThanFourConversations() {
        val ids = (0 until 6).map { "20260101_12000${it}_r99watch" }
        val app = cold(); app.loadSessions(); idle()
        respond(app, ReaderResponse(requests.last().reqId, ReaderKind.SESSIONS, true, scope = namespace,
            sessions = ids.map { ReaderSessionRow(it, "Body $it", "alias", "", 1.0) }))
        ids.forEachIndexed { n, id ->
            app.selectSession(id); idle()
            val request = requests.last()
            respond(app, ReaderResponse(request.reqId, ReaderKind.HISTORY, true, scope = namespace, sessionId = id,
                messages = (0 until 20).map { ReaderMessageRow(100L + it, if (it % 2 == 0) "user" else "assistant", text(n, it), false) },
                nextOffset = 20, hasOlder = false))
            if (app.reader.value.selectedHistory?.messages?.size != 20) throw R99Setup("conversation $n was not shown")
        }
        until("the last shown conversation is saved") { original.localStore.getString("reader_bodies_v1")?.contains(text(5, 19)) == true }
        idle(); idle()
        ids.forEachIndexed { n, id ->
            val next = cold(); next.selectSession(id); idle()
            assertEquals("every message this Watch showed for conversation $n is back from its disk before the Phone answers",
                (0 until 20).map { text(n, it) }, next.reader.value.selectedHistory?.messages.orEmpty().map { it.text })
        }
    }
}
