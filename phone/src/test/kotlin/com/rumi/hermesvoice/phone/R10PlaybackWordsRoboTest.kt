package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import io.mockk.every
import io.mockk.mockk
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The opt-in going off during its own call, through the real settings caller and service; and a Watch's Talk meeting this Phone's output-only playback. Simulated: the provider peer and the Data Layer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R10PlaybackWordsRoboTest : PhoneRoboBase() {
    private var connects = 0
    private fun media() = object : LiveTransport {
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { connects++; event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String) = true
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
    }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.live.transportFactory = { media() }
        app.live.watchTransportFactory = { _, _ -> media() }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
        val messages = mockk<MessageClient>(); every { messages.sendMessage(any(), any(), any()) } returns Tasks.forResult(1)
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() { app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); baseTearDown() }
    private fun text(): String = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(48).extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test fun R12_theOptInGoingOffDuringItsCallChangesTheNotificationsWords() {
        app.settings.saveWatchSettings(app.settings.watchSettings().copy(lateReplyLiveMic = true))
        Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, true)).create().startCommand(0, 1)
        conversation("alpha")
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue(await(12_000) { app.live.state.value.ready }); assertFalse("the opt-in listens", app.live.state.value.listenOnly)
        PhoneViewModel(app).updateWatch(app.settings.watchSettings().copy(lateReplyLiveMic = false)); settle()
        assertTrue(app.live.state.value.listenOnly)
        assertTrue(text(), text().contains("microphone off"))
    }
    @Test fun G_watchTalkDuringAPhoneOutputOnlyPlaybackStartsTheWatchsOwnCall() {
        app.live.admission = { app.live.admitted(it) }
        conversation("alpha")
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue(await(12_000) { app.live.state.value.ready }); assertTrue(app.live.state.value.listenOnly)
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-1").put("op", "start").put("probe", "p").toString().toByteArray())
        assertTrue(await(12_000) { app.live.state.value.ready && app.live.state.value.origin == VoiceOrigin.WATCH && !app.live.state.value.listenOnly })
        assertEquals(2, connects); assertFalse("no Phone microphone for it", app.phoneMic.occupied)
    }
}
