package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.AudioDeviceInfo
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.HeadsetDevices
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.RecordingCommand
import com.rumi.hermesvoice.core.live.WatchDirectLive
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import java.util.concurrent.ConcurrentLinkedQueue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Watch decided by itself that a late reply's media has no microphone, and the Phone holds that call. Real: the DEFAULT Watch transports (direct and paired relay), the Watch control, the
 * controller, the real resident service and its notification, Talk, the headset command and the foreground wake collector. Simulated: the Watch's packets, the Data Layer, the Phone call's peer.
 * The two apps share no process: the report's bytes here are the literal form R22WatchPendingWakeReportRoboTest pins on what the real Watch runtime emits.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R22WatchOutputOnlyReportRoboTest : PhoneRoboBase() {
    private class Setup(message: String) : IllegalStateException(message)
    private val packets = ConcurrentLinkedQueue<WatchLiveWire.Packet>()
    private val states = ConcurrentLinkedQueue<JSONObject>()
    private var open: WatchLiveWire.Packet? = null
    private var seq = 0L
    private var controls = 0
    private val watch = VoiceOrigin.WATCH
    private val phone = VoiceOrigin.PHONE

    @Before fun setup() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60, lateReplyLiveMic = true))
        val n = mockk<Node>(); every { n.id } returns "watch-node"; val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(n)
        val caps = mockk<CapabilityClient>(); every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers {
            val bytes = thirdArg<ByteArray>(); val parsed = WatchLiveWire.parse(bytes)
            if (parsed != null) packets += parsed else runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()?.takeIf { it.optInt("v") == 1 }?.let { states += it }
            Tasks.forResult(1)
        }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        every { Wearable.getChannelClient(any<Context>()) } returns mockk<ChannelClient>(relaxed = true)
        // The Phone's own next call, when the test gets that far: a stand-in peer.
        app.live.transportFactory = { object : LiveTransport {
            override suspend fun connect(history: JSONArray, event: (String) -> Unit) { event("{\"type\":\"session.started\",\"session\":{\"id\":\"phone\"}}") }
            override fun send(json: String) = true
            override fun mute(muted: Boolean) {}
            override fun output(enabled: Boolean) {}
            override fun silence() {}
            override fun close() {}
        } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        conversation("alpha")
    }
    @After fun cleanup() { app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); baseTearDown() }

    /** The simulated Watch pings as a real direct Watch does, so the Phone's 5 s lease does not end the call during a wait. */
    private var pumps = 0
    private var pinging = true
    override fun pump() {
        super.pump()
        val p = open ?: return
        if (pinging && app.live.active && app.live.callIdentity() == p.media && ++pumps % 10 == 0) app.liveWatch.receive("watch-node", WatchLiveWire.packet(p.id, p.media, p.epoch, ++seq, "ping", ""))
    }
    private fun control(direct: Boolean, op: String, extra: JSONObject.() -> Unit = {}) =
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", op).put("probe", "p").apply { if (op == "start" && direct) put("direct", true) }.apply(extra).toString().toByteArray())
    private fun opened(): WatchLiveWire.Packet {
        if (!await(12_000) { packets.any { it.op == "open" } }) throw Setup("the Phone opened no media for this Watch call: ${app.live.state.value.status}")
        seq = 0
        return packets.last { it.op == "open" }.also { open = it }
    }
    /** This Watch's control exists (its Talk, hung up) and a late reply's automatic call reopens it, with the opt-in ON: the Phone holds it as non-silent. */
    private fun automatic(direct: Boolean = true) {
        controls++
        control(direct, "start"); opened()
        control(direct, "end") { put("hangup", true) }
        if (!await { !app.live.active }) throw Setup("the Talk did not hang up")
        packets.clear()
        if (!app.live.resumeFromIdle(null, watch, "watch-node")) throw Setup("the automatic call was refused: ${app.live.state.value.status}")
        val p = opened()
        val body = JSONObject(p.body)
        if (body.optBoolean("listen_only") || app.live.state.value.listenOnly) throw Setup("the Phone itself declared output only")
        if (body.optBoolean(WatchDirectLive.OPEN) != direct || body.optBoolean("relay") == direct) throw Setup("the wrong real transport was chosen: ${p.body}")
    }
    /** The exact form the real Watch runtime emits. */
    private fun emitted(id: String, media: String, epoch: String, at: Long) =
        """{"v":2,"id":"$id","media":"$media","epoch":"$epoch","seq":$at,"op":"listen_only","body":""}""".toByteArray(Charsets.UTF_8)
    private fun report(media: String? = null, node: String = "watch-node", at: Long = ++seq) {
        val p = open!!; app.liveWatch.receive(node, emitted(p.id, media ?: p.media, p.epoch, at))
        settle()
    }
    /** Each wrong field alone, at sequence 1, then the valid report at that same sequence: the foreign packet changes nothing and consumes nothing. */
    private fun foreignThenValid(direct: Boolean, foreign: (WatchLiveWire.Packet) -> Pair<String, ByteArray>) {
        app.live.admission = { app.live.admitted(it) }
        automatic(direct); pinging = false
        val p = open!!
        val (node, bytes) = foreign(p)
        app.liveWatch.receive(node, bytes); settle()
        assertFalse("a foreign report changes nothing", app.live.state.value.listenOnly)
        if (!app.live.active || app.live.callIdentity() != p.media) throw Setup("the call did not survive: ${app.live.state.value.status}")
        app.liveWatch.receive("watch-node", emitted(p.id, p.media, p.epoch, 1)); settle()
        assertTrue("the valid report at the same sequence acts", app.live.state.value.listenOnly)
    }
    private fun repeatedThenNext(direct: Boolean) {
        app.live.admission = { app.live.admitted(it) }
        automatic(direct); pinging = false
        val p = open!!
        app.liveWatch.receive("watch-node", WatchLiveWire.packet(p.id, p.media, p.epoch, 1, "ping", "")); settle()
        app.liveWatch.receive("watch-node", emitted(p.id, p.media, p.epoch, 1)); settle()
        assertFalse("a repeated sequence is ignored", app.live.state.value.listenOnly)
        app.liveWatch.receive("watch-node", emitted(p.id, p.media, p.epoch, 2)); settle()
        assertTrue("the next sequence acts", app.live.state.value.listenOnly)
        val s = app.live.state.value
        app.liveWatch.receive("watch-node", emitted(p.id, p.media, p.epoch, 3)); settle()
        assertEquals("it acts once", s, app.live.state.value)
    }
    private fun gapEndsTheCall(direct: Boolean) {
        app.live.admission = { app.live.admitted(it) }
        automatic(direct); pinging = false
        val p = open!!
        app.liveWatch.receive("watch-node", emitted(p.id, p.media, p.epoch, 5))
        assertTrue("a lost sequence ends the call as before, with no reconnect", await { !app.live.active })
    }
    private fun resident() = Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, false)).create().startCommand(0, 1).get()
    private fun notificationText(): String { val n = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(48); assertNotNull(n); return n.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
    private fun headsetConnected() {
        val devices = object : HeadsetDevices {
            override fun outputs() = listOf(AudioEndpoint(901, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "earbud"))
            override fun inputs() = emptyList<AudioEndpoint>()
            override fun watch(onChange: () -> Unit) = AutoCloseable { }
        }
        app.settings.useHeadset = true
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }.set(app, lazyOf(HeadsetPolicy({ app.settings.useHeadset }, devices)))
    }

    private fun stateFollowsTheReport(direct: Boolean) {
        app.live.admission = { app.live.admitted(it) }
        automatic(direct); report()
        val s = app.live.state.value
        assertTrue("the Phone's state follows the Watch's report", s.listenOnly)
        assertFalse(s.inputActive)
        assertTrue(s.status, s.status.contains("microphone off"))
        assertTrue("still that call", s.active); assertEquals(watch, s.origin)
    }
    @Test fun R2202_aDirectWatchsReportSetsPhoneStateAndStatus() = stateFollowsTheReport(true)
    @Test fun R2202_aRelayWatchsReportSetsPhoneStateAndStatus() = stateFollowsTheReport(false)
    @Test fun R2202_thePhoneDoesNotOverwriteTheWatchsStatusWithAMicrophoneClaim() {
        app.live.admission = { app.live.admitted(it) }
        automatic(); report()
        assertTrue("the newest state told to the Watch says microphone off: ${states.lastOrNull()}", await { states.lastOrNull()?.optString("status")?.contains("microphone off") == true })
        assertEquals(false, states.last().optBoolean("listening"))
    }
    @Test fun R2202_theNotificationFollowsTheReport() {
        resident()
        automatic()
        assertTrue("before the report the Phone's words name the Watch microphone: ${notificationText()}", notificationText().contains("Watch microphone"))
        report()
        assertTrue(notificationText(), notificationText().contains("microphone off"))
        assertFalse(notificationText(), notificationText().contains("Watch microphone"))
    }
    @Test fun R2202_phoneTalkIsNotHeldByAWatchThatHasNoMicrophone() {
        app.live.admission = { app.live.admitted(it) }
        automatic(); report()
        assertNull("no refusal", app.manualCapture.toggle())
        assertTrue(await(12_000) { app.live.state.value.ready && app.live.state.value.origin == phone && !app.live.state.value.listenOnly })
        assertTrue("its own microphone", app.phoneMic.occupied)
    }
    @Test fun R2202_aHeadsetStartIsNotRefusedByAWatchThatHasNoMicrophone() {
        app.live.admission = { app.live.admitted(it) }
        headsetConnected(); automatic(direct = false); report()
        assertEquals(HeadsetOutcome.STARTED, app.manualCapture.onHeadsetCommand(RecordingCommand.START))
        assertTrue(await(12_000) { app.live.state.value.origin == phone && !app.live.state.value.listenOnly })
    }
    @Test fun R2202_theForegroundWakeTreatsItAsTheSpeakerAfterTheReport() {
        app.live.admission = { app.live.admitted(it) }
        controller = Robolectric.buildActivity(MainActivity::class.java).create(); idle(300)
        val foreground = MainActivity::class.java.getDeclaredField("phoneWake").apply { isAccessible = true }.get(controller!!.get()) as PhoneWakeController
        mockkObject(foreground.wake)
        automatic(); report()
        assertTrue("the collector moved to the speaker state", await { runCatching { verify(atLeast = 1) { foreground.wake.onPlaybackBusy() } }.isSuccess })
    }

    private fun wrongNode(p: WatchLiveWire.Packet) = "another-node" to emitted(p.id, p.media, p.epoch, 1)
    private fun wrongControl(p: WatchLiveWire.Packet) = "watch-node" to emitted("another-control", p.media, p.epoch, 1)
    private fun wrongMedia(p: WatchLiveWire.Packet) = "watch-node" to emitted(p.id, "another-media", p.epoch, 1)
    private fun wrongEpoch(p: WatchLiveWire.Packet) = "watch-node" to emitted(p.id, p.media, "another-epoch", 1)
    @Test fun R2202_directWrongNodeConsumesNothing() = foreignThenValid(true, ::wrongNode)
    @Test fun R2202_directWrongControlConsumesNothing() = foreignThenValid(true, ::wrongControl)
    @Test fun R2202_directWrongMediaConsumesNothing() = foreignThenValid(true, ::wrongMedia)
    @Test fun R2202_directWrongEpochConsumesNothing() = foreignThenValid(true, ::wrongEpoch)
    @Test fun R2202_relayWrongNodeConsumesNothing() = foreignThenValid(false, ::wrongNode)
    @Test fun R2202_relayWrongControlConsumesNothing() = foreignThenValid(false, ::wrongControl)
    @Test fun R2202_relayWrongMediaConsumesNothing() = foreignThenValid(false, ::wrongMedia)
    @Test fun R2202_relayWrongEpochConsumesNothing() = foreignThenValid(false, ::wrongEpoch)
    @Test fun R2202_directRepeatedSequenceIsIgnoredAndTheNextActsOnce() = repeatedThenNext(true)
    @Test fun R2202_relayRepeatedSequenceIsIgnoredAndTheNextActsOnce() = repeatedThenNext(false)
    @Test fun G_aDirectSequenceGapEndsTheCall() = gapEndsTheCall(true)
    @Test fun G_aRelaySequenceGapEndsTheCall() = gapEndsTheCall(false)

    // What the report may not do.
    @Test fun G_aDeliberateRelayCallIgnoresAReport() {
        app.live.admission = { app.live.admitted(it) }
        controls++
        control(false, "start"); opened()
        report()
        assertFalse("only an automatic call can yield", app.live.state.value.listenOnly)
        assertEquals(watch, app.live.state.value.origin); assertTrue(app.live.active)
    }
    @Test fun G_aDeliberateWatchCallIgnoresAReportAndKeepsItsMicrophoneAndHold() {
        app.live.admission = { app.live.admitted(it) }
        controls++
        control(true, "start"); opened()
        report()
        assertFalse("only an automatic call can yield", app.live.state.value.listenOnly)
        assertNotNull("Talk still refuses a Watch call with its microphone", app.manualCapture.toggle())
        assertEquals(watch, app.live.state.value.origin); assertTrue(app.live.active)
    }
    @Test fun G_aReportForAnotherMediaOrNodeChangesNothing() {
        app.live.admission = { app.live.admitted(it) }
        automatic()
        report(media = "another-media", at = 1)
        report(node = "another-node", at = 1)
        assertFalse(app.live.state.value.listenOnly)
        assertTrue("the real sequence still holds", app.live.active)
    }
    @Test fun G_withoutAReportTheOptInCallStillSaysTheWatchMicrophone() {
        resident()
        automatic()
        settle()
        assertTrue(notificationText(), notificationText().contains("Watch microphone"))
        assertFalse(app.live.state.value.listenOnly)
    }
    @Test fun G_thePhonesMicrophoneIsNeverTakenByTheReport() {
        app.live.admission = { app.live.admitted(it) }
        automatic(); report()
        assertFalse(app.phoneMic.occupied)
    }
}
