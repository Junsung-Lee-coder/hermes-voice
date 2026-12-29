package com.rumi.hermesvoice.watch

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack as PlatformTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.core.app.ServiceCompat
import android.content.pm.ServiceInfo
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.core.live.WatchDirectLive
import com.rumi.hermesvoice.core.live.WatchRelayAudio
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeClaimMessage
import com.rumi.hermesvoice.core.wake.WakeVerdictMessage
import io.mockk.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.webrtc.DataChannel
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The opt-in ON automatic media on the real Watch runtime: a heard phrase keeps its claim and handoff, and whenever this Watch itself decides the media has no microphone it tells the Phone once.
 * Real: the runtime, the voice runtime's wake flow and its Live-state collector, the resident service, and in the default-factory tests the real WatchChannelMedia and WatchWebRtcMedia. Simulated: the Phone's packets,
 * the recognizer's results (a synthetic fixture recognizer), the stand-in Peer, the platform recorder and speaker, and the pinned WebRTC callback chain, which shows the SDK seam and not playback. The other side of the wire
 * is pinned in R22WatchOutputOnlyReportRoboTest. No device, provider or microphone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@LooperMode(LooperMode.Mode.PAUSED)
class R22WatchPendingWakeReportRoboTest {
    private class Setup(message:String):IllegalStateException(message)
    private lateinit var app:WatchApp;private lateinit var live:WatchLiveVoiceRuntime
    private val sent=ArrayList<ByteArray>();private val peers=ArrayList<Peer>()
    private var id="";private var seq=0L;private var media="m1";private var revision=100L
    private val release=CountDownLatch(1)
    private fun idle(ms:Long=100)=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private class Peer:WatchLiveMedia {
        var dropped=false;var closed=false
        override suspend fun connect(signal:suspend(String)->String,event:(String)->Unit){signal("v=0\r\nwatch-offer\r\n");event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}")}
        override fun send(json:String)=true
        override fun mute(muted:Boolean){}
        override fun dropMicrophone(){dropped=true}
        override fun output(enabled:Boolean){}
        override fun silence(){}
        override fun close(){closed=true}
    }
    private fun settings(lateMic:Boolean){revision++;app.applySettings(WatchSettings(watchLiveEnabled=true,revision=revision,lateReplyLiveMic=lateMic).toJson());idle()}
    @Before fun setup(){
        app=RuntimeEnvironment.getApplication() as WatchApp
        app.localStore.putString("live_control_id","");app.localStore.putString("live_control_node","")
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS)
        mockkStatic(Wearable::class);val messages=mockk<MessageClient>()
        val node=mockk<Node>();every{node.id}returns "phone";every{node.isNearby}returns true
        val caps=mockk<CapabilityClient>();val info=mockk<CapabilityInfo>();every{info.nodes}returns setOf(node)
        every{caps.getCapability(any(),any())}returns Tasks.forResult(info);every{Wearable.getCapabilityClient(any<android.content.Context>())}returns caps
        every{Wearable.getDataClient(any<android.content.Context>())}returns mockk<DataClient>(relaxed=true)
        every{Wearable.getChannelClient(any<android.content.Context>())}returns mockk<ChannelClient>(relaxed=true)
        every{messages.sendMessage(any(),any(),any())}answers{sent+=thirdArg<ByteArray>();Tasks.forResult(1)}
        every{Wearable.getMessageClient(any<android.content.Context>())}returns messages
        live=app.live
        live.routeFactory={object:WatchLiveRoute{override fun open()=true;override fun valid()=true;override fun close(){}}}
        realFactory=live.mediaFactory // the runtime's own default choice of media class
        live.mediaFactory={Peer().also{peers+=it}}
        settings(false)
    }
    private lateinit var realFactory:()->WatchLiveMedia
    @After fun cleanup(){release.countDown();downlinkGate.countDown();live.end();idle();WatchLiveVoiceService.running?.finish();app.scope.coroutineContext[Job]?.cancel();unmockkAll()}
    private fun resident(microphone:Boolean)=Robolectric.buildService(WatchLiveVoiceService::class.java,WatchLiveVoiceService.resident(app,microphone)).create().startCommand(0,1).get()
    private fun packet(op:String,body:String="")=live.onStatus("phone",WatchLiveWire.packet(id,media,"phone-epoch",++seq,op,body))
    private fun starts()=sent.mapNotNull{runCatching{JSONObject(it.toString(Charsets.UTF_8))}.getOrNull()}.filter{it.optString("op")=="start"}
    private fun control(){live.toggle();idle();id=starts().last().getString("id")}
    private fun open(next:String,options:JSONObject){media=next;seq=0;packet("open",options.toString());idle()}
    private fun answer(){packet("answer","v=0\r\nanswer\r\n");idle()}
    private val automatic get()=JSONObject().put("automatic",true)
    private fun upstream()=sent.mapNotNull{WatchLiveWire.parse(it)}
    private fun reports(of:String=media)=upstream().count{it.media==of&&it.op=="listen_only"}
    private fun claims()=sent.mapNotNull{WakeClaimMessage.decode(it)}
    /** Setup barrier: the current media offered, was answered and is connected, active and not pending on a stand-in peer that is still open. Nothing here is a behaviour result. */
    private fun connectedStandIn(of:String){
        if(!await{upstream().any{it.id==id&&it.media==of&&it.epoch=="phone-epoch"&&it.op=="offer"}})throw Setup("fixture did not offer $of")
        answer()
        if(!await{upstream().any{it.id==id&&it.media==of&&it.epoch=="phone-epoch"&&it.op=="connected"}}||!live.state.value.active||live.state.value.pending||peers.isEmpty()||peers.last().closed)
            throw Setup("fixture did not connect $of: ${live.state.value.status}")
    }

    /** Real wake fixture, as the output-only retention test has it, with the opt-in ON and a microphone-type resident: a real recognized request waits for its exact Phone claim verdict. */
    private fun phraseHeard():WakeClaimMessage{
        resident(true)
        control();open("talk",JSONObject());answer()
        live.hangup();idle()
        app.voice.wake.qaFixtureRecognizer=true
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).setIsInteractive(true)
        revision++
        app.applySettings(app.settings.value.copy(wakeLocation=WakeLocation.BOTH,wakePatterns="루미",lateReplyLiveMic=true,revision=revision).toJson())
        runBlocking{app.refreshPhoneReachable()}
        app.voice.onUserOpened();val visit=app.voice.onActivityResumed();app.voice.onSettingsPulled(visit);idle(20)
        live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",1)
            .put("watch_audio",true).put("phone_audio",false).put("active",false).put("muted",false)
            .put("owes",true).put("end_reason","hangup").toString().toByteArray());idle(20)
        if(!app.voice.wake.wake.listening)throw Setup("fixture wake window did not open: pending=${live.state.value.pending},reachable=${app.phoneReachable.value},present=${app.voice.presence.present}")
        app.voice.wake.qaHeard("루미 합성 요청 확인",true);idle(20)
        val claim=claims().lastOrNull{it.op==WakeClaimMessage.Op.CLAIM}?:throw Setup("fixture claim was not requested")
        if(!app.voice.wake.wake.episodePending)throw Setup("fixture has no held wake handoff")
        return claim
    }

    // R22-01: a phrase already heard is not given up to the opt-in's microphone.
    @Test fun R2201_onAPendingClaimAndHandoffSurviveAndTheOneDeliberateCallFollows(){
        val claim=phraseHeard();val before=starts().size
        open("late",automatic)
        assertTrue("the media yields to output only at its open",live.state.value.listenOnly)
        answer()
        assertTrue(peers.last().dropped)
        assertTrue("the actual collector retained the episode",app.voice.wake.wake.episodePending)
        assertFalse("the same claim was not returned",claims().any{it.claimId==claim.claimId&&it.op==WakeClaimMessage.Op.RELEASE})
        app.onWakeVerdict("phone",WakeVerdictMessage(claim.claimId,ClaimVerdict.GRANTED,epoch=0).encode());idle(20)
        assertEquals("the retained handoff starts exactly one deliberate Watch call",before+1,starts().size)
        assertTrue("the output-only media gave way",peers.last().closed)
        assertFalse(app.voice.wake.wake.episodePending)
    }
    @Test fun R2201_thePhoneHearsThatTheYieldedMediaHasNoMicrophone(){
        phraseHeard()
        open("late",automatic);answer()
        assertEquals(1,reports("late"))
    }
    @Test fun G_onWithNoEpisodeKeepsItsMicrophoneAndReportsNothing(){
        settings(true);resident(true)
        control();open("late",automatic);connectedStandIn("late")
        assertFalse(live.state.value.listenOnly);assertFalse(peers.single().dropped);assertEquals(0,upstream().count{it.op=="listen_only"})
    }
    @Test fun G_aDirectCallWithItsMicrophoneReportsNothing(){
        settings(true);resident(true)
        wifi();control()
        if(!starts().last().optBoolean(WatchDirectLive.START))throw Setup("fixture has no ordinary Watch audio route")
        open("late",automatic.put(WatchDirectLive.OPEN,true));connectedStandIn("late")
        assertFalse(live.state.value.listenOnly);assertFalse(peers.single().dropped);assertEquals(0,upstream().count{it.op=="listen_only"})
    }
    @Test fun G_aValidWakeCallReportsNothing(){
        settings(true);resident(true)
        if(!live.start(wakeTurn=true))throw Setup("fixture wake call was refused")
        idle();id=starts().last().getString("id")
        open("wake",JSONObject());connectedStandIn("wake")
        assertFalse(live.state.value.listenOnly);assertFalse(peers.single().dropped);assertEquals(0,upstream().count{it.op=="listen_only"})
    }

    // R22-02: every way this Watch decides by itself is said to the Phone, once.
    @Test fun R2202_hiddenWithNoMicrophoneTypeReportsListenOnly(){
        settings(true);resident(false)
        control();open("late",automatic);answer()
        assertTrue(peers.single().dropped);assertTrue(live.state.value.listenOnly)
        assertEquals("one-way, once",1,reports("late"))
    }
    @Test fun R2202_aRefusedMicrophoneServiceTypeReportsListenOnly(){
        settings(true);val service=resident(false)
        live.backgroundMicAdmitted={true}
        control();open("late",automatic)
        var intent:android.content.Intent?=null
        var next=shadowOf(app).nextStartedService
        while(next!=null){if(next.component?.className==WatchLiveVoiceService::class.java.name&&next.action==null&&next.hasExtra("generation"))intent=next;next=shadowOf(app).nextStartedService}
        assertNotNull("the opt-in asked for a microphone service",intent)
        mockkStatic(ServiceCompat::class)
        every{ServiceCompat.startForeground(any(),any(),any(),any())}answers{if(arg<Int>(3) and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE!=0)throw SecurityException("synthetic microphone refusal");Unit}
        service.onStartCommand(intent,0,5);idle()
        assertTrue(live.state.value.listenOnly)
        assertEquals("the downgrade is said",1,reports("late"))
    }
    @Test fun R2202_aMicrophoneTakenAtAdmissionPublishesListenOnlyAndReports(){
        settings(true);resident(true)
        mockkObject(app.voice);every{app.voice.capturing}returns true
        control();open("late",automatic)
        assertTrue("the published state, which the wake collector reads",live.state.value.listenOnly)
        assertEquals(1,reports("late"))
    }
    @Test fun G_thePhonesOwnOutputOnlyWordNeedsNoReport(){
        resident(false)
        control();open("late",automatic.put("listen_only",true));connectedStandIn("late")
        assertTrue(live.state.value.listenOnly);assertEquals(0,upstream().count{it.op=="listen_only"})
    }
    @Test fun G_thePhonesOwnWordNeedsNoReportEvenWhereThisWatchWouldHaveDecidedTheSame(){
        settings(true);resident(false)
        control();open("late",automatic.put("listen_only",true));connectedStandIn("late")
        assertTrue(live.state.value.listenOnly);assertEquals(0,upstream().count{it.op=="listen_only"})
    }
    @Test fun G_aDeliberateMediaNeverReports(){
        resident(true)
        control();open("talk",JSONObject());connectedStandIn("talk")
        assertFalse(live.state.value.listenOnly);assertEquals(0,upstream().count{it.op=="listen_only"})
    }
    @Test fun R2202_aSelfDowngradeReportIsBoundToItsOwnMediaIdentity(){
        settings(true);val service=resident(false)
        if(app.isInForeground||!service.resident||service.microphoneHeld)
            throw Setup("fixture must be hidden with a playback-only resident")
        wifi();control()
        if(!starts().last().optBoolean(WatchDirectLive.START))
            throw Setup("fixture has no ordinary Watch audio route")
        open("late",automatic.put(WatchDirectLive.OPEN,true))
        if(!await{upstream().any{it.id==id&&it.media=="late"&&it.epoch=="phone-epoch"&&it.op=="offer"}})
            throw Setup("fixture did not offer the current media")
        answer()
        if(!await{upstream().any{it.id==id&&it.media=="late"&&it.epoch=="phone-epoch"&&it.op=="connected"}}||
            !live.state.value.active||live.state.value.pending||peers.size!=1||peers.single().closed)
            throw Setup("fixture did not connect the current stand-in peer")
        // Positive R22-02 regression: 719 connects this media but emits no report.
        // Count every report, not only matching ones: a foreign/duplicate report must fail too.
        val reports=upstream().filter{it.op=="listen_only"}
        assertEquals("exactly one self-downgrade report",1,reports.size)
        val report=reports.firstOrNull()
        assertNotNull(report);assertEquals(id,report!!.id);assertEquals("late",report.media);assertEquals("phone-epoch",report.epoch)
    }
    /** The exact bytes this runtime emits. R22WatchOutputOnlyReportRoboTest feeds the same literal form to both real Phone consumers; the two apps never share one process, so this pin is what joins them. */
    @Test fun R2202_theEmittedReportHasTheWireFormThePhoneConsumes(){
        settings(true);resident(false)
        control();open("late",automatic);connectedStandIn("late")
        val raw=sent.filter{WatchLiveWire.parse(it)?.op=="listen_only"}
        assertEquals("exactly one emitted report",1,raw.size)
        val j=JSONObject(raw.single().toString(Charsets.UTF_8))
        assertEquals(setOf("v","id","media","epoch","seq","op","body"),j.keys().asSequence().toSet())
        assertEquals(2,j.getInt("v"));assertEquals(id,j.getString("id"));assertEquals("late",j.getString("media"));assertEquals("phone-epoch",j.getString("epoch"))
        assertEquals("listen_only",j.getString("op"));assertEquals("",j.getString("body"));assertTrue(j.getLong("seq")>0)
    }
    /** Oracle check, not a product result: the exact-one report assertion rejects an absent packet, a foreign tuple and a duplicate. */
    @Test fun G_theReportOracleRejectsAbsentForeignAndDuplicate(){
        fun exactlyOne(all:List<WatchLiveWire.Packet>){
            val reports=all.filter{it.op=="listen_only"}
            assertEquals(1,reports.size);val r=reports.single()
            assertEquals("control",r.id);assertEquals("late",r.media);assertEquals("phone-epoch",r.epoch)
        }
        val good=WatchLiveWire.Packet("control","late","phone-epoch",1,"listen_only","")
        exactlyOne(listOf(good))
        for(bad in listOf(emptyList<WatchLiveWire.Packet>(),listOf(good.copy(id="other")),listOf(good.copy(media="other")),listOf(good.copy(epoch="other")),listOf(good,good.copy(seq=2))))
            assertThrows(AssertionError::class.java){exactlyOne(bad)}
    }

    // The real media classes from the runtime's own default factory. A yielded call has no capture object and zero frames, and only after its output is shown healthy do those zeros mean anything.
    private val builds=AtomicInteger();private val recordStarts=AtomicInteger();private val reads=AtomicInteger();private val uplink=ByteArrayOutputStream()
    private val made=ArrayList<WatchLiveMedia>();private val frames=ArrayList<Int>();private var speakerAccepts=true
    private val downlinkGate=CountDownLatch(1)
    private fun await(done:()->Boolean):Boolean{val end=System.nanoTime()+5_000_000_000;while(System.nanoTime()<end){idle(50);if(done())return true;Thread.sleep(5)};return done()}
    private fun useRealFactory(){live.mediaFactory={realFactory().also{made+=it}}}
    private fun recorderDouble(){
        Class.forName("android.media.AudioRecord")
        mockkStatic(AudioRecord::class);every{AudioRecord.getMinBufferSize(any(),any(),any())}returns 3840
        mockkConstructor(AudioRecord.Builder::class);val record=mockk<AudioRecord>(relaxed=true)
        every{anyConstructed<AudioRecord.Builder>().setAudioSource(any())}answers{self as AudioRecord.Builder}
        every{anyConstructed<AudioRecord.Builder>().setAudioFormat(any())}answers{self as AudioRecord.Builder}
        every{anyConstructed<AudioRecord.Builder>().setBufferSizeInBytes(any())}answers{self as AudioRecord.Builder}
        every{anyConstructed<AudioRecord.Builder>().build()}answers{builds.incrementAndGet();record}
        every{record.state}returns AudioRecord.STATE_INITIALIZED;every{record.recordingState}returns AudioRecord.RECORDSTATE_RECORDING
        every{record.audioSessionId}returns 10
        every{record.startRecording()}answers{recordStarts.incrementAndGet();Unit}
        every{record.read(any<ByteArray>(),any(),any(),any())}answers{reads.incrementAndGet();Thread.sleep(5);thirdArg<Int>()}
    }
    private fun speakerDouble(){
        Class.forName("android.media.AudioTrack")
        mockkStatic(PlatformTrack::class);every{PlatformTrack.getMinBufferSize(any(),any(),any())}returns 3840
        mockkConstructor(PlatformTrack.Builder::class);val speaker=mockk<PlatformTrack>(relaxed=true)
        every{anyConstructed<PlatformTrack.Builder>().setAudioAttributes(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().setAudioFormat(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().setTransferMode(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().setBufferSizeInBytes(any())}answers{self as PlatformTrack.Builder}
        every{anyConstructed<PlatformTrack.Builder>().build()}returns speaker
        every{speaker.state}returns PlatformTrack.STATE_INITIALIZED
        every{speaker.write(any<ByteArray>(),any(),any(),any())}answers{val n=thirdArg<Int>();synchronized(frames){frames+=n};if(speakerAccepts)n else 0}
    }
    /** The exact relay channel of this control and media, with one correctly encoded seq 1 downlink frame that is withheld until the output is enabled, as it would otherwise be consumed silently. */
    private fun relayChannel(media:String,path:String?=null,refused:Boolean=false){
        val exact=WatchRelayAudio.Address(id,media,"phone-epoch","stream-1").path()
        val client=mockk<ChannelClient>(relaxed=true);val channel=mockk<ChannelClient.Channel>()
        every{channel.nodeId}returns "phone";every{channel.path}returns (path?:exact)
        val wire=ByteArrayOutputStream().also{WatchRelayAudio.write(DataOutputStream(it),WatchRelayAudio.DOWNLINK,LivePcmFrame(1,WatchRelayAudio.DOWNLINK_RATE,1,ByteArray(WatchRelayAudio.DOWNLINK_FRAME_BYTES)))}.toByteArray()
        val downlink=ByteArrayInputStream(wire)
        val source=object:InputStream(){
            private fun held(){downlinkGate.await(30,TimeUnit.SECONDS)}
            override fun read():Int{held();val b=downlink.read();if(b>=0)return b;release.await(30,TimeUnit.SECONDS);return -1}
            override fun read(b:ByteArray,off:Int,len:Int):Int{held();val n=downlink.read(b,off,len);if(n>0)return n;release.await(30,TimeUnit.SECONDS);return -1}
        }
        val sink=object:OutputStream(){override fun write(b:Int){synchronized(uplink){uplink.write(b)}};override fun write(b:ByteArray,off:Int,len:Int){synchronized(uplink){uplink.write(b,off,len)}}}
        every{client.openChannel(any(),any())}returns (if(refused)Tasks.forException<ChannelClient.Channel>(IllegalStateException("synthetic refused channel")) else Tasks.forResult(channel))
        every{client.getInputStream(channel)}returns Tasks.forResult(source as InputStream)
        every{client.getOutputStream(channel)}returns Tasks.forResult(sink as OutputStream)
        every{client.close(channel)}returns Tasks.forResult(null)
        every{Wearable.getChannelClient(any<android.content.Context>())}returns client
    }
    private fun uplinkBytes()=synchronized(uplink){uplink.size()}
    private fun written()=synchronized(frames){frames.toList()}
    /** Setup barrier for a real relay media: one actual WatchChannelMedia on the exact address offered, was answered and connected, then with its output enabled it wrote the full frame. Zero capture counters mean nothing before this holds. */
    private fun relayHealthy(of:String,answered:Boolean=true,outputOn:Boolean=true,frame:Boolean=true){
        if(!await{upstream().any{it.id==id&&it.media==of&&it.epoch=="phone-epoch"&&it.op=="offer"}})throw Setup("no offer on $of: ${live.state.value.status}")
        if(made.singleOrNull() !is WatchChannelMedia)throw Setup("the default factory did not make the one relay media: $made")
        if(answered)answerRelay()
        if(!await{upstream().any{it.id==id&&it.media==of&&it.op=="connected"}}||!live.state.value.active||live.state.value.pending)throw Setup("relay not connected: ${live.state.value.status}")
        if(outputOn){packet("output","true");idle()}
        if(frame)downlinkGate.countDown()
        if(!await{written()==listOf(WatchRelayAudio.DOWNLINK_FRAME_BYTES)})throw Setup("no full-frame speaker write: ${written()}")
        idle()
        if(!live.state.value.active||live.state.value.pending)throw Setup("the relay media did not stay up: ${live.state.value.status}")
    }
    private fun openRelay(of:String){open(of,automatic.put("stream","stream-1"))}
    private fun refusedByBarrier(act:()->Unit){assertThrows(Setup::class.java){act()}}
    private fun forBarrierControl(){recorderDouble();speakerDouble();settings(true);resident(true);control();useRealFactory()}

    @Test fun R2201_theRealChannelMediaOfAYieldedCallMakesNoRecorderAndNoUplink(){
        recorderDouble();speakerDouble()
        phraseHeard()
        relayChannel("late");useRealFactory();openRelay("late")
        relayHealthy("late")
        Thread.sleep(300);idle()
        assertEquals("the app's recorder is not made",0,builds.get())
        assertEquals(0,recordStarts.get());assertEquals(0,reads.get())
        assertEquals("not one uplink byte",0,uplinkBytes())
    }
    @Test fun G_theSameDefaultRelayMediaWithNoEpisodeCapturesAndSendsValidUplink(){
        recorderDouble();speakerDouble()
        settings(true);resident(true);control()
        relayChannel("late");useRealFactory();openRelay("late")
        relayHealthy("late")
        assertTrue("the microphone-positive path reads and sends",await{reads.get()>0&&uplinkBytes()>=WatchRelayAudio.FRAME_BYTES})
        assertFalse(live.state.value.listenOnly);assertTrue(builds.get()>=1)
        val first=WatchRelayAudio.read(DataInputStream(ByteArrayInputStream(synchronized(uplink){uplink.toByteArray()})),WatchRelayAudio.UPLINK)
        assertEquals(WatchRelayAudio.FRAME_BYTES,first.pcm.size)
    }
    @Test fun G_theBarrierRefusesWhereTheChannelCannotOpen(){
        forBarrierControl();relayChannel("late",refused=true);openRelay("late")
        refusedByBarrier{relayHealthy("late")}
        assertEquals(0,builds.get())
    }
    @Test fun G_theBarrierRefusesAWrongChannelAddress(){
        forBarrierControl();relayChannel("late",path=WatchRelayAudio.Address(id,"another","phone-epoch","stream-1").path());openRelay("late")
        refusedByBarrier{relayHealthy("late")}
    }
    @Test fun G_theBarrierRefusesAMediaWithNoAddress(){
        forBarrierControl();relayChannel("late");open("late",automatic)
        refusedByBarrier{relayHealthy("late")}
    }
    @Test fun G_theBarrierRefusesAConnectionNeverAnswered(){
        forBarrierControl();relayChannel("late");openRelay("late")
        refusedByBarrier{relayHealthy("late",answered=false)}
    }
    @Test fun G_theBarrierRefusesWithNoDownlinkFrame(){
        forBarrierControl();relayChannel("late");openRelay("late")
        refusedByBarrier{relayHealthy("late",frame=false)}
    }
    @Test fun G_theBarrierRefusesWhereOutputWasNeverEnabled(){
        forBarrierControl();relayChannel("late");openRelay("late")
        refusedByBarrier{relayHealthy("late",outputOn=false)}
    }
    @Test fun G_theBarrierRefusesASpeakerThatAcceptsNoFrame(){
        speakerAccepts=false
        forBarrierControl();relayChannel("late");openRelay("late")
        refusedByBarrier{
            relayHealthy("late")
            // The frame was offered to the speaker, which took none: the media then ends, which is no healthy output.
            if(!await{!live.state.value.active})throw AssertionError("a refused write must end the media")
            throw Setup("speaker refused the frame")
        }
    }

    // The pinned WebRTC callback chain, scripted. This shows the SDK seam and the zero frame; it shows no playback.
    private lateinit var module:JavaAudioDeviceModule
    private lateinit var inputTrack:org.webrtc.AudioTrack
    private var bufferCallback:JavaAudioDeviceModule.AudioBufferCallback?=null
    /** The Watch's default network is its own validated Wi-Fi. */
    private fun wifi(){
        val connectivity=app.getSystemService(ConnectivityManager::class.java);mockkObject(connectivity)
        val network=mockk<Network>();val capabilities=mockk<NetworkCapabilities>()
        every{connectivity.activeNetwork}returns network;every{connectivity.getNetworkCapabilities(any())}returns capabilities
        every{capabilities.hasCapability(any())}returns true
        every{capabilities.hasTransport(any())}answers{firstArg<Int>()==NetworkCapabilities.TRANSPORT_WIFI}
    }
    private fun webRtcSeam(){
        wifi()
        mockkStatic(PeerConnectionFactory::class);mockkStatic(JavaAudioDeviceModule::class)
        every{PeerConnectionFactory.initialize(any())}just Runs
        module=mockk(relaxed=true);inputTrack=mockk(relaxed=true);val b=mockk<JavaAudioDeviceModule.Builder>(relaxed=true)
        every{JavaAudioDeviceModule.builder(any())}returns b
        every{JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()}returns false
        every{JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()}returns false
        every{b.setAudioSource(any())}returns b;every{b.setAudioAttributes(any())}returns b
        every{b.setUseHardwareAcousticEchoCanceler(any())}returns b;every{b.setUseHardwareNoiseSuppressor(any())}returns b
        every{b.setAudioRecordStateCallback(any())}returns b
        every{b.setSamplesReadyCallback(any())}returns b;every{b.setPlaybackSamplesReadyCallback(any())}returns b
        every{b.setEnableVolumeLogger(any())}returns b;every{b.setStopRecordingOnMute(any())}returns b
        every{b.setSampleRate(any())}returns b;every{b.setInputSampleRate(any())}returns b;every{b.setUseStereoInput(any())}returns b;every{b.setUseStereoOutput(any())}returns b
        every{b.setAudioBufferCallback(any())}answers{bufferCallback=firstArg();b}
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
        every{factory.createAudioTrack(any(),any())}returns inputTrack
        every{factory.createPeerConnection(any<PeerConnection.RTCConfiguration>(),any<PeerConnection.Observer>())}answers{observer=secondArg();pc}
        val fb=mockk<PeerConnectionFactory.Builder>(relaxed=true);every{PeerConnectionFactory.builder()}returns fb
        every{fb.setAudioDeviceModule(any())}returns fb;every{fb.createPeerConnectionFactory()}returns factory
    }
    /** Setup barrier for a real direct media: the actual WatchWebRtcMedia offered its SDP, was answered, connected and stays up. */
    private fun directConnected(of:String){
        if(!await{upstream().any{it.id==id&&it.media==of&&it.epoch=="phone-epoch"&&it.op=="offer"&&it.body.startsWith("v=0")}})throw Setup("no direct offer on $of: ${live.state.value.status}")
        if(made.singleOrNull() !is WatchWebRtcMedia)throw Setup("the default factory did not make the one direct media: $made")
        answer()
        if(!await{upstream().any{it.id==id&&it.media==of&&it.op=="connected"}}||!live.state.value.active||live.state.value.pending)throw Setup("direct media not connected: ${live.state.value.status}")
    }
    /** One 960-byte frame in a reused native buffer, guarded at both ends: every PCM byte is zero, position and limit are the frame's and the guards are untouched. */
    private fun zeroFrame(callback:JavaAudioDeviceModule.AudioBufferCallback){
        val parent=ByteBuffer.allocateDirect(976)
        for(i in 0 until parent.capacity())parent.put(i,0x5a.toByte())
        parent.position(8);parent.limit(968)
        val buffer=parent.slice()
        for(i in 0 until buffer.capacity())buffer.put(i,0x37.toByte())
        buffer.position(19);buffer.limit(903)
        assertTrue("a real callback timestamp",callback.onBuffer(buffer,AudioFormat.ENCODING_PCM_16BIT,1,48000,0,0)>0)
        assertEquals(0,buffer.position());assertEquals(960,buffer.limit())
        assertTrue("every PCM byte",(0 until buffer.capacity()).all{buffer.get(it)==0.toByte()})
        val guard=parent.duplicate();guard.clear()
        assertTrue("prefix not touched",(0 until 8).all{guard.get(it)==0x5a.toByte()})
        assertTrue("suffix not touched",(968 until 976).all{guard.get(it)==0x5a.toByte()})
    }
    @Test fun R2201_theRealWebRtcMediaOfAYieldedCallDisablesTheRecorder(){
        phraseHeard()
        webRtcSeam();useRealFactory()
        open("late",automatic.put(WatchDirectLive.OPEN,true))
        directConnected("late")
        verify(exactly=1){module.setAudioRecordEnabled(false)}
        verify{inputTrack.setEnabled(false)}
        val callback=bufferCallback
        assertNotNull("the pinned external input",callback)
        zeroFrame(callback!!);zeroFrame(callback)
        packet("output","true");idle()
        verify{module.setSpeakerMute(false)}
        assertTrue("the call stays up",live.state.value.active)
    }
    @Test fun G_theSameDefaultWebRtcMediaWithNoEpisodeKeepsItsPlatformInput(){
        settings(true);resident(true);control()
        webRtcSeam();useRealFactory()
        open("late",automatic.put(WatchDirectLive.OPEN,true))
        directConnected("late")
        verify(exactly=0){module.setAudioRecordEnabled(false)}
        verify{inputTrack.setEnabled(true)}
        assertNull("the input-positive path has no zero callback",bufferCallback)
        packet("output","true");idle()
        verify{module.setSpeakerMute(false)}
        assertFalse(live.state.value.listenOnly)
    }
    private fun answerRelay(){packet("answer","phone-relay-ready");idle()}
}
