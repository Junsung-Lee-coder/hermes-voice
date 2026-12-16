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

/** A late reply on this Watch plays without its microphone unless the wearer opted in. Real Watch runtime; the Phone's packets, the peer and OS admission are simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchLiveLateOutputR52RoboTest {
    private lateinit var app:WatchApp;private lateinit var live:WatchLiveVoiceRuntime
    private val sent=ArrayList<ByteArray>();private val peers=ArrayList<Peer>()
    private var now=1000L;private var id="";private var seq=0L;private var media="m1"
    private fun idle()=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    private class Peer:WatchLiveMedia {
        var mic:((Boolean)->Unit)?=null;var closed=false;var muted=false
        override suspend fun connect(signal:suspend(String)->String,event:(String)->Unit){signal("v=0\r\nwatch-offer\r\n");event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}")}
        override fun send(json:String)=true
        override fun observeMicrophone(listener:(Boolean)->Unit){mic=listener}
        override fun mute(muted:Boolean){this.muted=muted}
        override fun output(enabled:Boolean){}
        override fun silence(){}
        override fun close(){closed=true}
    }
    @Before fun setup(){
        app=RuntimeEnvironment.getApplication() as WatchApp
        app.localStore.putString("live_control_id","");app.localStore.putString("live_control_node","")
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        mockkStatic(Wearable::class);val messages=mockk<MessageClient>()
        every{messages.sendMessage(any(),any(),any())}answers{sent+=thirdArg<ByteArray>();Tasks.forResult(1)}
        every{Wearable.getMessageClient(any<android.content.Context>())}returns messages
        app.applySettings(WatchSettings(phoneLiveEnabled=false,watchLiveEnabled=true,revision=100).toJson());idle()
        live=WatchLiveVoiceRuntime(app){"phone"};live.now={now};live.admission={live.admitted(it)}
        live.routeFactory={object:WatchLiveRoute{override fun open()=true;override fun valid()=true;override fun close(){}}}
        live.mediaFactory={Peer().also{peers+=it}}
    }
    @After fun cleanup(){live.end();idle();app.scope.coroutineContext[Job]?.cancel();unmockkAll()}
    private fun packet(op:String,body:String="")=live.onStatus("phone",WatchLiveWire.packet(id,media,"phone-epoch",++seq,op,body))
    private fun control(){live.toggle();idle();id=sent.map{JSONObject(it.toString(Charsets.UTF_8))}.single{it.optString("op")=="start"}.getString("id")}
    private fun open(next:String,options:JSONObject){media=next;seq=0;packet("open",options.toString());idle()}
    private fun refused()=sent.mapNotNull{WatchLiveWire.parse(it)}.any{it.op=="refused"}
    @Test fun aListenOnlyOpenNeedsNoMicrophonePermission(){
        control();shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open("late",JSONObject().put("automatic",true).put("listen_only",true))
        assertFalse("output needs no microphone admission",refused());assertEquals(1,peers.size)
    }
    @Test fun anAutomaticOpenWithoutTheOptInIsListenOnlyWhateverThePhoneSaid(){
        control();shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open("late",JSONObject().put("automatic",true))
        assertFalse(refused());assertEquals(1,peers.size)
    }
    @Test fun controlAnOpenTheWearerStartedStillNeedsItsMicrophone(){
        control();shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        open("talk",JSONObject())
        assertTrue(refused());assertEquals(0,peers.size)
    }
}
