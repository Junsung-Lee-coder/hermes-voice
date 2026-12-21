package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.live.*
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.FakeDevices
import com.rumi.hermesvoice.core.Gear
import com.rumi.hermesvoice.phone.live.*
import io.mockk.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/** Actual relay intake/private output generation; only provider/Channel/player platform leaves are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class WatchPrivateLivePcmRoboTest:PhoneRoboBase(){
    private val packets=java.util.concurrent.ConcurrentLinkedQueue<WatchLiveWire.Packet>()
    private val devices=FakeDevices(listOf(Gear.wiredHeadset))
    private val writes=java.util.concurrent.ConcurrentLinkedQueue<LivePcmFrame>()
    private val released=AtomicInteger()
    private lateinit var channels:ChannelClient
    private var fixture:PhoneRelayFixture?=null
    private var uplink:DataOutputStream?=null
    @Before fun setup(){
        baseSetUp();app.settings.saveWatchSettings(WatchSettings(watchLiveEnabled=true));app.live.admission={app.live.admitted(it)}
        app.settings.useHeadset=true
        val f=PhoneApp::class.java.getDeclaredField("headset\$delegate");f.isAccessible=true;f.set(app,lazyOf(HeadsetPolicy({true},devices)))
        val n=mockk<Node>();every{n.id}returns "watch-node"
        val info=mockk<CapabilityInfo>();every{info.nodes}returns setOf(n)
        val caps=mockk<CapabilityClient>();every{caps.getCapability(any(),any())}returns Tasks.forResult(info)
        every{Wearable.getCapabilityClient(any<Context>())}returns caps
        val messages=mockk<MessageClient>();every{messages.sendMessage(any(),any(),any())}answers{WatchLiveWire.parse(thirdArg<ByteArray>())?.let{packets+=it};Tasks.forResult(1)}
        every{Wearable.getMessageClient(any<Context>())}returns messages
        channels=mockk(relaxed=true);every{Wearable.getChannelClient(any<Context>())}returns channels;every{channels.close(any())}returns Tasks.forResult(null)
        val original=fake.server.dispatcher
        fake.server.dispatcher=object:okhttp3.mockwebserver.Dispatcher(){override fun dispatch(r:okhttp3.mockwebserver.RecordedRequest):okhttp3.mockwebserver.MockResponse{
            if(r.path=="/api/audio/voice-live/session")return okhttp3.mockwebserver.MockResponse().setHeader("Content-Type","application/json").setBody("""{"ok":true,"session":{"id":"private-fixture"},"transport":{"type":"webrtc","sdp":"v=0\r\nfixture\r\n"}}""")
            return original.dispatch(r)
        }}
    }
    @After fun cleanup(){app.live.end();uplink?.close();fixture?.close();settle();baseTearDown()}
    // WatchRelayPrivateHandoffRoboTest looks up this overload by name.
    private fun start() = start(Gear.wiredHeadset)

    private fun start(binding:AudioEndpoint):Pair<WatchLiveWire.Packet,WatchLiveTransport>{
        conversation("alpha")
        app.liveWatch.receive("watch-node",JSONObject().put("v",1).put("id","control").put("op","start").put("probe","probe").toString().toByteArray())
        assertTrue(await{packets.any{it.op=="open"}});val open=packets.last{it.op=="open"}
        val fx=PhoneRelayFixture(app,open,bind=false);fixture=fx;val t=fx.native
        t.pcmFactory={id,current,_->assertEquals(binding.id,id);assertTrue(current());assertFalse(app.phoneMic.occupied)
            object:LivePcmOutput{override fun write(frame:LivePcmFrame):Boolean{assertTrue(current());writes+=frame;return true};override fun close(){released.incrementAndGet()}}}
        return open to t
    }
    private fun channel(open:WatchLiveWire.Packet,node:String="watch-node",output:String=JSONObject(open.body).getString("stream")):ChannelClient.Channel {
        val c=mockk<ChannelClient.Channel>();every{c.nodeId}returns node;every{c.path}returns WatchRelayAudio.Address(open.id,open.media,open.epoch,output).path();return c
    }
    @Test fun decodedWatchFramesUseOnlyTheExactPrivateGenerationAndNeverPhoneCapture(){
        val (open,t)=start();assertTrue(JSONObject(open.body).getBoolean("private"));assertFalse(app.phoneMic.occupied);t.outputAdmitted(true)
        app.liveWatch.audioChannel(channel(open,node="wrong-node"));app.liveWatch.audioChannel(channel(open,output="old-output"));settle();verify(exactly=0){channels.getInputStream(any())}
        fixture!!.bind();app.liveWatch.receive("watch-node",WatchLiveWire.packet(open.id,open.media,open.epoch,1,"offer",WatchRelayAudio.OFFER))
        assertTrue(await{fixture!!.output!=null&&app.live.state.value.ready})
        app.liveWatch.receive("watch-node",WatchLiveWire.packet(open.id,open.media,open.epoch,2,"private_ready",JSONObject(open.body).getString("output")))
        fixture!!.output!!(LivePcmFrame(1,48000,1,byteArrayOf(1,2,3,4)))
        assertTrue(await{writes.size==1});assertArrayEquals(byteArrayOf(1,2,3,4),writes.single().pcm)
        devices.disconnectAll();app.liveWatch.privateChanged();assertTrue(await{released.get()>0})
        fixture!!.output!!(LivePcmFrame(2,48000,1,byteArrayOf(5,6)));settle();assertEquals(1,writes.size)
        assertTrue("output failure leaves Watch input/Hermes control alive",app.live.active)
        app.liveWatch.audioChannel(channel(open));settle();verify(exactly=1){channels.getInputStream(any())}
        assertFalse(app.phoneMic.occupied);assertEquals(0,fake.speakRequests.get())
    }
    @Test fun privateOutputLossAndForegroundRefusalNeverCloseOrSubstituteWatchInput(){
        val (_,t)=start();val before=packets.size;t.outputAdmitted(false);settle();assertTrue(app.live.active);assertFalse(app.phoneMic.occupied)
        devices.disconnectAll();app.liveWatch.privateChanged();settle();assertTrue(app.live.active);assertFalse(packets.drop(before).any{it.op in setOf("silence","close")})
        assertTrue(app.live.state.value.status.contains("Watch input continues"));assertTrue(app.live.state.value.outputNotice.contains("Watch input continues"));assertTrue(fake.prompts.isEmpty())
    }

    private fun playingOnBluetooth(): (LivePcmFrame)->Unit {
        devices.connect(Gear.a2dp)
        val (open,t)=start(Gear.a2dp)
        t.outputAdmitted(true);fixture!!.bind()
        app.liveWatch.receive("watch-node",WatchLiveWire.packet(open.id,open.media,open.epoch,1,"offer",WatchRelayAudio.OFFER))
        assertTrue(await{fixture!!.output!=null&&app.live.state.value.ready})
        app.liveWatch.receive("watch-node",WatchLiveWire.packet(open.id,open.media,open.epoch,2,"private_ready",JSONObject(open.body).getString("output")))
        return fixture!!.output!!.also{it(LivePcmFrame(1,48000,1,byteArrayOf(1,2)));assertTrue(await{writes.size==1})}
    }

    @Test fun appearance_relayKeepsWritingToItsBoundHeadsetWhenAnotherIsPreferred(){
        val output=playingOnBluetooth()
        devices.connect(Gear.a2dp,Gear.bleOut);assertEquals(Gear.bleOut,app.headset.output())
        app.liveWatch.privateChanged()
        output(LivePcmFrame(2,48000,1,byteArrayOf(3,4)))
        assertTrue(await{writes.size==2});assertEquals(0,released.get());assertTrue(app.live.active)
    }

    @Test fun existingEnd_relayStopsTheRemovedPrivateOutputWithAnotherHeadsetPresent(){
        val output=playingOnBluetooth()
        devices.connect(Gear.a2dp,Gear.bleOut);app.liveWatch.privateChanged()
        assertEquals(0,released.get())
        devices.connect(Gear.bleOut);app.liveWatch.privateChanged()
        assertTrue(await{released.get()==1})
        output(LivePcmFrame(2,48000,1,byteArrayOf(3,4)));settle()
        assertEquals(1,writes.size);assertTrue(app.live.active)
        assertTrue(app.live.state.value.outputNotice.contains("Watch input continues, no speaker fallback"))
    }

    private inner class PcmRelay {
        private val audio = app.getSystemService(AudioManager::class.java)
        private val headset = endpoint(Gear.a2dp)
        private val other = endpoint(Gear.wiredHeadset)
        private val speaker = endpoint(Gear.speaker)
        private var outputs = arrayOf(headset, speaker)
        private val callbacks = mutableListOf<AudioDeviceCallback>()
        private val watchOutput = ByteArrayOutputStream()
        private lateinit var providerInput: ExternalLiveInput
        private var volume = 0f
        private var playing = false
        val track = mockk<AudioTrack>(relaxed = true)
        val mediaFailures = mutableListOf<String>()
        val platformWrites = mutableListOf<Pair<Int, Byte>>()

        private fun endpoint(endpoint: AudioEndpoint): AudioDeviceInfo = mockk<AudioDeviceInfo>().also {
            every { it.id } returns endpoint.id
        }

        init {
            mockkObject(audio)
            every { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) } answers { outputs }
            every { audio.requestAudioFocus(any<AudioFocusRequest>()) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            every { audio.abandonAudioFocusRequest(any()) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            every { audio.registerAudioDeviceCallback(any(), any()) } answers { callbacks += firstArg<AudioDeviceCallback>() }
            every { audio.unregisterAudioDeviceCallback(any()) } answers { callbacks.remove(firstArg<AudioDeviceCallback>()); Unit }
            Class.forName("android.media.AudioTrack")
            mockkStatic(AudioTrack::class)
            every { AudioTrack.getMinBufferSize(any(), any(), any()) } returns 1920
            mockkConstructor(AudioTrack.Builder::class)
            every { anyConstructed<AudioTrack.Builder>().setAudioAttributes(any()) } answers { self as AudioTrack.Builder }
            every { anyConstructed<AudioTrack.Builder>().setAudioFormat(any()) } answers { self as AudioTrack.Builder }
            every { anyConstructed<AudioTrack.Builder>().setTransferMode(any()) } answers { self as AudioTrack.Builder }
            every { anyConstructed<AudioTrack.Builder>().setBufferSizeInBytes(any()) } answers { self as AudioTrack.Builder }
            every { anyConstructed<AudioTrack.Builder>().build() } returns track
            every { track.setPreferredDevice(any()) } returns true
            every { track.routedDevice } returns headset
            every { track.setVolume(any()) } answers { volume = firstArg(); AudioTrack.SUCCESS }
            every { track.play() } answers { playing = true }
            every { track.pause() } answers { playing = false }
            every { track.write(any<ByteArray>(), any(), any(), any()) } answers {
                assertTrue(playing)
                assertEquals(1f, volume, 0f)
                platformWrites += track.routedDevice!!.id to firstArg<ByteArray>()[0]
                thirdArg<Int>()
            }

            devices.connect(Gear.a2dp)
            val (open, relay) = start(Gear.a2dp)
            relay.pcmFactory = { id, current, lost ->
                PhonePrivateLivePcm(app, id, current, lost, selectedPolicy = current, failure = PhoneMediaFailure { mediaFailures += it })
            }
            val provider = relay.providerFactory
            relay.providerFactory = { input, output -> providerInput = input; provider(input, output) }
            val channel = fixture!!.channel
            val inputStream = PipedInputStream(8192)
            uplink = DataOutputStream(PipedOutputStream(inputStream))
            every { channels.getInputStream(channel) } returns Tasks.forResult(inputStream as InputStream)
            every { channels.getOutputStream(channel) } returns Tasks.forResult(watchOutput as OutputStream)
            relay.outputAdmitted(true)
            fixture!!.bind()
            app.liveWatch.receive("watch-node", WatchLiveWire.packet(open.id, open.media, open.epoch, 1, "offer", WatchRelayAudio.OFFER))
            assertTrue(await { packets.any { it.op == "answer" } })
            app.liveWatch.receive("watch-node", WatchLiveWire.packet(open.id, open.media, open.epoch, 2, "private_ready", JSONObject(open.body).getString("output")))
            app.liveWatch.receive("watch-node", WatchLiveWire.packet(open.id, open.media, open.epoch, 3, "connected"))
            assertTrue(await { app.live.state.value.ready && relay.outputReady() })
            output(1)
            assertEquals(listOf(Gear.a2dp.id to 1.toByte()), platformWrites)
        }

        fun output(sequence: Long) = fixture!!.output!!(LivePcmFrame(sequence, 48000, 1, byteArrayOf(sequence.toByte(), 0)))

        fun otherDeviceRemoved() {
            outputs = arrayOf(headset, other, speaker)
            devices.connect(Gear.a2dp, Gear.wiredHeadset)
            assertEquals(Gear.wiredHeadset, app.headset.output())
            app.liveWatch.privateChanged()
            outputs = arrayOf(headset, speaker)
            devices.connect(Gear.a2dp)
            callbacks.toList().forEach { it.onAudioDevicesRemoved(arrayOf(other)) }
            app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun removeBoundDevice() {
            outputs = arrayOf(speaker)
            callbacks.toList().forEach { it.onAudioDevicesRemoved(arrayOf(headset)) }
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun assertWatchInput(sequence: Long, value: Byte) {
            WatchRelayAudio.write(uplink!!, WatchRelayAudio.UPLINK,
                LivePcmFrame(sequence, WatchRelayAudio.UPLINK_RATE, 1, ByteArray(WatchRelayAudio.FRAME_BYTES) { value }))
            repeat(2) {
                val bytes = ByteArray(WatchRelayAudio.FRAME_BYTES / 2)
                providerInput.fill(ByteBuffer.wrap(bytes), AudioFormat.ENCODING_PCM_16BIT, 1, WatchRelayAudio.UPLINK_RATE)
                assertArrayEquals(ByteArray(bytes.size) { value }, bytes)
            }
            assertTrue(app.live.active)
            assertFalse(app.phoneMic.occupied)
            assertEquals(0, watchOutput.size())
        }
    }

    @Test fun appearance_relayResumesOnTheBoundHeadsetAfterAnotherDeviceGoesNoisy() {
        val relay = PcmRelay()
        relay.otherDeviceRemoved()
        verifyOrder { relay.track.setVolume(1f); relay.track.setVolume(0f); relay.track.pause(); relay.track.flush() }
        relay.output(2)
        relay.assertWatchInput(1, 17)
        idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS - 1)
        relay.output(3)
        assertEquals(listOf(Gear.a2dp.id to 1.toByte()), relay.platformWrites)
        idle(1)
        relay.output(4)
        assertEquals(listOf(Gear.a2dp.id to 1.toByte(), Gear.a2dp.id to 4.toByte()), relay.platformWrites)
        verify(exactly = 1) { relay.track.setPreferredDevice(any()) }
        verify(exactly = 2) { relay.track.play() }
        assertTrue(relay.mediaFailures.isEmpty())
        relay.assertWatchInput(2, 18)
    }

    @Test fun existingEnd_relayImmediatelyStopsPrivateOutputWhenTheBoundDeviceIsRemovedDuringTheHold() {
        val relay = PcmRelay()
        relay.otherDeviceRemoved()
        assertTrue(relay.mediaFailures.isEmpty())
        relay.removeBoundDevice()
        assertEquals(listOf("stage=PHONE_MEDIA reason=OUTPUT_DEVICE_REMOVED"), relay.mediaFailures)
        assertEquals("Phone private Live route/focus lost; Watch input continues without speaker fallback", app.live.state.value.outputNotice)
        idle(LiveRouteRecovery.CONVERGENCE_WAIT_MS)
        relay.output(2)
        assertEquals(listOf(Gear.a2dp.id to 1.toByte()), relay.platformWrites)
        verify(exactly = 1) { relay.track.release() }
        relay.assertWatchInput(1, 19)
    }
}
