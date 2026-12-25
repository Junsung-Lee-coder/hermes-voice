package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.ReaderKind
import com.rumi.hermesvoice.core.watchlink.ReaderResponse
import com.rumi.hermesvoice.core.watchlink.ReaderSessionRow
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * The Watch's one alert slot per conversation, filled by the finals its Phone hands over and by direct alerts, through the real listener
 * service, application, store and NotificationManager. Synthetic data only; the Wear link is a stand-in.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class WatchAlertOrderRoboTest {
    private lateinit var app: WatchApp
    private val account = "a".repeat(64)
    private val session = "20260101_120000_order"
    private val other = "20260101_120001_other"
    private val sent = ConcurrentLinkedQueue<Pair<String, String>>()
    /** The store refuses every record that says this row was shown. */
    @Volatile private var refusePosted: Long? = null
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as WatchApp
        mockkStatic(Wearable::class)
        val node = mockk<Node>(); every { node.id } returns "phone-node"; every { node.isNearby } returns true
        val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(node)
        val capabilities = mockk<CapabilityClient>(); every { capabilities.getCapability(any(), any()) } returns Tasks.forResult(info)
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers { sent += secondArg<String>() to String(thirdArg<ByteArray>()); Tasks.forResult(1) }
        every { Wearable.getCapabilityClient(any<Context>()) } returns capabilities
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        app.applySettings(WatchSettings(watchLiveEnabled = true, privateAudio = false, revision = 100).toJson())
        app.loadSessions(); idle()
        app.onReaderResponse("phone-node", ReaderResponse(app.reader.value.sessions.pendingReqId!!, ReaderKind.SESSIONS, true,
            sessions = listOf(ReaderSessionRow(session, "Order", "order", "", 1.0), ReaderSessionRow(other, "Other", "other", "", 1.0)), scope = account).encode())
        idle()
        mockkObject(app.localStore)
        every { app.localStore.commitString(WatchFinalIntake.KEY, any()) } answers {
            val row = refusePosted?.let { JSONObject(secondArg<String>()).optJSONObject("rows")?.optJSONObject(identity(it)) }
            if (row?.optBoolean("posted") == true) false else callOriginal()
        }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun tearDown() { app.scope.coroutineContext[Job]?.cancel(); unmockkAll() }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    private fun settle() = repeat(12) { idle(); Thread.sleep(25) }
    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!done() && System.nanoTime() < end) { idle(); Thread.sleep(5) }
        assertTrue(what, done())
    }
    private fun allow(on: Boolean) {
        if (on) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS) else shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }
    private fun message(path: String, body: JSONObject) {
        val service = Robolectric.buildService(WatchListenerService::class.java).create()
        val event = mockk<MessageEvent>()
        every { event.path } returns path
        every { event.sourceNodeId } returns "phone-node"
        every { event.data } returns body.toString().toByteArray()
        try { service.get().onMessageReceived(event); settle() } finally { service.destroy() }
    }
    private fun identity(row: Long, id: String = session) = ReceivedConversations.identity(account, id, row, "m$row")
    private fun final(row: Long, direct: String? = null) = JSONObject().put("identity", identity(row)).put("session_id", session)
        .put("row_id", row).put("uid", "m$row").put("final", true).put("quiet", false).put("private_origin", false).put("node", "watch")
        .apply { if (direct != null) put("direct", direct) }
    private fun arrives(row: JSONObject) =
        message("/hv/v1/finals/intake", JSONObject().put("v", 1).put("scope", account).put("finals", JSONArray().put(row)))
    private fun direct(identity: String, id: String = session) =
        message(WatchLinkPaths.REPLY, JSONObject().put("v", 1).put("identity", identity).put("session_id", id))
    private fun shown(id: String = session) = manager.activeNotifications.filter { it.tag == "reply/$id" }.map { it.replyIdentity }
    private fun swipe() = manager.activeNotifications.filter { it.tag == "reply/$session" }.forEach { manager.cancel(it.tag, it.id) }
    private fun saved(row: Long) = JSONObject(app.localStore.getString(WatchFinalIntake.KEY)!!).getJSONObject("rows").getJSONObject(identity(row))
    private fun receipts() = sent.filter { it.first == "/hv/v1/finals/receipt" }.map { JSONObject(it.second) }
    private fun told(row: Long) = receipts().any { r -> r.optJSONArray("posted")?.let { a -> (0 until a.length()).any { a.getString(it) == identity(row) } } == true }

    @Test fun aRefusedDirectAlertNeverReplacesANewerFinal() {
        allow(false)
        direct("turn-1#final"); direct("turn-2#final", other)
        assertTrue(manager.activeNotifications.isEmpty())
        allow(true)
        arrives(final(6))
        direct("turn-1#final"); direct("turn-2#final", other)
        assertEquals(listOf(identity(6)), shown())
        assertEquals("another conversation keeps its own alert", listOf("turn-2#final"), shown(other))
    }

    @Test fun oneAnswerAnnouncedDirectlyDoesNotRingAgainAsItsHistoryRow() {
        direct("turn-1#final")
        assertEquals(listOf("turn-1#final"), shown())
        arrives(final(6, direct = "turn-1#final"))
        assertEquals("the same alert stays", listOf("turn-1#final"), shown())
        waitFor("the Phone is told it is shown") { told(6) }
        arrives(final(7))
        assertEquals("the next answer replaces it", listOf(identity(7)), shown())
    }

    @Test fun aFinalWhoseDirectAlertNeverCameStillRings() {
        arrives(final(6, direct = "turn-lost#final"))
        assertEquals(listOf(identity(6)), shown())
    }

    @Test fun anAlertWhoseRecordWasRefusedDoesNotComeBackAfterASwipe() {
        refusePosted = 6
        arrives(final(6))
        assertEquals(listOf(identity(6)), shown())
        assertFalse(told(6))
        swipe()
        app.onForeground(true); settle()
        assertTrue("shown again while its record is still refused", shown().isEmpty())
        refusePosted = null
        app.onForeground(true)
        waitFor("recorded once the store takes it") { saved(6).getBoolean("posted") && told(6) }
        assertTrue("shown again once it was recorded", shown().isEmpty())
        arrives(final(7))
        assertEquals(listOf(identity(7)), shown())
    }

    @Test fun aWatchThatMayNotShowAlertsTellsItsPhoneOnce() {
        allow(false)
        arrives(final(6)); arrives(final(7))
        assertEquals(1, receipts().count { it.optBoolean("refused") })
        assertTrue("nothing is claimed as shown", receipts().none { (it.optJSONArray("posted")?.length() ?: 0) > 0 })
        allow(true)
        app.onForeground(true)
        waitFor("the newest is shown once allowed") { shown() == listOf(identity(7)) }
        waitFor("and confirmed") { told(7) }
        assertTrue(saved(7).getBoolean("posted"))
    }
}
