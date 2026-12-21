package com.rumi.hermesvoice.watch

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.live.WatchRelayAudio
import io.mockk.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * R146 F1, producer half of a cross-module pair. The actual Watch application owner, coordinator and DEFAULT WatchChannelMedia,
 * composed from the R37/R34/R36 leaves exactly as WatchLivePublicMediaR144RoboTest composes them, record every byte the real uplink
 * writer put on the Channel across a -2/-3 interruption. Each case prints ONE R146_RESUME_WIRE_<CASE>_BASE64 marker; the native
 * runner exports it unchanged (r146-resume-wire-<case>.json) to PhoneRelayResumeWireR146RoboTest, which feeds the bytes through the
 * production Phone WatchLiveTransport.receiveAudio -> WatchRelayInput -> pinned ADM fill. These producers state only Watch-local
 * facts that hold before and after the repair; the Phone acceptance contract is asserted by the consumer, never here.
 * The paired Phone, OS audio and provider remain synthetic leaves: this is not physical audibility or link evidence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchRelayResumeWireR146RoboTest {
    private class Setup(message: String) : IllegalStateException(message)
    private lateinit var r34: WatchLiveRuntimeEndR34RoboTest
    private lateinit var r37: WatchLiveTransitionWakeR37RoboTest
    private lateinit var r36: WatchLiveRouteLossR36RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(f: Any, name: String): T = f.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(f) as T
    private fun call(f: Any, name: String) { f.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(f) }
    private val app: WatchApp get() = field(r37, "app")
    private val sent: ConcurrentLinkedQueue<Pair<String, ByteArray>> get() = field(r37, "sent")
    private val uplink: ByteArrayOutputStream get() = field(r34, "uplink")
    private val permits: Semaphore get() = field(r34, "permits")
    /** R34's recorder leaf copies this array on every read; only its contents change, after the interruption settled. */
    private val microphone: ByteArray get() = field(r34, "microphone")
    private var id = ""; private var seq = 0L
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun await(done: () -> Boolean): Boolean {
        val until = System.nanoTime() + 8_000_000_000L
        while (!done() && System.nanoTime() < until) { idle(20); Thread.sleep(10) }
        return done()
    }
    private fun controls() = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }.mapNotNull { runCatching { JSONObject(String(it.second)) }.getOrNull() }.filter { it.optInt("v") == 1 && it.optString("op") == "start" }
    private fun packets(op: String) = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }.mapNotNull { WatchLiveWire.parse(it.second) }.filter { it.op == op }
    private fun packet(op: String, body: String = "") = app.live.onStatus("phone37", WatchLiveWire.packet(id, "resume146", "boot37", ++seq, op, body))

    @Before fun setup() {
        r34 = WatchLiveRuntimeEndR34RoboTest(); r34.setup()
        val application: WatchApp = field(r34, "app")
        val originalFactory = application.live.mediaFactory
        val channels = Wearable.getChannelClient(application)
        r37 = WatchLiveTransitionWakeR37RoboTest(); r37.setup()
        every { Wearable.getChannelClient(any<android.content.Context>()) } returns channels
        // As WatchLivePublicMediaR144RoboTest: bind the returned channel to the actual requested node/path (the production
        // CHANNEL_IDENTITY guard is not bypassed) and keep R34's real streams and open counter.
        every { channels.openChannel(any(), any()) } answers {
            val target = firstArg<String>(); val path = secondArg<String>()
            val channel = mockk<ChannelClient.Channel>()
            every { channel.nodeId } returns target; every { channel.path } returns path
            field<AtomicInteger>(r34, "opens").incrementAndGet(); Tasks.forResult(channel)
        }
        app.live.mediaFactory = originalFactory // the actual owner-bound production default, not R37's fake peer
        r36 = WatchLiveRouteLossR36RoboTest(); r36.setup()
        val audio = app.getSystemService(AudioManager::class.java)
        val input = mockk<AudioDeviceInfo>(relaxed = true)
        every { input.id } returns 7001; every { input.type } returns AudioDeviceInfo.TYPE_BUILTIN_MIC
        every { input.address } returns "synthetic-watch-input"; every { input.isSource } returns true
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns arrayOf(input)
        // A pause creates a fresh recorder; each owns its stopped flag (WatchLivePublicMediaR144RoboTest's leaf).
        every { anyConstructed<AudioRecord.Builder>().build() } answers {
            val record = mockk<AudioRecord>(relaxed = true)
            val running = AtomicBoolean(false)
            every { record.state } returns AudioRecord.STATE_INITIALIZED
            every { record.recordingState } answers { if (running.get()) AudioRecord.RECORDSTATE_RECORDING else AudioRecord.RECORDSTATE_STOPPED }
            every { record.routedDevice } returns input; every { record.audioSessionId } returns 17
            every { record.setPreferredDevice(any()) } answers { firstArg<AudioDeviceInfo?>()?.id == input.id }
            every { record.startRecording() } answers { running.set(true) }
            every { record.stop() } answers { running.set(false); permits.release() }
            every { record.read(any<ByteArray>(), any(), any(), any()) } answers {
                permits.tryAcquire(2, java.util.concurrent.TimeUnit.SECONDS)
                if (!running.get() || field<Boolean>(r34, "stopped")) -3 else {
                    microphone.copyInto(firstArg<ByteArray>(), secondArg<Int>(), 0, thirdArg<Int>()); thirdArg<Int>()
                }
            }
            record
        }
        app.live.routeFactory = { WatchNativeLiveRoute(app, it) }
    }
    @After fun cleanup() {
        if (::r37.isInitialized) app.live.end(revoke = true)
        if (::r34.isInitialized) r34.cleanup()
        if (::r37.isInitialized) r37.cleanup()
    }

    /** The real Channel uplink bytes, read back with the shared codec (fixture-side decoding only). */
    private fun frames(bytes: ByteArray): List<LivePcmFrame> {
        val input = DataInputStream(ByteArrayInputStream(bytes)); val out = ArrayList<LivePcmFrame>()
        while (input.available() > 0) out += WatchRelayAudio.read(input, WatchRelayAudio.UPLINK)
        return out
    }
    private fun hold() { call(r37, "show"); if (!app.voice.onTalkPressed()) throw Setup("hold refused"); idle() }
    private fun openedMedia() {
        if (!await { controls().size == 1 }) throw Setup("public ingress did not emit one Start")
        id = controls().single().getString("id")
        packet("open", JSONObject().put("stream", "resume146-stream").put("relay", true).put("muted", false).put("private", false).toString())
        if (!await { packets("offer").isNotEmpty() }) throw Setup("default Channel media offer missing; state=${app.live.state.value}")
        packet("answer", "phone-relay-ready")
        if (!await { packets("connected").isNotEmpty() && app.live.state.value.inputActive }) throw Setup("real Channel capture not active")
        packet("output", "true"); packet("event", "{\"type\":\"session.started\",\"session\":{\"id\":\"synthetic\"}}")
        app.live.onStatus("phone37", JSONObject().put("v", 1).put("id", id).put("epoch", "boot37").put("seq", 1)
            .put("media", "resume146").put("watch_audio", true).put("phone_audio", false).put("active", true)
            .put("muted", false).put("listening", true).put("status", "Watch Live listening · hold 1 s to end").toString().toByteArray())
        permits.release(2)
        if (!await { frames(uplink.toByteArray()).size >= 2 }) throw Setup("no positive PCM through the actual uplink writer")
        if (!app.live.state.value.active) throw Setup("Watch Live media not active")
    }
    private fun focus(change: Int) { shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.listener.onAudioFocusChange(change); idle() }
    /** Distinct nonzero PCM for every recorder read after the interruption, so the consumer can name the resumed audio. */
    private fun resumedPcm() { for (i in microphone.indices) microphone[i] = ((i * 7 + 3) % 113 + 1).toByte() }
    private fun emit(case: String, pre: ByteArray, wire: ByteArray, transitions: List<String>) {
        val (scope, files) = R146ProducerScope.digest() // R146 R2: the exact byte scope this capture came from, checked by its consumer
        val j = JSONObject().put("schema", "r146-watch-resume-wire/1").put("case", case).put("pre_bytes", pre.size)
            .put("transitions", JSONArray(transitions)).put("wire", Base64.getEncoder().encodeToString(wire))
            .put("producer", JSONObject().put("scope_sha256", scope).put("scope_files", files).put("class", javaClass.name))
        println("R146_RESUME_WIRE_" + case.uppercase() + "_BASE64=" + Base64.getEncoder().encodeToString(j.toString().toByteArray(Charsets.UTF_8)))
    }
    private fun interrupted(case: String, transitions: List<String>, pause: () -> Unit, resume: () -> Unit) {
        hold(); openedMedia()
        pause(); Thread.sleep(80); idle(100)
        if (!app.live.state.value.active || app.live.state.value.inputActive) throw Setup("transient focus did not pause the existing media")
        val pre = uplink.toByteArray(); val preFrames = frames(pre).size
        Thread.sleep(120); idle(100)
        assertEquals("no uplink byte while the Watch focus is interrupted", pre.size, uplink.size())
        resumedPcm()
        resume(); permits.release(2)
        assertTrue("the same media resumes its actual input", await { app.live.state.value.inputActive && frames(uplink.toByteArray()).size >= preFrames + 2 })
        val wire = uplink.toByteArray()
        emit(case, pre, wire, transitions)
        assertTrue(app.live.state.value.active); assertEquals(1, controls().size)
        assertEquals("one Channel, no second call", 1, field<AtomicInteger>(r34, "opens").get()); assertTrue(packets("refused").isEmpty())
    }

    @Test fun W01_minus2InterruptionRecordsTheActualResumedUplinkWire() =
        interrupted("m2", listOf("-2", "1"), { focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) }, { focus(AudioManager.AUDIOFOCUS_GAIN) })
    @Test fun W02_minus3InterruptionRecordsTheActualResumedUplinkWire() =
        interrupted("m3", listOf("-3", "1"), { focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) }, { focus(AudioManager.AUDIOFOCUS_GAIN) })
    @Test fun W03_duplicateLossAndDuplicateGainRecordTheActualResumedUplinkWire() =
        interrupted("dup", listOf("-2", "-3", "1", "1"),
            { focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) },
            { focus(AudioManager.AUDIOFOCUS_GAIN); focus(AudioManager.AUDIOFOCUS_GAIN) })

    /** The user's Phone-side Mute made during the interruption: the gain cannot capture, the later unmute does. */
    @Test fun W04_muteDuringInterruptionThenGainThenUnmuteRecordsTheActualWire() {
        hold(); openedMedia()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); Thread.sleep(80); idle(100)
        if (!app.live.state.value.active || app.live.state.value.inputActive) throw Setup("transient focus did not pause the existing media")
        val pre = uplink.toByteArray(); val preFrames = frames(pre).size
        packet("mute", "true"); idle(100)
        focus(AudioManager.AUDIOFOCUS_GAIN); permits.release(2); Thread.sleep(150); idle(100)
        assertEquals("a user-muted Watch captures nothing at gain", pre.size, uplink.size())
        assertFalse(app.live.state.value.inputActive); assertTrue(app.live.state.value.muted)
        resumedPcm()
        packet("mute", "false"); permits.release(2)
        assertTrue("the unmute resumes the same media's actual input", await { app.live.state.value.inputActive && frames(uplink.toByteArray()).size >= preFrames + 2 })
        emit("mute", pre, uplink.toByteArray(), listOf("-2", "mute", "1", "unmute"))
        assertTrue(app.live.state.value.active); assertEquals(1, field<AtomicInteger>(r34, "opens").get()); assertTrue(packets("refused").isEmpty())
    }

    /** R146 F10: the Watch's own output pause reaches the Phone explicitly, on this call's authenticated media stream (never inferred
     *  from microphone=false), once per edge: a duplicate -3 is no second pause and a duplicate gain no second resume. */
    @Test fun W06_theWatchTellsThePhoneItsOwnTransientPauseAndResumeOnItsAuthenticatedMediaStream() {
        hold(); openedMedia()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); Thread.sleep(80); idle(100)
        focus(AudioManager.AUDIOFOCUS_GAIN); focus(AudioManager.AUDIOFOCUS_GAIN); idle(200)
        val stream = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }.mapNotNull { WatchLiveWire.parse(it.second) }
            .filter { it.id == id && it.media == "resume146" && it.epoch == "boot37" }
        assertEquals("R146 F10: exactly one explicit pause and one resume", listOf("paused", "resumed"), stream.filter { it.op == "focus" }.map { it.body })
        assertTrue("on the media stream's own contiguous sequence", stream.zipWithNext().all { (a, b) -> b.seq == a.seq + 1 })
        assertTrue(app.live.state.value.active)
    }

    /** Hang-up during the interruption: no late gain revives capture or writes uplink, and no second call starts. */
    @Test fun W05_hangupDuringInterruptionFencesTheLateGainAndWritesNoUplink() {
        hold(); openedMedia()
        val listener = shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.listener
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); Thread.sleep(80); idle(100)
        val pre = uplink.size()
        app.live.hangup(); idle(200)
        assertFalse(app.live.state.value.active)
        resumedPcm(); listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN); permits.release(2); Thread.sleep(200); idle(200)
        assertEquals("no uplink after hang-up, even with a late gain", pre, uplink.size())
        assertFalse(app.live.state.value.inputActive); assertEquals(1, controls().size)
    }
}
