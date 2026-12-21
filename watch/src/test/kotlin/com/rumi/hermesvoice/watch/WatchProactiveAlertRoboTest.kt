package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.watchlink.LiveAccountItem
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertAck
import com.rumi.hermesvoice.core.watchlink.ProactiveAlertMessage
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchProactiveAlertRoboTest {
    private lateinit var watch: WatchApp
    private lateinit var manager: NotificationManager
    private lateinit var caps: CapabilityClient
    private lateinit var info: CapabilityInfo
    private lateinit var map: DataMap
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val receipts = mutableListOf<ProactiveAlertAck>()
    private val playbackReceipts = mutableListOf<com.rumi.hermesvoice.core.watchlink.PlayedAck>()
    private lateinit var dataClient: DataClient
    private lateinit var dataBuffer: DataItemBuffer

    @Before fun setup() {
        watch = RuntimeEnvironment.getApplication() as WatchApp
        manager = watch.getSystemService(NotificationManager::class.java)
        shadowOf(watch).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        mockkStatic(Wearable::class, DataMapItem::class)
        val node = mockk<Node>()
        every { node.id } returns "phone"
        every { node.isNearby } returns true
        info = mockk()
        every { info.nodes } returns setOf(node)
        caps = mockk(relaxed = true)
        every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        val item = mockk<DataItem>()
        every { item.uri } returns Uri.parse("wear://phone${WatchLinkPaths.LIVE_ACCOUNT}")
        map = DataMap()
        val mapped = mockk<DataMapItem>()
        every { mapped.dataMap } returns map
        every { DataMapItem.fromDataItem(item) } returns mapped
        val buffer = mockk<DataItemBuffer>(relaxed = true)
        every { buffer.iterator() } answers { mutableListOf(item).iterator() }
        dataBuffer = buffer
        dataClient = mockk<DataClient>()
        every { dataClient.getDataItems(any<Uri>()) } returns Tasks.forResult(buffer)
        every { Wearable.getDataClient(any<Context>()) } returns dataClient
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            if (secondArg<String>() == ProactiveAlertMessage.ACK_PATH)
                receipts += requireNotNull(ProactiveAlertAck.decode(thirdArg()))
            if (secondArg<String>() == WatchLinkPaths.PLAYED)
                playbackReceipts += requireNotNull(com.rumi.hermesvoice.core.watchlink.PlayedAck.decode(thirdArg()))
            Tasks.forResult(1)
        }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        retained(LiveAccountItem(true, 1, a, b))
    }

    @After fun cleanup() {
        watch.scope.cancel()
        unmockkAll()
    }

    private fun retained(item: LiveAccountItem) = map.putString("json", item.toJson())
    private fun alert(row: Long = 1) = ProactiveAlertMessage(ReplyAlert.identityOf("router-$row", "proactive"),
        a, "body $row", true, b, row, java.util.UUID.randomUUID().toString())
    private fun receive(message: ProactiveAlertMessage) = runBlocking { watch.onProactiveAlert("phone", message.encode()) }
    private fun apply(item: LiveAccountItem) = runBlocking { watch.applyLiveAccountFrom("phone", item.toJson()) }

    @Test fun ordinarySignOutAppliesWithLookupAndCommitFailure() {
        assertTrue(apply(LiveAccountItem(true, 1)))
        every { caps.getCapability(any(), any()) } returns Tasks.forException(IllegalStateException("capability missing"))
        mockkObject(watch.localStore)
        var fail = true
        every { watch.localStore.commitString("live_account_v1", any()) } answers { if (fail) false else callOriginal() }
        val out = LiveAccountItem(false, 2)
        assertFalse(apply(out))
        assertFalse(watch.phoneSignedIn)
        assertTrue(manager.activeNotifications.isEmpty())
        fail = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertFalse(LiveAccountItem.parse(watch.localStore.getString("live_account_v1")!!)!!.signedIn)
        assertFalse(apply(LiveAccountItem(true, 1)))
        assertFalse(watch.phoneSignedIn)
    }

    @Test fun fetchedAuthorityMustPassSecondLookupAndMalformedItemRefused() {
        val first = alert()
        receive(first)
        assertTrue(receipts.single().presented)
        retained(LiveAccountItem(true, 2, a, "c".repeat(64)))
        every { caps.getCapability(any(), any()) } returnsMany listOf(Tasks.forResult(info),
            Tasks.forException<CapabilityInfo>(IllegalStateException("lookup failed")))
        receive(alert(2))
        assertFalse(receipts.last().presented)
        assertEquals(1, manager.activeNotifications.size)
        every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        map.putString("json", "malformed")
        receive(alert(3))
        assertFalse(receipts.last().presented)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun sameScopeHydrationAndFailedLedgerCommitDoNotRepost() {
        val first = alert()
        mockkObject(watch.localStore)
        var fail = true
        every { watch.localStore.commitString("reply_alert_ledger_v1", any()) } answers { if (fail) false else callOriginal() }
        receive(first)
        assertTrue(receipts.isEmpty())
        assertEquals(1, manager.activeNotifications.size)
        fail = false
        receive(first)
        assertTrue(receipts.single().presented)
        // Restore account authority from the exact same durable record, as on restart.
        WatchApp::class.java.getDeclaredField("accountLoaded").apply { isAccessible = true }.setBoolean(watch, false)
        WatchApp::class.java.getDeclaredField("retainedAccount").apply { isAccessible = true }.set(watch, null)
        WatchApp::class.java.getDeclaredField("replyLedger\$delegate").apply { isAccessible = true }
            .set(watch, lazyOf(com.rumi.hermesvoice.core.notify.ReplyAlertLedger(watch.localStore)))
        receive(first)
        receive(alert(2))
        assertTrue(receipts.all { it.presented })
        assertEquals(2, manager.activeNotifications.size)
    }

    @Test fun permissionRefusalIsDurableForAttemptAndNewAttemptCanPost() {
        val message = alert()
        shadowOf(watch).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        receive(message)
        assertFalse(receipts.single().presented)
        shadowOf(watch).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        receive(message)
        assertFalse(receipts.last().presented)
        assertTrue(manager.activeNotifications.isEmpty())
        receive(message.copy(attempt = java.util.UUID.randomUUID().toString()))
        assertTrue(receipts.last().presented)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun permissionRevokedAtSecondCheckFencesAttempt() {
        val message = alert()
        val notifier = (WatchApp::class.java.getDeclaredField("replyNotifier\$delegate").apply { isAccessible = true }
            .get(watch) as Lazy<*>).value as WatchReplyAlertNotifier
        mockkObject(notifier)
        every { notifier.canShowProactive(any()) } answers {
            callOriginal().also { shadowOf(watch).denyPermissions(Manifest.permission.POST_NOTIFICATIONS) }
        }
        receive(message)
        assertFalse(receipts.single().presented)
        unmockkObject(notifier)
        shadowOf(watch).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        receive(message)
        assertFalse(receipts.last().presented)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun scopedPhoneStopDuringRetainedAccountReadFencesLateAudio() {
        assertTrue(apply(LiveAccountItem(true, 1, a, b)))
        val request = com.rumi.hermesvoice.core.watchlink.PlayRequest("proactive-stopped", 1, "final", "audio/wav",
            byteArrayOf(1), later = true, proactiveBodyScope = b, proactiveGeneration = 1)
        val accountRead = com.google.android.gms.tasks.TaskCompletionSource<DataItemBuffer>()
        every { dataClient.getDataItems(any<Uri>()) } returns accountRead.task
        watch.playReceived(request, "phone", watch.playbackStopGeneration)
        shadowOf(Looper.getMainLooper()).idle()
        verify { dataClient.getDataItems(any<Uri>()) }
        val listener = org.robolectric.Robolectric.buildService(WatchListenerService::class.java).create().get()
        val stop = mockk<MessageEvent>()
        every { stop.path } returns WatchLinkPaths.STOP
        every { stop.sourceNodeId } returns "phone"
        every { stop.data } returns com.rumi.hermesvoice.core.watchlink.TurnStateMessage(request.turnId, "stopped", "", false,
            proactiveBodyScope = b, proactiveGeneration = 1).encode()
        listener.onMessageReceived(stop)
        shadowOf(Looper.getMainLooper()).idle()
        accountRead.setResult(dataBuffer)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(playbackReceipts.single().noEffect)
        assertEquals(request.turnId, playbackReceipts.single().turnId)
        val player = WatchApp::class.java.getDeclaredField("player").apply { isAccessible = true }
        assertNull(player.get(watch))
        watch.playReceived(request, "phone", watch.playbackStopGeneration)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(playbackReceipts.last().noEffect)
        assertNull(player.get(watch))
        listener.onDestroy()
    }

    @Test fun signOutCancellationFailureRetriesAndOlderItemCannotRestoreAuthority() {
        receive(alert())
        val notifier = (WatchApp::class.java.getDeclaredField("replyNotifier\$delegate").apply { isAccessible = true }
            .get(watch) as Lazy<*>).value as WatchReplyAlertNotifier
        mockkObject(notifier)
        var fail = true
        every { notifier.dismissProactive() } answers { if (fail) false else callOriginal() }
        assertFalse(apply(LiveAccountItem(false, 2)))
        assertFalse(watch.phoneSignedIn)
        assertEquals(1, manager.activeNotifications.size)
        assertFalse(apply(LiveAccountItem(true, 1, a, b)))
        fail = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(manager.activeNotifications.isEmpty())
        assertFalse(watch.phoneSignedIn)
    }

    @Test fun revokedScopedPlaybackCannotStartAfterChannelReadOrPreparation() {
        val request = com.rumi.hermesvoice.core.watchlink.PlayRequest("proactive-audio", 1, "final", "audio/wav",
            byteArrayOf(1), later = true, proactiveBodyScope = b, proactiveGeneration = 1)
        val decoded = com.rumi.hermesvoice.core.watchlink.PlayRequest.fromFrame(request.toFrame())
        assertEquals(b, decoded.proactiveBodyScope)
        assertEquals(1L, decoded.proactiveGeneration)
        val prepared = slot<android.media.MediaPlayer.OnPreparedListener>()
        mockkConstructor(android.media.MediaPlayer::class)
        every { anyConstructed<android.media.MediaPlayer>().setAudioAttributes(any()) } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().setWakeMode(any(), any()) } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().setOnCompletionListener(any()) } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().setOnErrorListener(any()) } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().setOnPreparedListener(capture(prepared)) } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().setDataSource(any<String>()) } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().prepareAsync() } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().start() } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().stop() } returns Unit
        every { anyConstructed<android.media.MediaPlayer>().release() } returns Unit
        shadowOf(watch.getSystemService(android.media.AudioManager::class.java))
            .setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        watch.playReceived(decoded, "phone", watch.playbackStopGeneration)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(prepared.isCaptured)
        val player = WatchApp::class.java.getDeclaredField("player").apply { isAccessible = true }
        val old = player.get(watch) as android.media.MediaPlayer
        retained(LiveAccountItem(false, 2))
        apply(LiveAccountItem(false, 2))
        prepared.captured.onPrepared(old)
        verify(exactly = 0) { anyConstructed<android.media.MediaPlayer>().start() }
        retained(LiveAccountItem(true, 3, a, "c".repeat(64)))
        watch.playReceived(decoded, "phone", watch.playbackStopGeneration)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(player.get(watch))
    }

    @Test fun silentProactiveAlertKeepsTextAndNeverBridgesToPhone() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        WatchReplyAlertNotifier.createChannel(app)
        val notifier = WatchReplyAlertNotifier(app)
        assertTrue(notifier.showProactive("row#proactive", "Actual message", true))
        val manager = app.getSystemService(NotificationManager::class.java)
        val notification = manager.activeNotifications.single().notification
        assertEquals("Actual message", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertNull(notification.sound)
        assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
        notifier.dismissProactive()
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
