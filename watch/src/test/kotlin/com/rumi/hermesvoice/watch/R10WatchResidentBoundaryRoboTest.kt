package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.*
import kotlinx.coroutines.Job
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
import java.time.Duration

/** The Watch's resident and media lifecycle through its real settings intake, default admission and service. Simulated: the Phone's packets, the peer and the OS's answers. Nothing here shows a device, a provider or background survival. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@LooperMode(LooperMode.Mode.PAUSED)
class R10WatchResidentBoundaryRoboTest {
    private lateinit var app:WatchApp;private lateinit var live:WatchLiveVoiceRuntime
    private val sent=ArrayList<ByteArray>();private val peers=ArrayList<Peer>();private val intents=ArrayList<Intent>()
    private var id="";private var seq=0L;private var media="m1";private var revision=100L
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
    private fun settings(on:Boolean=true,lateMic:Boolean=false){revision++;app.applySettings(WatchSettings(watchLiveEnabled=on,revision=revision,lateReplyLiveMic=lateMic).toJson());idle()}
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
        live.mediaFactory={Peer().also{peers+=it}}
        settings()
        drain();intents.clear()
    }
    @After fun cleanup(){live.end();idle();WatchLiveVoiceService.running?.finish();app.scope.coroutineContext[Job]?.cancel();unmockkAll()}
    private fun drain(){var n=shadowOf(app).nextStartedService;while(n!=null){intents+=n;n=shadowOf(app).nextStartedService}}
    private fun take(match:(Intent)->Boolean):Intent?{drain();return intents.firstOrNull(match)?.also{intents-=it}}
    private fun isLive(i:Intent)=i.component?.className==WatchLiveVoiceService::class.java.name
    private fun residentIntent()=take{isLive(it)&&it.action?.endsWith("LIVE_RESIDENT")==true}
    private fun generationIntent()=take{isLive(it)&&it.action==null&&it.hasExtra("generation")}
    private fun resident(microphone:Boolean)=Robolectric.buildService(WatchLiveVoiceService::class.java,WatchLiveVoiceService.resident(app,microphone)).create().startCommand(0,1).get()
    private fun notification():Notification{val n=shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(49);assertNotNull("the service's notification",n);return n}
    private fun text(n:Notification)=n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    private fun actions(n:Notification)=n.actions.orEmpty().map{it.title.toString()}
    private fun packet(op:String,body:String="")=live.onStatus("phone",WatchLiveWire.packet(id,media,"phone-epoch",++seq,op,body))
    private fun starts()=sent.mapNotNull{runCatching{JSONObject(it.toString(Charsets.UTF_8))}.getOrNull()}.filter{it.optString("op")=="start"}
    private fun control(){live.toggle();idle();id=starts().last().getString("id")}
    private fun open(next:String,options:JSONObject){media=next;seq=0;packet("open",options.toString());idle()}
    private fun answer(){packet("answer","v=0\r\nanswer\r\n");idle()}
    private val automatic get()=JSONObject().put("automatic",true)
    private fun refused()=sent.mapNotNull{WatchLiveWire.parse(it)}.any{it.op=="refused"}
    private fun receive(raw:String){
        val item=mockk<DataItem>();every{item.uri}returns android.net.Uri.parse("wear://r10-phone"+WatchLinkPaths.SETTINGS)
        val map=DataMap();map.putString("json",raw)
        val mapped=mockk<DataMapItem>();every{mapped.dataMap}returns map
        mockkStatic(DataMapItem::class);every{DataMapItem.fromDataItem(item)}returns mapped
        val event=mockk<DataEvent>();every{event.type}returns DataEvent.TYPE_CHANGED;every{event.dataItem}returns item
        val buffer=mockk<DataEventBuffer>();every{buffer.iterator()}answers{mutableListOf(event).iterator()}
        val listener=Robolectric.buildService(WatchListenerService::class.java).create()
        try{listener.get().onDataChanged(buffer);idle()}finally{listener.destroy()}
    }

    // R10-01: the Phone's switch reaches a hidden Watch through the retained settings item.
    @Test fun R01_theRetainedSettingsItemStartsTheNonMicrophoneResidentWhileHidden(){
        settings(on=false);drain();intents.clear()
        revision++;receive(WatchSettings(watchLiveEnabled=true,revision=revision).toJson())
        val intent=residentIntent()
        assertNotNull("a hidden Live ON still asks for its resident service",intent)
        assertFalse("the microphone type waits for the screen",intent!!.getBooleanExtra("microphone",true))
        assertEquals(0,peers.size);assertFalse(app.voice.capturing)
    }
    @Test fun phoneReplicatedOffThenOnClearsAnOrdinaryEndOnlyAfterSuccessfulResidentStart() {
        val first = resident(false)
        live.end() // no control remains when the Phone's OFF arrives
        val ended = "Watch Live ended; Hermes work continues"
        assertEquals(ended, live.state.value.status)
        receive(WatchSettings(watchLiveEnabled=false, revision=++revision).toJson())
        assertFalse(app.settings.value.watchLiveEnabled)
        assertTrue(shadowOf(first).isStoppedBySelf)
        assertEquals(ended, live.state.value.status)
        drain(); intents.clear()
        receive(WatchSettings(watchLiveEnabled=true, revision=++revision).toJson())
        assertTrue(app.settings.value.watchLiveEnabled)
        assertEquals(ended, live.state.value.status)
        val intent = checkNotNull(residentIntent())
        val restarted = Robolectric.buildService(WatchLiveVoiceService::class.java, intent).create().startCommand(0, 1).get()
        assertTrue(restarted.resident)
        assertEquals("Watch Live", live.state.value.status)
        assertFalse(live.state.value.active || live.state.value.pending)
        assertTrue(peers.isEmpty())
    }
    @Test fun R01_aHiddenRefusalIsSaidAndTheNextVisitTriesAgain(){
        settings(on=false)
        mockkStatic(ContextCompat::class)
        every{ContextCompat.startForegroundService(any(),any())}throws IllegalStateException("synthetic background refusal")
        settings(on=true)
        assertTrue("not pretended: ${live.state.value.status}",live.state.value.status.contains("notification service"))
        assertNull(WatchLiveVoiceService.running)
        unmockkStatic(ContextCompat::class);drain();intents.clear()
        app.onForeground(true);idle()
        val intent = residentIntent()
        assertNotNull("the next visit tries again",intent)
        val retry = Robolectric.buildService(WatchLiveVoiceService::class.java, intent!!).create().startCommand(0, 1).get()
        assertTrue(retry.resident)
        assertEquals("the retry worked, so the refusal is over","Watch Live",live.state.value.status)
    }

    // R10-02: a service an ordinary media admitted takes up the enabled resident role.
    @Test fun R02_anOrdinaryMediasHangupLeavesTheEnabledResident(){
        control();open("talk",JSONObject())
        val intent=generationIntent();assertNotNull("the default admission asks for the service",intent)
        val service=Robolectric.buildService(WatchLiveVoiceService::class.java,intent).create().startCommand(0,1).get();idle()
        assertEquals(1,peers.size)
        live.hangup();idle()
        assertFalse("a hang-up ends media only",shadowOf(service).isStoppedBySelf);assertSame(service,WatchLiveVoiceService.running)
    }
    @Test fun G_liveOffAfterAnOrdinaryMediaEndsTheService(){
        control();open("talk",JSONObject())
        val service=Robolectric.buildService(WatchLiveVoiceService::class.java,generationIntent()).create().startCommand(0,1).get();idle()
        live.hangup();idle();settings(on=false)
        assertTrue(shadowOf(service).isStoppedBySelf);assertNull(WatchLiveVoiceService.running)
    }

    // R10-03: the notification says and offers what is up.
    @Test fun R03_aMicrophoneMediaUnderTheResidentSaysSoAndOffersEnd(){
        resident(true)
        control();open("talk",JSONObject());answer()
        val n=notification()
        assertFalse(text(n),text(n).contains("no call or microphone"));assertTrue("End Live: ${actions(n)}","End Live" in actions(n))
    }
    @Test fun R03_anOutputOnlyMediaSaysMicrophoneOff(){
        resident(false)
        control();open("late",automatic);answer()
        assertEquals(1,peers.size);assertTrue(peers.single().dropped)
        val n=notification()
        assertTrue(text(n),text(n).contains("microphone off"));assertTrue("End Live: ${actions(n)}","End Live" in actions(n))
    }
    @Test fun R03_theNotificationsEndEndsMediaAndKeepsTheResident(){
        val service=resident(true)
        control();open("talk",JSONObject());answer()
        val end=notification().actions.orEmpty().firstOrNull{it.title.toString()=="End Live"}
        assertNotNull("End Live is offered",end)
        service.onStartCommand(shadowOf(end!!.actionIntent).savedIntent,0,7);idle()
        assertTrue(peers.single().closed);assertSame(service,WatchLiveVoiceService.running);assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue(text(notification()),text(notification()).contains("Ready for replies"))
    }
    @Test fun R03_aRepeatedResidentStartDoesNotOverwriteTheMediasNotification(){
        control();open("talk",JSONObject())
        val service=Robolectric.buildService(WatchLiveVoiceService::class.java,generationIntent()).create().startCommand(0,1).get();idle()
        service.onStartCommand(WatchLiveVoiceService.resident(app,false),0,2);idle()
        assertTrue("still the media's: ${text(notification())}","End Live" in actions(notification()))
    }

    // R10-09: a late or failed request cannot stop what is already valid.
    @Test fun R09_aStaleRequestDoesNotStopTheResident(){
        val service=resident(false)
        service.onStartCommand(Intent(app,WatchLiveVoiceService::class.java).putExtra("generation",999_999L),0,2)
        assertFalse(shadowOf(service).isStoppedBySelf);assertSame(service,WatchLiveVoiceService.running)
    }
    @Test fun R09_aRefusedMediaAdmissionDoesNotStopTheResident(){
        val service=resident(false)
        control();open("talk",JSONObject())
        val intent=generationIntent();assertNotNull(intent)
        mockkStatic(ServiceCompat::class);every{ServiceCompat.startForeground(any(),any(),any(),any())}throws SecurityException("synthetic refusal")
        service.onStartCommand(intent,0,9);idle()
        assertTrue("that media was refused",refused())
        assertFalse(shadowOf(service).isStoppedBySelf);assertSame(service,WatchLiveVoiceService.running);assertTrue(service.resident)
    }
    @Test fun G_anUnadmittedFailedServiceStillStops(){
        control();open("talk",JSONObject())
        val intent=generationIntent();assertNotNull(intent)
        mockkStatic(ServiceCompat::class);every{ServiceCompat.startForeground(any(),any(),any(),any())}throws SecurityException("synthetic refusal")
        val service=Robolectric.buildService(WatchLiveVoiceService::class.java).create().get()
        service.onStartCommand(intent,0,1);idle()
        assertTrue(shadowOf(service).isStoppedBySelf);assertNull(WatchLiveVoiceService.running)
    }

    // R10-07: an output-only media holds the speaker, not the microphone: a wake episode under way survives it.
    @Test fun R07_anOutputOnlyMediaDoesNotCancelAPendingWake(){
        resident(false)
        control();open("talk",JSONObject());answer()
        live.hangup();idle()
        // A real recognized request waits for its exact Phone claim verdict. Output-only
        // must retain both that claim and its held handoff, not merely avoid one helper call.
        app.voice.wake.qaFixtureRecognizer=true
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).setIsInteractive(true)
        revision++
        app.applySettings(app.settings.value.copy(wakeLocation=com.rumi.hermesvoice.core.settings.WakeLocation.BOTH,
            wakePatterns="루미",revision=revision).toJson())
        kotlinx.coroutines.runBlocking{app.refreshPhoneReachable()}
        app.voice.onUserOpened();val visit=app.voice.onActivityResumed();app.voice.onSettingsPulled(visit);idle(20)
        // onActivityResumed sends a real status probe. Its synthetic Phone answer
        // must clear that pending control before a wake window can legitimately open.
        live.onStatus("phone",JSONObject().put("v",1).put("id",id).put("epoch","phone-epoch").put("seq",1)
            .put("watch_audio",true).put("phone_audio",false).put("active",false).put("muted",false)
            .put("owes",true).put("end_reason","hangup").toString().toByteArray());idle(20)
        if(!app.voice.wake.wake.listening)throw IllegalStateException("fixture wake window did not open: pending=${live.state.value.pending},reachable=${app.phoneReachable.value},present=${app.voice.presence.present}")
        app.voice.wake.qaHeard("루미 합성 요청 확인",true);idle(20)
        val claim=sent.mapNotNull{com.rumi.hermesvoice.core.wake.WakeClaimMessage.decode(it)}
            .lastOrNull{it.op==com.rumi.hermesvoice.core.wake.WakeClaimMessage.Op.CLAIM}
            ?:throw IllegalStateException("fixture claim was not requested")
        if(!app.voice.wake.wake.episodePending)throw IllegalStateException("fixture has no held wake handoff")
        val before=starts().size
        open("late",automatic);answer()
        assertTrue(peers.last().dropped)
        assertTrue("the actual collector retained the pending episode",app.voice.wake.wake.episodePending)
        assertFalse("the same claim was not returned",sent.mapNotNull{com.rumi.hermesvoice.core.wake.WakeClaimMessage.decode(it)}
            .any{it.claimId==claim.claimId&&it.op==com.rumi.hermesvoice.core.wake.WakeClaimMessage.Op.RELEASE})
        app.onWakeVerdict("phone",com.rumi.hermesvoice.core.wake.WakeVerdictMessage(claim.claimId,
            com.rumi.hermesvoice.core.wake.ClaimVerdict.GRANTED,epoch=0).encode());idle(20)
        assertEquals("the retained handoff starts exactly one deliberate Watch call",before+1,starts().size)
        assertTrue("the output-only media gave way",peers.last().closed)
        assertFalse("the held handoff has transferred",app.voice.wake.wake.episodePending)
    }

    // R10-11: the opt-in's microphone refused: once, the reply goes on with no microphone.
    @Test fun R11_aRefusedMicrophoneTypeDowngradesOnceToOutputOnly(){
        settings(lateMic=true);val service=resident(false)
        live.backgroundMicAdmitted={true} // stands for a running wake session's type: the policy under test is the downgrade
        control();open("late",automatic)
        val intent=generationIntent();assertNotNull("the opt-in asked for a microphone service",intent)
        mockkStatic(ServiceCompat::class)
        every{ServiceCompat.startForeground(any(),any(),any(),any())}answers{if(arg<Int>(3) and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE!=0)throw SecurityException("synthetic microphone refusal");Unit}
        service.onStartCommand(intent,0,5);idle()
        assertFalse("not ended: ${live.state.value.status}",refused());assertEquals("one media",1,peers.size);assertTrue(peers.single().dropped)
    }
    @Test fun R11_aRefusedServiceStartDowngradesOnceToOutputOnly(){
        settings(lateMic=true);resident(false)
        live.backgroundMicAdmitted={true}
        control()
        mockkStatic(ContextCompat::class);every{ContextCompat.startForegroundService(any(),any())}throws IllegalStateException("synthetic background refusal")
        open("late",automatic)
        assertFalse("not ended: ${live.state.value.status}",refused());assertEquals("one media",1,peers.size);assertTrue(peers.single().dropped)
    }
    @Test fun G_outputRefusedTooEndsTheMediaWithoutAnotherTry(){
        settings(lateMic=true)
        live.backgroundMicAdmitted={true}
        control()
        mockkStatic(ContextCompat::class);every{ContextCompat.startForegroundService(any(),any())}throws IllegalStateException("synthetic background refusal")
        open("late",automatic)
        assertTrue(refused());assertEquals(0,peers.size)
    }
    @Test fun G_aDeliberateMediaIsNeverDowngraded(){
        control();open("talk",JSONObject())
        val service=Robolectric.buildService(WatchLiveVoiceService::class.java).create().get()
        mockkStatic(ServiceCompat::class);every{ServiceCompat.startForeground(any(),any(),any(),any())}throws SecurityException("synthetic refusal")
        service.onStartCommand(generationIntent(),0,1);idle()
        assertTrue(refused());assertEquals(0,peers.size)
    }

    // R10-06: Talk and wake against an output-only media on this Watch.
    @Test fun G_talkEndsTheOutputOnlyMediaAndTheNextTalkAsksForTheMicrophone(){
        resident(false)
        control();open("late",automatic);answer();assertTrue(peers.single().dropped)
        assertTrue(app.voice.onTalkPressed());idle()
        assertTrue(peers.single().closed)
        val before=starts().size
        assertTrue(app.voice.onTalkPressed());idle()
        assertEquals("a new control",before+1,starts().size);id=starts().last().getString("id")
        open("talk",JSONObject())
        val intent=generationIntent();assertNotNull("this media needs the microphone type",intent)
        assertFalse("the setting being off does not mute a deliberate call",intent!!.getBooleanExtra("listen_only",true))
    }
    @Test fun G_aValidWakeTakesOverAnOutputOnlyMedia(){
        resident(false)
        control();open("late",automatic);answer()
        val before=starts().size
        assertTrue(live.start(wakeTurn=true));idle()
        assertTrue(peers.single().closed)
        assertEquals("a new control",before+1,starts().size)
    }

    // R10-12: an output-only media does not claim the Watch's microphone.
    @Test fun R12_anOutputOnlyMediaClaimsNoMicrophoneInItsStatus(){
        resident(false)
        control();open("late",automatic)
        assertFalse(live.state.value.status,live.state.value.status.contains("microphone…"))
        answer()
        assertTrue(live.state.value.status,live.state.value.status.contains("microphone off"))
    }
    @Test fun R12_theOptInGoingOffDuringItsMediaChangesTheWords(){
        settings(lateMic=true);resident(true)
        control();open("late",automatic);answer()
        assertFalse("listening: ${peers.single().dropped}",peers.single().dropped)
        settings(lateMic=false)
        assertTrue(peers.single().dropped)
        assertTrue(live.state.value.status,live.state.value.status.contains("microphone off"))
        assertTrue(text(notification()),text(notification()).contains("microphone off"))
    }
    @Test fun R12_theIdleWordsPromiseNoMicrophone(){
        var clock=1_000L;live.now={clock}
        resident(false)
        control();open("late",automatic);answer()
        clock+=61_000;live.checkLifetime()
        assertTrue(live.state.value.status,live.state.value.status.contains("idle"))
        assertFalse(live.state.value.status,live.state.value.status.contains("microphone"))
    }
}
