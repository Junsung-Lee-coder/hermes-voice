package com.rumi.hermesvoice.watch

import android.Manifest
import android.os.Looper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import io.mockk.*
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** What needs the new media and settings seams, so it could not run on the predecessor. Real Watch runtime and resident service; the Phone's packets, the peer and OS admission are simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchLiveLateMicR53RoboTest {
    private lateinit var app:WatchApp;private lateinit var live:WatchLiveVoiceRuntime
    private val sent=ArrayList<ByteArray>();private val peers=ArrayList<Peer>()
    private var id="";private var seq=0L;private var media="m1";private var revision=100L
    private fun idle()=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    private class Peer:WatchLiveMedia {
        var dropped=false;var mic:((Boolean)->Unit)?=null
        override suspend fun connect(signal:suspend(String)->String,event:(String)->Unit){if(!dropped)mic?.invoke(true);signal("v=0\r\nwatch-offer\r\n");event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}")}
        override fun send(json:String)=true
        override fun observeMicrophone(listener:(Boolean)->Unit){mic=listener}
        override fun mute(muted:Boolean){}
        override fun dropMicrophone(){dropped=true}
        override fun output(enabled:Boolean){}
        override fun silence(){}
        override fun close(){}
    }
    private fun settings(lateMic:Boolean){revision++;app.applySettings(WatchSettings(watchLiveEnabled=true,revision=revision,lateReplyLiveMic=lateMic).toJson());live.settingsChanged();idle()}
    @Before fun setup(){
        app=RuntimeEnvironment.getApplication() as WatchApp
        app.localStore.putString("live_control_id","");app.localStore.putString("live_control_node","")
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        mockkStatic(Wearable::class);val messages=mockk<MessageClient>()
        every{messages.sendMessage(any(),any(),any())}answers{sent+=thirdArg<ByteArray>();Tasks.forResult(1)}
        every{Wearable.getMessageClient(any<android.content.Context>())}returns messages
        live=WatchLiveVoiceRuntime(app){"phone"};live.admission={live.admitted(it)}
        live.routeFactory={object:WatchLiveRoute{override fun open()=true;override fun valid()=true;override fun close(){}}}
        live.mediaFactory={Peer().also{peers+=it}}
        settings(false)
    }
    @After fun cleanup(){live.end();idle();WatchLiveVoiceService.running?.finish();app.scope.coroutineContext[Job]?.cancel();unmockkAll()}
    private fun packet(op:String,body:String="")=live.onStatus("phone",WatchLiveWire.packet(id,media,"phone-epoch",++seq,op,body))
    private fun control(){live.toggle();idle();id=sent.map{JSONObject(it.toString(Charsets.UTF_8))}.single{it.optString("op")=="start"}.getString("id")}
    private fun open(next:String,options:JSONObject){media=next;seq=0;packet("open",options.toString());idle();packet("answer","v=0\r\nanswer\r\n");idle()}
    private val automatic get()=JSONObject().put("automatic",true)
    @Test fun thePhonesSettingCrossesToTheReplica(){settings(true);assertTrue(app.settings.value.lateReplyLiveMic);settings(false);assertFalse(app.settings.value.lateReplyLiveMic)}
    @Test fun offAnAutomaticMediaHasNoCapture(){
        control();open("late",automatic)
        assertTrue(peers.single().dropped);assertFalse(live.state.value.inputActive)
    }
    @Test fun onWithCurrentAdmissionItAlsoListens(){
        settings(true);live.backgroundMicAdmitted={true};control();open("late",automatic)
        assertFalse(peers.single().dropped);assertTrue(live.state.value.inputActive)
    }
    @Test fun onWithoutAMicrophoneServiceHiddenItStillPlaysWithoutCapture(){
        settings(true);control();open("late",automatic)
        assertTrue(peers.single().dropped);assertEquals(1,peers.size)
    }
    @Test fun turningItOffDuringPlaybackDropsOnlyItsMicrophone(){
        settings(true);live.backgroundMicAdmitted={true};control();open("late",automatic)
        settings(false)
        assertTrue(peers.single().dropped);assertFalse(live.state.value.inputActive);assertTrue(live.state.value.active)
    }
    @Test fun thePhonesDropOpReachesTheMedia(){
        settings(true);live.backgroundMicAdmitted={true};control();open("late",automatic)
        packet("listen_only");idle()
        assertTrue(peers.single().dropped)
    }
    @Test fun aMediaTheWearerStartedKeepsItsMicrophoneWhateverTheSetting(){
        control();open("talk",JSONObject())
        assertFalse(peers.single().dropped);assertTrue(live.state.value.inputActive)
        settings(true);settings(false)
        assertFalse(peers.single().dropped);assertTrue(live.state.value.inputActive)
    }
    @Test fun changingTheSettingAloneOpensNothing(){settings(true);settings(false);assertEquals(0,peers.size);assertFalse(live.state.value.inputActive)}
    private fun residentStart():org.robolectric.android.controller.ServiceController<WatchLiveVoiceService>{
        app.onForeground(true);app.live.syncResident();idle()
        // Process restoration may already have queued a hidden, non-microphone resident.
        // Android delivers each request to the same service; do not mistake the first
        // queued request for the later foreground microphone-type request.
        val starts=ArrayList<android.content.Intent>()
        var next=shadowOf(app).nextStartedService
        while(next!=null){
            if(next.component?.className==WatchLiveVoiceService::class.java.name)starts+=next
            next=shadowOf(app).nextStartedService
        }
        assertTrue("Live ON starts this Watch's resident service",starts.isNotEmpty())
        assertTrue("the visible app requests the microphone type, not capture",starts.any{it.getBooleanExtra("microphone",false)})
        val controller=org.robolectric.Robolectric.buildService(WatchLiveVoiceService::class.java,starts.first()).create().startCommand(0,1)
        starts.drop(1).forEachIndexed{index,intent->controller.get().onStartCommand(intent,0,index+2)}
        return controller
    }
    @Test fun liveOnIsResidentWithNoMedia(){
        val service=residentStart().get()
        assertSame(service,WatchLiveVoiceService.running);assertTrue(service.resident);assertTrue(service.microphoneHeld);assertEquals(0,peers.size)
    }
    @Test fun aMediasEndLeavesTheResidentServiceAndLiveOffEndsIt(){
        val service=residentStart().get()
        service.callEnded();assertSame(service,WatchLiveVoiceService.running)
        revision++;app.applySettings(WatchSettings(watchLiveEnabled=false,revision=revision).toJson());idle()
        assertNull(WatchLiveVoiceService.running)
    }
}
