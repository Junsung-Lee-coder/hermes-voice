package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import android.media.AudioFormat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.live.WatchRelayAudio
import com.rumi.hermesvoice.core.settings.WatchSettings
import io.mockk.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * R146 F1, consumer half of a cross-module pair. The ACTUAL uplink bytes the Watch's default WatchChannelMedia wrote across a -2/-3
 * interruption (WatchRelayResumeWireR146RoboTest, exported unchanged by the native runner into the consumer's TEMP parent) enter the
 * production Phone path R40 uses: PhoneLiveWatchControl.audioChannel -> WatchLiveTransport.receiveAudio -> the real codec ->
 * WatchRelayInput.offer -> the pinned ADM AudioBufferCallback -> WatchRelayInput.fill. The Phone acceptance contract is unchanged:
 * its own capture epoch and next counter, stale-epoch discard and malformed/greater-epoch/gap refusal (G01-G03 keep those guards).
 * Doubles: the Data Layer, the provider and native WebRTC objects only (R40's). Not physical link, audibility or provider evidence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneRelayResumeWireR146RoboTest : PhoneRoboBase() {
    private class Setup(message: String) : IllegalStateException(message)
    private val packets = ConcurrentLinkedQueue<WatchLiveWire.Packet>()
    private val factories = AtomicInteger()
    private var link: R40Link? = null
    @Volatile private var inputCallback: JavaAudioDeviceModule.AudioBufferCallback? = null
    @Volatile private var remoteSink: AudioTrackSink? = null
    @Volatile private var inputRate = 0
    private var offer: WatchLiveWire.Packet? = null
    private var seq = 0L
    @Volatile private var providerEvents: DataChannel.Observer? = null
    private val providerSends = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before fun setup() {
        baseSetUp(); shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.admission = { app.live.admitted(it) }
        val n = mockk<Node>(); every { n.id } returns "watch-node"; val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(n)
        val caps = mockk<CapabilityClient>(); every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers { WatchLiveWire.parse(thirdArg<ByteArray>())?.let { packets += it }; Tasks.forResult(1) }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
        val channels = mockk<ChannelClient>(relaxed = true); every { Wearable.getChannelClient(any<Context>()) } returns channels
        every { channels.getInputStream(any()) } answers { Tasks.forResult(link!!.up.input) }
        every { channels.getOutputStream(any()) } answers { Tasks.forResult(link!!.down.output) }
        every { channels.close(any()) } returns Tasks.forResult(null)
        mockkStatic(PeerConnectionFactory::class); mockkStatic(JavaAudioDeviceModule::class)
        every { PeerConnectionFactory.initialize(any()) } just Runs
        val module = mockk<JavaAudioDeviceModule>(relaxed = true)
        val b = mockk<JavaAudioDeviceModule.Builder>(relaxed = true)
        every { JavaAudioDeviceModule.builder(any()) } returns b
        every { JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported() } returns false
        every { JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported() } returns false
        every { b.setAudioSource(any()) } returns b; every { b.setAudioAttributes(any()) } returns b
        every { b.setUseHardwareAcousticEchoCanceler(any()) } returns b; every { b.setUseHardwareNoiseSuppressor(any()) } returns b
        every { b.setAudioRecordStateCallback(any()) } returns b; every { b.setSamplesReadyCallback(any()) } returns b
        every { b.setPlaybackSamplesReadyCallback(any()) } returns b; every { b.setEnableVolumeLogger(any()) } returns b
        every { b.setStopRecordingOnMute(any()) } returns b
        every { b.setSampleRate(any()) } answers { inputRate = firstArg(); b }
        every { b.setInputSampleRate(any()) } answers { inputRate = firstArg(); b }
        every { b.setOutputSampleRate(any()) } returns b
        every { b.setUseStereoInput(any()) } returns b; every { b.setUseStereoOutput(any()) } returns b
        every { b.setAudioBufferCallback(any()) } answers { inputCallback = firstArg(); b }
        every { b.createAudioDeviceModule() } returns module
        val factory = mockk<PeerConnectionFactory>(relaxed = true); val fb = mockk<PeerConnectionFactory.Builder>(relaxed = true)
        every { PeerConnectionFactory.builder() } returns fb; every { fb.setAudioDeviceModule(any()) } returns fb
        every { fb.createPeerConnectionFactory() } answers { factories.incrementAndGet(); factory }
        val peer = mockk<PeerConnection>(relaxed = true); var observer: PeerConnection.Observer? = null
        every { factory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>()) } answers { observer = secondArg(); peer }
        every { factory.createAudioSource(any()) } returns mockk(relaxed = true)
        every { factory.createAudioTrack(any(), any()) } returns mockk(relaxed = true)
        every { peer.createOffer(any(), any()) } answers { firstArg<SdpObserver>().onCreateSuccess(SessionDescription(SessionDescription.Type.OFFER, "v=0\r\nPHONE-OWNED\r\n")) }
        every { peer.setLocalDescription(any(), any()) } answers { firstArg<SdpObserver>().onSetSuccess(); observer!!.onIceGatheringChange(PeerConnection.IceGatheringState.COMPLETE) }
        every { peer.localDescription } returns SessionDescription(SessionDescription.Type.OFFER, "v=0\r\nPHONE-OWNED\r\n")
        val data = mockk<DataChannel>(relaxed = true); every { peer.createDataChannel(any(), any()) } returns data
        every { data.registerObserver(any()) } answers { providerEvents = firstArg() }; every { data.state() } returns DataChannel.State.OPEN
        every { data.bufferedAmount() } returns 0
        // What the controller actually handed to the provider's DataChannel (the R40 double otherwise only returned true).
        every { data.send(any()) } answers { val b = firstArg<DataChannel.Buffer>(); val bytes = ByteArray(b.data.remaining()); b.data.duplicate().get(bytes); providerSends += String(bytes, Charsets.UTF_8); true }
        val track = mockk<org.webrtc.AudioTrack>(relaxed = true); every { track.addSink(any()) } answers { remoteSink = firstArg() }
        val receiver = mockk<RtpReceiver>(); every { receiver.track() } returns track
        every { peer.setRemoteDescription(any(), any()) } answers {
            firstArg<SdpObserver>().onSetSuccess(); observer!!.onAddTrack(receiver, emptyArray())
            val json = JSONObject().put("type", "session.started").put("session", JSONObject().put("id", "fixture")).toString()
            providerEvents?.onMessage(DataChannel.Buffer(ByteBuffer.wrap(json.toByteArray()), false))
        }
        val original = fake.server.dispatcher
        fake.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(r: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (r.path == "/api/audio/voice-live/session") return okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("{\"ok\":true,\"session\":{\"id\":\"fixture\",\"model\":\"gpt-live\"},\"transport\":{\"type\":\"webrtc\",\"sdp\":\"v=0\\r\\nfixture\\r\\n\"}}")
                return original.dispatch(r)
            }
        }
    }
    @After fun cleanup() { app.live.end(); link?.close(); settle(); baseTearDown() }

    private fun status() = app.live.state.value.status
    private fun incoming(op: String, body: String = "") { val p = offer!!; app.liveWatch.receive("watch-node", WatchLiveWire.packet(p.id, p.media, p.epoch, ++seq, op, body)) }
    private fun channel(): ChannelClient.Channel {
        val p = offer!!; val c = mockk<ChannelClient.Channel>(); every { c.nodeId } returns "watch-node"
        every { c.path } returns WatchRelayAudio.Address(p.id, p.media, p.epoch, JSONObject(p.body).getString("stream")).path(); return c
    }
    /** R40's public start: the Watch's v1 Start control, the Phone's open, the Watch offer and its Channel through audioChannel. */
    private fun start() {
        link = R40Link(FAST); conversation("alpha")
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "relay146-control").put("op", "start").put("probe", "p").toString().toByteArray())
        if (!await { packets.any { it.op == "open" } }) throw Setup("no Watch open"); offer = packets.last { it.op == "open" }
        incoming("offer", WatchRelayAudio.OFFER); app.liveWatch.audioChannel(channel())
    }
    private fun ready() {
        if (!await { factories.get() == 1 && inputCallback != null && remoteSink != null }) throw Setup("the Phone provider peer was not built")
        incoming("connected"); if (!await { app.live.state.value.ready }) throw Setup("the call did not become ready: ${status()}")
        incoming("microphone", "true") // the Watch reports its microphone running; WatchRelayInput arms its stall check
    }
    /** One call of the pinned external-input loop: a direct zero-filled 10 ms buffer at the ADM input rate (R40 ADM3/ADM4). */
    private fun step(): ByteArray {
        val buffer = ByteBuffer.allocateDirect(2 * inputRate / 100); buffer.put(ByteArray(buffer.capacity())); buffer.clear()
        inputCallback!!.onBuffer(buffer, AudioFormat.ENCODING_PCM_16BIT, 1, inputRate, buffer.capacity(), 0)
        return ByteArray(buffer.capacity()).also { buffer.duplicate().apply { clear(); get(it) } }
    }
    private fun silent(b: ByteArray) = b.all { it == 0.toByte() }
    private fun concat(parts: List<ByteArray>) = ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
    private fun audio(handed: List<ByteArray>) = concat(handed.filter { !silent(it) })
    private fun frames(bytes: ByteArray): List<LivePcmFrame> {
        val input = DataInputStream(ByteArrayInputStream(bytes)); val out = ArrayList<LivePcmFrame>()
        while (input.available() > 0) out += WatchRelayAudio.read(input, WatchRelayAudio.UPLINK)
        return out
    }
    /** Runner-only uploaded output of the real Watch producer, never part of production settings. R146 R2: consumed only with this run's
     *  exact Watch producer scope; absent, stale or foreign input is a Setup failure. */
    private fun watchWire(name: String): JSONObject = R146ProducerScope.fixture(name, "r146-watch-resume-wire/1") { Setup(it) }

    private fun resumedWire(name: String, phoneMuteEdge: Boolean = false) {
        val j = watchWire(name)
        val wire = Base64.getDecoder().decode(j.getString("wire")); val preBytes = j.getInt("pre_bytes")
        val pre = frames(wire.copyOfRange(0, preBytes)); val post = frames(wire.copyOfRange(preBytes, wire.size))
        if (pre.isEmpty() || post.size < 2) throw Setup("the actual Watch capture has no frames on one side of its interruption")
        if (post.any { p -> silent(p.pcm) || pre.any { it.pcm.contentEquals(p.pcm) } }) throw Setup("resumed Watch PCM is not distinct nonzero audio")
        start(); ready()
        val out = link!!.up.output
        val expected: ByteArray
        if (!phoneMuteEdge) { out.write(wire); out.flush(); expected = concat((pre + post).map { it.pcm }) }
        else {
            // The user's Phone Mute made during the Watch interruption: the existing paired mute-epoch edges, then the later audio.
            out.write(wire, 0, preBytes); out.flush(); settle()
            app.live.setMuted(true); settle(); app.live.setMuted(false); settle()
            out.write(wire, preBytes, wire.size - preBytes); out.flush(); expected = concat(post.map { it.pcm })
        }
        val handed = ArrayList<ByteArray>()
        val until = System.nanoTime() + 5_000_000_000L
        while (app.live.active && System.nanoTime() < until && audio(handed).size < expected.size) { handed += step(); idle(1) }
        settle()
        assertTrue("R146 F1 [$name]: the actual resumed Watch uplink must keep the same Phone call (status: ${status()})", app.live.active)
        assertFalse(status(), status().contains("malformed or congested"))
        val got = audio(handed)
        assertArrayEquals("R146 F1 [$name]: the actual resumed nonzero Watch PCM reaches WatchRelayInput.fill exactly once, in order",
            expected, got.copyOfRange(maxOf(0, got.size - expected.size), got.size))
        assertEquals("one provider peer, no new call", 1, factories.get()); assertEquals(1, packets.count { it.op == "open" })
        assertTrue("no backend submission", fake.prompts.isEmpty())
    }

    @Test fun F1_01_minus2ResumedWatchUplinkReachesThePhoneFillOnTheSameCall() = resumedWire("r146-resume-wire-m2.json")
    @Test fun F1_02_minus3ResumedWatchUplinkReachesThePhoneFillOnTheSameCall() = resumedWire("r146-resume-wire-m3.json")
    @Test fun F1_03_duplicateLossAndGainResumedWatchUplinkReachesThePhoneFillOnTheSameCall() = resumedWire("r146-resume-wire-dup.json")
    @Test fun F1_04_muteDuringTheWatchInterruptionKeepsThePairedMuteEpochAndTheLaterAudio() = resumedWire("r146-resume-wire-mute.json", phoneMuteEdge = true)

    /** One uplink packet as the Watch codec frames it: counter [k] + 1 of capture epoch [epoch]. */
    private fun packet(k: Int, epoch: Int = 0) = ByteArrayOutputStream().also {
        WatchRelayAudio.write(DataOutputStream(it), WatchRelayAudio.UPLINK, LivePcmFrame(WatchRelayAudio.sequence(epoch.toLong(), k + 1L), WatchRelayAudio.UPLINK_RATE, 1,
            ByteArray(WatchRelayAudio.FRAME_BYTES) { (k % 50 + 1).toByte() }))
    }.toByteArray()
    private fun refused(vararg wire: ByteArray, why: String) {
        start(); ready(); val out = link!!.up.output
        wire.forEach { out.write(it) }; out.flush()
        assertTrue(why, await { !app.live.active })
        assertTrue(status(), status().contains("Watch input channel unavailable, malformed or congested"))
    }
    @Test fun G01_anUnpairedNewerPcmEpochIsNeverAuthority() = refused(packet(0), packet(1), packet(0, epoch = 1), why = "an unpaired newer capture epoch ends the call")
    @Test fun G02_aCounterGapInTheCurrentEpochIsRefused() = refused(packet(0), packet(2), why = "a counter gap ends the call")
    @Test fun G03_aRepeatedCounterIsRefused() = refused(packet(0), packet(0), why = "a repeated counter ends the call")

    // ── F10, Watch origin: the Watch's explicit authenticated pause on its own media stream holds what is owed ─────────

    private fun provider(j: JSONObject) { providerEvents!!.onMessage(DataChannel.Buffer(ByteBuffer.wrap(j.toString().toByteArray()), false)); settle() }
    private fun commentary(words: String) = providerSends.map { JSONObject(it) }.count { it.optString("type") == "session.commentary.append" && it.optString("content").contains(words) }
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun polls() { settle(); idle(3_000); settle(); idle(3_000); settle() }
    /** The Watch-origin relay call routes a request to "alpha"; its worker accepted it and the accepted handoff was told. */
    private fun acceptedWatchWork(): String {
        start(); ready()
        val alpha = app.wiring().core.sessions.registry.all().single { it.alias == "alpha" }.storedSessionId
        // The completion names its canonical message, as the gateway's does (R54 X1/G01 shape); finishHeldTurn commits that same uid.
        fake.scripts[alpha] = { listOf(com.rumi.hermesvoice.core.FakeHermesDashboard.complete("alpha-done").let { (kind, payload) -> kind to payload.apply { put("message_uid", "u1") } }) }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        provider(JSONObject().put("type", "session.input_transcript.delta").put("delta", "alpha 에 회의록 요약 부탁해").put("start_ms", 0).put("end_ms", 100).put("event_id", "r146-w-f10"))
        provider(JSONObject().put("type", "session.delegation.created").put("offset_ms", 101).put("delegation", JSONObject().put("id", "w1").put("type", "delegation").put("target", "client")))
        if (!await { commentary("accepted") > 0 }) throw Setup("the Watch call's handoff was not told")
        if (!await { fake.heldTurns.containsKey(alpha) }) throw Setup("the work turn is not held")
        return alpha
    }
    @Test fun F10_W1_theWatchsAuthenticatedPauseHoldsAnAnswerUntilItsResume() {
        val alpha = acceptedWatchWork()
        incoming("focus", "paused"); settle()
        fake.finishHeldTurn(alpha, "u1", finalTimestamp = 1_800_000_000.0); polls()
        assertEquals("R146 F10: nothing owed is appended while the Watch's own output is paused", 0, commentary("alpha-done"))
        assertTrue(app.live.active)
        incoming("focus", "resumed")
        assertTrue("R146 F10: after the Watch's resume the answer is told", await { commentary("alpha-done") > 0 })
        polls(); assertEquals("told exactly once", 1, commentary("alpha-done")); assertEquals("never resent", 1, fake.rawPrompts.size)
    }
    @Test fun G04_aPauseOnAnotherEpochOrNodeIsNotThisCallsPause() {
        val alpha = acceptedWatchWork(); val p = offer!!
        app.liveWatch.receive("watch-node", WatchLiveWire.packet(p.id, p.media, "stale-epoch", seq + 1, "focus", "paused"))
        app.liveWatch.receive("other-node", WatchLiveWire.packet(p.id, p.media, p.epoch, seq + 1, "focus", "paused")); settle()
        fake.finishHeldTurn(alpha, "u1", finalTimestamp = 1_800_000_000.0)
        assertTrue("an unauthenticated pause holds nothing", await { commentary("alpha-done") > 0 }); assertTrue(app.live.active)
    }
    @Test fun G05_aWatchMicrophoneOffIsNotAnOutputPause() {
        val alpha = acceptedWatchWork()
        incoming("microphone", "false"); settle()
        fake.finishHeldTurn(alpha, "u1", finalTimestamp = 1_800_000_000.0)
        assertTrue("microphone=false alone is not the Watch's output pause", await { commentary("alpha-done") > 0 }); assertTrue(app.live.active)
    }

    companion object { const val FAST = 20_000_000L }
}
