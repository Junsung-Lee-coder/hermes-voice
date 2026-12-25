package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.RoutingAlertDelivery
import com.rumi.hermesvoice.core.voice.RoutingAlertState
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertAck
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProactiveWatchFallbackRoboTest : PhoneRoboBase() {
    private val node = "watch-node"
    private val control = "watch-control"
    private lateinit var router: String
    private lateinit var scope: String
    private lateinit var listener: PhoneWatchListenerService
    private val alerts = mutableListOf<ProactiveAlertMessage>()
    private val controlStates = mutableListOf<JSONObject>()

    @Before fun setup() {
        baseSetUp()
        ShadowLog.clear()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        router = runBlocking { app.wiring().core.sessions.ensureRoutingSession().storedSessionId }
        scope = requireNotNull(app.bodyScope())
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true))
        app.laterConsent.enabled = true
        fake.injectRow(router, "user", "old request")
        fake.injectFinalRow(router, "old reply", 1_800_000_000.0, "old")
        val data = mockk<DataClient>()
        every { data.putDataItem(any()) } returns Tasks.forResult(mockk<DataItem>())
        every { Wearable.getDataClient(any<Context>()) } returns data
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (secondArg<String>() == ProactiveAlertMessage.PATH) {
                assertEquals(node, firstArg<String>())
                alerts += requireNotNull(ProactiveAlertMessage.decode(thirdArg()))
            } else if (secondArg<String>() == WatchLinkPaths.LIVE_STATUS) {
                val state = JSONObject(thirdArg<ByteArray>().decodeToString())
                if (state.optInt("v") == 1) controlStates += state
            }
            Tasks.forResult(1)
        }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        app.live.watchRouteFactory = { object : LiveRoute {
            override fun open() = true
            override fun valid() = true
            override fun close() {}
        } }
        app.live.watchTransportFactory = { _, _ -> object : LiveTransport {
            override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
                event("""{"type":"session.started","session":{"id":"synthetic"}}""")
            }
            override fun send(json: String) = true
            override fun mute(muted: Boolean) {}
            override fun output(enabled: Boolean) {}
            override fun silence() {}
            override fun close() {}
        } }
        app.live.admission = { app.live.admitted(it) }
        assertTrue(startWatchLive(node, controlId = control))
        app.live.end(kind = "hangup")
        settle()
        assertTrue(app.live.canReopenWatch(node))
        listener = Robolectric.setupService(PhoneWatchListenerService::class.java)
    }

    @After fun teardown() {
        if (::listener.isInitialized) listener.onDestroy()
        app.proactiveFollow.stop()
        app.live.end(kind = "signout")
        settle()
        baseTearDown()
    }

    private fun logs() = ShadowLog.getLogsForTag("HermesProactive").map { it.msg }
    private fun pending() = RoutingAlertState(app.localStore).pending(scope, router)

    private fun reply(text: String, uid: String) {
        fake.injectRow(router, "user", "foreign request")
        fake.injectFinalRow(router, text, 1_800_000_000.0, uid)
    }

    private fun refuseLive() {
        // Leave foreground admission pending so the old control must survive the
        // initial automatic state publication, just as on a slow real device.
        app.live.admission = {}
        controlStates.clear()
        app.replyInput.voiceAccepted(scope, app.outputHandoff.outputDevice(VoiceOrigin.WATCH, node))
        assertTrue(await { app.proactiveFollow.baselineReady })
        reply("Watch Live report", "report")
        assertTrue(await(15_000) { app.live.active && app.live.automaticCall })
        assertTrue(app.live.owesTo(VoiceOrigin.WATCH, node))
        assertFalse(app.live.owesTo(VoiceOrigin.WATCH, "other-watch"))
        assertFalse(app.live.owesTo(VoiceOrigin.PHONE, null))
        assertTrue(await { controlStates.any { it.optString("id") == control &&
            !it.optBoolean("active") && it.optBoolean("owes") && it.optString("end_reason").isEmpty() } })
        // No other node or stale control can end the pending admission.
        fun lost(id: String) = JSONObject().put("v", 1).put("id", id).put("op", "lost").toString().toByteArray()
        app.liveWatch.receive("other-watch", lost(control))
        app.liveWatch.receive(node, lost("stale-control"))
        settle()
        assertTrue(app.live.active && app.live.automaticCall)
        assertTrue(alerts.isEmpty())
        // The Watch's real control-loss message refuses the automatic reopen.
        app.liveWatch.receive(node, lost(control))
        assertTrue(await(15_000) { alerts.isNotEmpty() && !app.live.active })
    }

    private fun ack(alert: ProactiveAlertMessage) = ProactiveAlertAck(alert.identity, alert.scope,
        alert.bodyScope, alert.attempt, true)

    private fun deliver(receipt: ProactiveAlertAck, source: String = node) {
        val event = mockk<MessageEvent>()
        every { event.path } returns ProactiveAlertMessage.ACK_PATH
        every { event.sourceNodeId } returns source
        every { event.data } returns receipt.encode()
        listener.onMessageReceived(event)
    }

    @Test fun refusedLiveFallsBackToWatchAndMatchingAckSettlesExactlyOnce() {
        val intent = Intent("com.google.android.gms.wearable.MESSAGE_RECEIVED").setPackage(app.packageName)
            .setData(Uri.parse("wear://$node${ProactiveAlertMessage.ACK_PATH}"))
        assertTrue(app.packageManager.queryIntentServices(intent, 0).any {
            it.serviceInfo.name == PhoneWatchListenerService::class.java.name
        })
        refuseLive()
        val alert = alerts.single()
        val receipt = ack(alert)
        assertEquals(alert.attempt, pending().single().notificationAttempt)
        deliver(receipt, "other-watch")
        deliver(receipt.copy(attempt = java.util.UUID.randomUUID().toString()))
        deliver(receipt.copy(bodyScope = "f".repeat(64)))
        settle()
        assertEquals(1, pending().size)
        deliver(receipt)
        deliver(receipt)
        assertTrue(await { pending().isEmpty() })
        deliver(receipt)
        settle()
        assertEquals(1, alerts.size)
        assertEquals(1, logs().count { it == "proactive_watch_ack row_id=${alert.rowId}" })
        assertEquals(1, logs().count { it == "proactive_settlement row_id=${alert.rowId}" })
        assertEquals(1, logs().count { it == "proactive_delivery device=watch mode=live outcome=notified row_id=${alert.rowId}" })
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.none { it.tag == alert.identity })
    }

    @Test fun lostAckBacksOffAndCapsDurableSendsWhileLateAckStillSettles() {
        refuseLive()
        val first = alerts.single()
        val firstOffer = pending().single()
        assertEquals(1, firstOffer.watchNotificationSends)
        assertTrue(firstOffer.watchNotificationRetryAt > app.proactiveFollow.wallNow())
        assertTrue(await(20_000) { alerts.size == 2 })
        val secondOffer = pending().single()
        assertEquals(2, secondOffer.watchNotificationSends)
        assertTrue(secondOffer.watchNotificationRetryAt > firstOffer.watchNotificationRetryAt)
        assertTrue(await(25_000) { alerts.size == RoutingAlertDelivery.MAX_WATCH_NOTIFICATION_SENDS })
        val capped = pending().single()
        assertFalse(capped.watchNotificationReady(Long.MAX_VALUE))
        assertTrue(alerts.all { it.attempt == first.attempt && it.identity == first.identity })
        assertTrue(await { logs().count { it == "proactive_failure reason=watch_ack_timeout row_id=${first.rowId}" } == 3 })
        // A later pending row can make progress despite the exhausted first row.
        reply("Another Watch report", "another")
        assertTrue(await(15_000) { alerts.any { it.rowId != first.rowId } })
        val other = alerts.first { it.rowId != first.rowId }
        deliver(ack(other))
        assertTrue(await { pending().singleOrNull()?.row?.rowId == first.rowId })
        assertEquals(3, alerts.count { it.rowId == first.rowId })
        assertEquals(capped, pending().single())
        deliver(ack(first))
        deliver(ack(first))
        assertTrue(await { pending().isEmpty() })
        assertEquals(1, logs().count { it == "proactive_watch_ack row_id=${first.rowId}" })
        assertEquals(1, logs().count { it == "proactive_settlement row_id=${first.rowId}" })
    }
}
