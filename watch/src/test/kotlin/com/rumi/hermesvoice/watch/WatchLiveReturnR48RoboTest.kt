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

/** A Watch hang-up closes this Watch's media at once and keeps the control a later Phone wake reopens; everything else that ends a call still clears it. Real Watch runtime; the Phone's packets, the peer and OS admission are simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchLiveReturnR48RoboTest {
    private lateinit var app:WatchApp;private lateinit var live:WatchLiveVoiceRuntime
    private val sent=ArrayList<ByteArray>();private val peers=ArrayList<Peer>();private val lostRoutes=ArrayList<()->Unit>()
    private var now=1000L;private var id="";private var seq=0L;private var media="m1"
    private fun idle()=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    private class Peer:WatchLiveMedia {
        var mic:((Boolean)->Unit)?=null;var activity:((Boolean)->Unit)?=null;var event:((String)->Unit)?=null
        var closed=false;var silenced=false;var muted=false;var output=false;val commands=ArrayList<String>()
        override suspend fun connect(signal:suspend(String)->String,event:(String)->Unit){
            this.event=event;mic?.invoke(true)
            assertEquals("v=0\r\nanswer\r\n",signal("v=0\r\nwatch-offer\r\n"))
            event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}")
        }
        override fun send(json:String):Boolean{commands+=json;return true}
        override fun observeActivity(listener:(Boolean)->Unit){activity=listener}
        override fun observeMicrophone(listener:(Boolean)->Unit){mic=listener}
        override fun mute(muted:Boolean){this.muted=muted;mic?.invoke(!muted)}
        override fun output(enabled:Boolean){output=enabled}
        override fun privateOutput(listener:((com.rumi.hermesvoice.core.live.LivePcmFrame)->Unit)?){if(listener!=null)output=false}
        override fun silence(){silenced=true;mic?.invoke(false)}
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
        live.routeFactory={lost->lostRoutes+=lost;object:WatchLiveRoute{override fun open()=true;override fun valid()=true;override fun close(){}}}
        live.mediaFactory={Peer().also{peers+=it}}
    }
    @After fun cleanup(){live.end();idle();app.scope.coroutineContext[Job]?.cancel();unmockkAll()}
    private fun start(){live.toggle();idle();val j=sent.map{JSONObject(it.toString(Charsets.UTF_8))}.single{it.optString("op")=="start"};id=j.getString("id");open("initial-"+java.util.UUID.randomUUID().toString())}
    private fun open(next:String){media=next;seq=0;packet("open");idle()}
    private fun packet(op:String,body:String="",source:String="phone")=live.onStatus(source,WatchLiveWire.packet(id,media,"phone-epoch",++seq,op,body))
    private fun ready(){start();assertEquals("v=0\r\nwatch-offer\r\n",sent.mapNotNull{WatchLiveWire.parse(it)}.single{it.op=="offer"}.body);packet("answer","v=0\r\nanswer\r\n");idle();assertTrue(live.state.value.inputActive);assertTrue(live.state.value.active)}
    private fun controls()=sent.map{JSONObject(it.toString(Charsets.UTF_8))}.filter{it.has("op")}
    private fun reopen(){open("m2");packet("answer","v=0\r\nanswer\r\n");idle()}
    @Test fun aHangupClosesMediaAtOnceAndTellsThePhoneItIsOne(){
        ready();live.toggle();idle()
        assertTrue(peers.single().closed);assertFalse(live.state.value.active);assertFalse(live.state.value.inputActive)
        assertEquals(true,controls().last{it.optString("op")=="end"}.opt("hangup"))
    }
    @Test fun aPhoneWakeAfterAHangupReopensTheSameOriginMicrophone(){
        ready();live.toggle();idle();reopen()
        assertEquals(2,peers.size);assertTrue(live.state.value.inputActive)
    }
    @Test fun thePhonesHangupStatusKeepsTheControl(){
        ready();live.toggle();idle()
        live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",99).put("active",false).put("muted",false).put("end_reason","hangup").put("watch_audio",true).put("phone_audio",false).toString().toByteArray());idle()
        reopen()
        assertEquals(2,peers.size);assertTrue(live.state.value.inputActive)
    }
    @Test fun thePhonesRevokingStatusClearsTheControl(){
        ready();live.toggle();idle()
        live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",99).put("active",false).put("muted",false).put("end_reason","explicit").put("watch_audio",true).put("phone_audio",false).toString().toByteArray());idle()
        reopen()
        assertEquals(1,peers.size);assertFalse(live.state.value.inputActive)
    }
    @Test fun liveOffAfterAHangupForbidsTheReopen(){
        ready();live.toggle();idle();live.setMode(false);idle();reopen()
        assertEquals(1,peers.size);assertFalse(live.state.value.inputActive)
    }
    @Test fun navigationDuringACallIsAHangupThatKeepsTheControl(){
        ready();live.navigationChanged();idle()
        assertTrue(peers.single().closed);assertFalse(live.state.value.inputActive)
        assertEquals(true,controls().last{it.optString("op")=="end"}.opt("hangup"))
        reopen();assertEquals(2,peers.size);assertTrue(live.state.value.inputActive)
    }
    @Test fun navigationAfterAHangupSendsNoEndAndKeepsTheControl(){
        ready();live.toggle();idle();sent.clear();live.navigationChanged();idle()
        assertTrue("browsing says nothing to the Phone",controls().none{it.optString("op")=="end"})
        reopen();assertEquals(2,peers.size);assertTrue(live.state.value.inputActive)
    }
    @Test fun navigationWithNothingOwedEndsTheControlWithoutARevocation(){
        ready();live.toggle();idle()
        live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",99).put("active",false).put("muted",false).put("end_reason","hangup").put("owes",false).put("watch_audio",true).put("phone_audio",false).put("status","Ended").toString().toByteArray());idle()
        sent.clear();live.navigationChanged();idle()
        val end=controls().single{it.optString("op")=="end"};assertEquals(true,end.opt("hangup"));assertEquals(true,end.opt("navigated"))
        reopen();assertEquals(1,peers.size)
    }
    @Test fun aResumeStatusSayingWorkIsOwedKeepsTheControl(){
        ready();live.toggle();idle();live.refresh();idle()
        live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",99).put("active",false).put("muted",false).put("end_reason","").put("owes",true).put("watch_audio",true).put("phone_audio",false).put("status","Previous Watch-controlled Live ended").toString().toByteArray());idle()
        reopen();assertEquals(2,peers.size);assertTrue(live.state.value.inputActive)
    }
    @Test fun cancellingAPendingReplacementDoesNotTakeOlderWorkBack(){
        ready();live.toggle();idle();sent.clear();live.toggle();idle();assertTrue(live.state.value.pending);live.toggle();idle()
        val ends=controls().filter{it.optString("op")=="end"};assertEquals(2,ends.size)
        assertTrue("every end says it is no revocation",ends.all{it.opt("hangup")==true})
    }
    private fun failedStatus(owes:Boolean?)=live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",99).put("media",media).put("active",false).put("muted",false).put("end_reason","failure").put("watch_audio",true).put("phone_audio",false).put("status","Live failed").apply{if(owes!=null)put("owes",owes)}.toString().toByteArray())
    @Test fun aFailureEndWithWorkOwedKeepsTheControlWithFreshAdmission(){
        ready();failedStatus(true);idle()
        assertTrue(peers.single().closed)
        reopen();assertEquals(2,peers.size);assertTrue(live.state.value.inputActive)
    }
    @Test fun aRefusalWithWorkOwedStillAllowsAFreshReopen(){
        ready();lostRoutes.last().invoke();idle();assertFalse(live.state.value.active)
        failedStatus(true);idle()
        reopen();assertEquals(2,peers.size);assertTrue(live.state.value.inputActive)
    }
    @Test fun aFailureEndWithNothingOwedStillClearsTheControl(){
        ready();failedStatus(false);idle()
        reopen();assertEquals(1,peers.size);assertFalse(live.state.value.inputActive)
    }
    @Test fun anOpenForAControlThisWatchNoLongerHasTellsThePhone(){
        ready();live.toggle();idle()
        live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",99).put("active",false).put("muted",false).put("end_reason","explicit").put("watch_audio",true).put("phone_audio",false).put("status","Ended").toString().toByteArray());idle()
        sent.clear();reopen()
        assertEquals(1,peers.size)
        assertEquals("the Phone hears the capability is gone",id,controls().last{it.optString("op")=="lost"}.getString("id"))
    }
    @Test fun aMissingMicrophonePermissionForbidsTheReopen(){
        ready();live.toggle();idle();shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO);reopen()
        assertEquals(1,peers.size);assertFalse(live.state.value.inputActive)
    }
    @Test fun theNextHoldAfterAHangupIsAFreshControl(){
        ready();live.toggle();idle();val old=id;sent.clear();live.toggle();idle()
        val start=controls().last{it.optString("op")=="start"};assertNotEquals(old,start.getString("id"))
    }
    @Test fun theStaleCallbacksOfAHungUpMediaDoNothing(){
        ready();val old=peers.single();live.toggle();idle();old.mic?.invoke(true);old.event?.invoke("{\"type\":\"session.started\"}");idle()
        assertFalse(live.state.value.active);assertFalse(live.state.value.inputActive)
    }
}
