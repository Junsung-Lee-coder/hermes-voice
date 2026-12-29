package com.rumi.hermesvoice.watch

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack as PlatformTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.core.live.WatchRelayAudio
import io.mockk.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real WatchChannelMedia and WatchWebRtcMedia in output only. These are coverage controls: the boundary was already right on the predecessor, so a pass on both sides is the expected result and no RED is claimed. The platform
 * recorder, the channel streams and the pinned WebRTC entry points are doubles; no microphone, provider or device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@LooperMode(LooperMode.Mode.PAUSED)
class R10WatchMediaActualClassRoboTest {
    private lateinit var app:WatchApp
    private lateinit var record:AudioRecord
    private val builds=AtomicInteger();private val starts=AtomicInteger();private val reads=AtomicInteger();private val failures=AtomicInteger()
    private val uplink=ByteArrayOutputStream()
    private val release=CountDownLatch(1)
    private fun idle()=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    private fun await(done:()->Boolean):Boolean{val end=System.nanoTime()+5_000_000_000;while(System.nanoTime()<end){idle();if(done())return true;Thread.sleep(5)};return done()}
    @Before fun setup(){
        app=RuntimeEnvironment.getApplication() as WatchApp
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        Class.forName("android.media.AudioRecord")
        mockkStatic(AudioRecord::class);every{AudioRecord.getMinBufferSize(any(),any(),any())}returns 3840
        mockkConstructor(AudioRecord.Builder::class);record=mockk(relaxed=true)
        every{anyConstructed<AudioRecord.Builder>().setAudioSource(any())}answers{self as AudioRecord.Builder}
        every{anyConstructed<AudioRecord.Builder>().setAudioFormat(any())}answers{self as AudioRecord.Builder}
        every{anyConstructed<AudioRecord.Builder>().setBufferSizeInBytes(any())}answers{self as AudioRecord.Builder}
        every{anyConstructed<AudioRecord.Builder>().build()}answers{builds.incrementAndGet();record}
        every{record.state}returns AudioRecord.STATE_INITIALIZED;every{record.recordingState}returns AudioRecord.RECORDSTATE_RECORDING
        every{record.audioSessionId}returns 10
        every{record.startRecording()}answers{starts.incrementAndGet();Unit}
        every{record.read(any<ByteArray>(),any(),any(),any())}answers{reads.incrementAndGet();Thread.sleep(5);thirdArg<Int>()}
    }
    @After fun cleanup(){release.countDown();idle();app.scope.coroutineContext[Job]?.cancel();unmockkAll()}

    private fun channelMedia(listenOnly:Boolean):WatchChannelMedia{
        val address=WatchRelayAudio.Address("control","media","epoch","stream")
        mockkStatic(Wearable::class)
        val client=mockk<ChannelClient>(relaxed=true);val channel=mockk<ChannelClient.Channel>()
        every{channel.nodeId}returns "phone";every{channel.path}returns address.path()
        // One downlink frame, then the stream stays open as a live relay's does.
        val wire=ByteArrayOutputStream().also{WatchRelayAudio.write(DataOutputStream(it),WatchRelayAudio.DOWNLINK,LivePcmFrame(1,WatchRelayAudio.DOWNLINK_RATE,1,ByteArray(WatchRelayAudio.DOWNLINK_FRAME_BYTES)))}.toByteArray()
        val downlink=ByteArrayInputStream(wire)
        val source=object:InputStream(){
            override fun read():Int{val b=downlink.read();if(b>=0)return b;release.await(30,TimeUnit.SECONDS);return -1}
            override fun read(b:ByteArray,off:Int,len:Int):Int{val n=downlink.read(b,off,len);if(n>0)return n;release.await(30,TimeUnit.SECONDS);return -1}
        }
        val sink=object:OutputStream(){override fun write(b:Int){synchronized(uplink){uplink.write(b)}};override fun write(b:ByteArray,off:Int,len:Int){synchronized(uplink){uplink.write(b,off,len)}}}
        every{client.openChannel(any(),any())}returns Tasks.forResult(channel)
        every{client.getInputStream(channel)}returns Tasks.forResult(source as InputStream)
        every{client.getOutputStream(channel)}returns Tasks.forResult(sink as OutputStream)
        every{client.close(channel)}returns Tasks.forResult(null)
        every{Wearable.getChannelClient(any<android.content.Context>())}returns client
        return WatchChannelMedia(app,"phone",address,{true},{true},{failures.incrementAndGet()},listenOnly)
    }
    private fun uplinkBytes()=synchronized(uplink){uplink.size()}
    private fun playback():AtomicInteger{
        val writes=AtomicInteger()
        Class.forName("android.media.AudioTrack")
        mockkStatic(PlatformTrack::class);every{PlatformTrack.getMinBufferSize(any(),any(),any())}returns 3840
        mockkConstructor(PlatformTrack.Builder::class);val speaker=mockk<PlatformTrack>(relaxed=true)
        every{anyConstructed<PlatformTrack.Builder>().setAudioAttributes(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().setAudioFormat(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().setTransferMode(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().setBufferSizeInBytes(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().build()}returns speaker
        every{speaker.state}returns PlatformTrack.STATE_INITIALIZED
        every{speaker.write(any<ByteArray>(),any(),any(),any())}answers{writes.incrementAndGet();thirdArg<Int>()}
        return writes
    }
    private fun channelOutputOnly(){
        val writes=playback()
        val media=channelMedia(true);media.output(true)
        runBlocking{media.connect({"phone-relay-ready"},{})}
        assertTrue("the reply still plays",await{writes.get()==1})
        Thread.sleep(150);idle()
        assertEquals(0,builds.get());assertEquals(0,starts.get());assertEquals(0,reads.get());assertEquals(0,uplinkBytes());assertEquals("the output side is healthy",0,failures.get())
        media.mute(false);Thread.sleep(50);assertEquals("an unmute cannot make a recorder",0,builds.get())
        media.close()
    }
    @Test fun channelOutputOnlyMakesNoRecorderSendsNoUplinkAndStillPlays()=channelOutputOnly()
    @Test fun channelOutputOnlyNeedsNoMicrophonePermission(){shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO);channelOutputOnly()}
    @Test fun channelOptedInCapturesThenOffStopsFutureBytesAndAStaleUnmuteStaysOff(){
        val media=channelMedia(false)
        runBlocking{media.connect({"phone-relay-ready"},{})}
        assertTrue("the input-positive control",await{reads.get()>0&&uplinkBytes()>0})
        media.dropMicrophone()
        Thread.sleep(100);val after=reads.get();val bytes=uplinkBytes();Thread.sleep(150)
        assertEquals("no read after it",after,reads.get());assertEquals("no uplink after it",bytes,uplinkBytes())
        val made=builds.get();media.mute(false);idle();Thread.sleep(50)
        assertEquals("a stale unmute makes no recorder",made,builds.get());assertEquals(0,failures.get())
        media.close()
    }

    // The real WatchWebRtcMedia through the pinned ADM builder.
    private lateinit var module:JavaAudioDeviceModule
    private lateinit var builder:JavaAudioDeviceModule.Builder
    private lateinit var track:AudioTrack
    private var callback:JavaAudioDeviceModule.AudioBufferCallback?=null
    private fun webRtcMedia(listenOnly:Boolean):WatchWebRtcMedia{
        val connectivity=app.getSystemService(ConnectivityManager::class.java);mockkObject(connectivity)
        val network=mockk<Network>();val caps=mockk<NetworkCapabilities>()
        every{connectivity.activeNetwork}returns network;every{connectivity.getNetworkCapabilities(any())}returns caps
        every{caps.hasCapability(any())}returns true
        every{caps.hasTransport(any())}answers{firstArg<Int>()==NetworkCapabilities.TRANSPORT_WIFI}
        mockkStatic(PeerConnectionFactory::class);mockkStatic(JavaAudioDeviceModule::class)
        every{PeerConnectionFactory.initialize(any())}just Runs
        module=mockk(relaxed=true);builder=mockk(relaxed=true);track=mockk(relaxed=true)
        val b=builder
        every{JavaAudioDeviceModule.builder(any())}returns b
        every{JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()}returns false
        every{JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()}returns false
        every{b.setAudioSource(any())}returns b;every{b.setAudioAttributes(any())}returns b
        every{b.setUseHardwareAcousticEchoCanceler(any())}returns b;every{b.setUseHardwareNoiseSuppressor(any())}returns b
        every{b.setAudioRecordStateCallback(any())}returns b
        every{b.setSamplesReadyCallback(any())}returns b;every{b.setPlaybackSamplesReadyCallback(any())}returns b
        every{b.setEnableVolumeLogger(any())}returns b;every{b.setStopRecordingOnMute(any())}returns b
        every{b.setSampleRate(any())}returns b;every{b.setInputSampleRate(any())}returns b;every{b.setUseStereoInput(any())}returns b;every{b.setUseStereoOutput(any())}returns b
        every{b.setAudioBufferCallback(any())}answers{callback=firstArg();b}
        every{b.createAudioDeviceModule()}returns module
        val pc=mockk<PeerConnection>(relaxed=true);val data=mockk<DataChannel>(relaxed=true);var observer:PeerConnection.Observer?=null
        val offer="v=0\r\ns=WATCH-OFFER\r\n"
        every{pc.createOffer(any(),any())}answers{firstArg<SdpObserver>().onCreateSuccess(SessionDescription(SessionDescription.Type.OFFER,offer))}
        every{pc.setLocalDescription(any(),any())}answers{firstArg<SdpObserver>().onSetSuccess();observer!!.onIceGatheringChange(PeerConnection.IceGatheringState.COMPLETE)}
        every{pc.localDescription}returns SessionDescription(SessionDescription.Type.OFFER,offer)
        every{pc.setRemoteDescription(any(),any())}answers{firstArg<SdpObserver>().onSetSuccess()}
        every{pc.createDataChannel(any(),any())}returns data
        val factory=mockk<PeerConnectionFactory>(relaxed=true)
        every{factory.createAudioSource(any())}returns mockk(relaxed=true)
        every{factory.createAudioTrack(any(),any())}returns track
        every{factory.createPeerConnection(any<PeerConnection.RTCConfiguration>(),any<PeerConnection.Observer>())}answers{observer=secondArg();pc}
        val fb=mockk<PeerConnectionFactory.Builder>(relaxed=true);every{PeerConnectionFactory.builder()}returns fb
        every{fb.setAudioDeviceModule(any())}returns fb;every{fb.createPeerConnectionFactory()}returns factory
        return WatchWebRtcMedia(app,listenOnly)
    }
    @Test fun webRtcOutputOnlyDisablesTheRecorderAndFeedsZeroThroughThePinnedCallback(){
        val media=webRtcMedia(true)
        runBlocking{media.connect({"v=0\r\nanswer\r\n"},{})}
        verify{module.setAudioRecordEnabled(false)}
        verify{track.setEnabled(false)}
        assertEquals("the app's own recorder is not used",0,builds.get())
        assertNotNull("the pinned external input",callback)
        verify{builder.setStopRecordingOnMute(true)}
        val parent=ByteBuffer.allocateDirect(976)
        for(i in 0 until parent.capacity())parent.put(i,0x5a.toByte())
        parent.position(8);parent.limit(968)
        val buffer=parent.slice() // one 960-byte frame, guarded at both ends
        fun frame(){
            for(i in 0 until buffer.capacity())buffer.put(i,0x37.toByte())
            buffer.position(19);buffer.limit(903)
            assertTrue("a real callback timestamp",callback!!.onBuffer(buffer,AudioFormat.ENCODING_PCM_16BIT,1,48000,0,0)>0)
            assertEquals(0,buffer.position());assertEquals(960,buffer.limit())
            assertTrue("every PCM byte, not only byte zero",(0 until buffer.capacity()).all{buffer.get(it)==0.toByte()})
            val guard=parent.duplicate();guard.clear()
            assertTrue("prefix not touched",(0 until 8).all{guard.get(it)==0x5a.toByte()})
            assertTrue("suffix not touched",(968 until 976).all{guard.get(it)==0x5a.toByte()})
        }
        frame();frame() // reused native frame is cleared on each invocation
        media.output(true);verify{module.setSpeakerMute(false)}
        media.mute(false);verify(exactly=0){module.setMicrophoneMute(false)}
        frame();media.silence();frame();media.close();frame()
        verify{module.release()}
        assertEquals(0,builds.get());assertEquals(0,starts.get());assertEquals(0,reads.get())
    }
    @Test fun webRtcOptedInUsesThePlatformInputThenOffMutesItForGood(){
        val media=webRtcMedia(false)
        runBlocking{media.connect({"v=0\r\nanswer\r\n"},{})}
        verify(exactly=0){module.setAudioRecordEnabled(false)}
        verify{builder.setStopRecordingOnMute(true)}
        verify{module.setMicrophoneMute(false)};verify{track.setEnabled(true)}
        assertNull("the input-positive control has no zero callback",callback)
        media.output(true)
        media.dropMicrophone()
        verify{module.setMicrophoneMute(true)};verify{track.setEnabled(false)}
        verify{module.setSpeakerMute(false)} // stopping input has not stopped output
        clearMocks(module,track,answers=false)
        media.mute(false)
        verify(exactly=0){module.setMicrophoneMute(false)}
        verify(exactly=0){track.setEnabled(true)}
        media.output(true);verify{module.setSpeakerMute(false)}
        media.close();verify{module.release()}
    }
}
