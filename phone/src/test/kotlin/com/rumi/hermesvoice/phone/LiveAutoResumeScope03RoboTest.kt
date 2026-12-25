package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class LiveAutoResumeScope03RoboTest:PhoneRoboBase(){
    private var now=1000L
    private val media=ArrayList<Media>()
    /** Whether the provider confirms and voices each answer. Off, an answer stays owed after its call. */
    private var confirms=false
    private class Media(private val confirms:Boolean):LiveTransport{
        var receive:((String)->Unit)?=null;var activity:((Boolean)->Unit)?=null;var mic:((Boolean)->Unit)?=null
        var silenced=false;val packets=java.util.concurrent.ConcurrentLinkedQueue<String>()
        override fun observeActivity(listener:(Boolean)->Unit){activity=listener}
        override fun observeMicrophone(listener:(Boolean)->Unit){mic=listener}
        override suspend fun connect(history:JSONArray,event:(String)->Unit){receive=event;mic?.invoke(true);event("{\"type\":\"session.started\",\"session\":{\"id\":\"new-provider\"}}")}
        override fun send(json:String):Boolean{
            packets+=json;val packet=JSONObject(json);val type=packet.optString("type")
            if(confirms&&type.endsWith(".append")){
                receive?.invoke(JSONObject().put("type",type.removeSuffix(".append")+".appended").put("event_id","ack-"+packet.getString("event_id")).put("client_event_id",packet.getString("event_id")).toString())
                speakTestReport(packet,receive)
            }
            return true
        }
        override fun mute(muted:Boolean){mic?.invoke(!muted)};override fun output(enabled:Boolean){};override fun silence(){silenced=true;mic?.invoke(false)};override fun close(){}
    }
    @Before fun setUp(){
        baseSetUp();shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs={now}
        app.live.transportFactory={Media(confirms).also{media+=it}}
        app.live.routeFactory={object:LiveRoute{override fun open()=true;override fun valid()=true;override fun close(){}}}
        app.live.admission={app.live.admitted(it)}
        // These resumes are about the microphone: the owner's late-reply opt-in, under current admission.
        app.live.backgroundMicAdmitted={true}
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled=true,lateReplyLiveMic=true))
    }
    @After fun tearDown(){app.live.end();settle();baseTearDown()}
    private fun ready(target:String){assertTrue(app.live.start());assertTrue(await{app.live.state.value.ready&&app.live.state.value.inputActive});app.live.bindSession(target);assertTrue(await{app.live.state.value.boundSessionId==target})}
    private fun idleLive(){now+=app.settings.watchSettings().liveIdleSeconds*1000;app.live.checkLifetime();assertFalse(app.live.active);assertEquals("idle",app.live.state.value.endReason)}
    private fun arrival(target:String,uid:String){
        fake.injectFinalRow(target,"late-$uid",1_800_000_000.0,uid)
        val done=java.util.concurrent.atomic.AtomicBoolean(false)
        app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }
        assertTrue("actual canonical reconciliation returned",await{done.get()})
    }

    @Test fun actualCanonicalRecoveryAfterIdleReopensLiveAndMicOnceAndAllowsImmediateNewReply(){
        val target=conversation("alpha");ready(target);idleLive();arrival(target,"one")
        assertTrue(await{media.size==2&&app.live.state.value.ready&&app.live.state.value.inputActive&&app.live.state.value.boundSessionId==target})
        assertTrue(await{media.last().packets.any{it.contains("late-one")&&JSONObject(it).optString("type")=="session.commentary.append"}})
        assertTrue(media.last().packets.filter{JSONObject(it).optString("type")=="session.commentary.append"}.all{JSONObject(it).isNull("delegation_id")})
        app.finalRecovery.requestReconcile();settle();assertEquals(2,media.size);assertTrue(fake.prompts.isEmpty())
        media[0].receive!!("{\"type\":\"session.delegation.created\",\"offset_ms\":500,\"delegation\":{\"id\":\"old\",\"type\":\"delegation\",\"target\":\"client\"}}")
        media.last().receive!!("{\"type\":\"session.input_transcript.delta\",\"delta\":\"follow up\",\"start_ms\":0,\"end_ms\":100}")
        media.last().receive!!("{\"type\":\"session.delegation.created\",\"offset_ms\":200,\"delegation\":{\"id\":\"new\",\"type\":\"delegation\",\"target\":\"client\"}}")
        // PHONE-R2-01 migration: the resumed bound conversation takes the immediate spoken reply without a Phone tap; the
        // optional manual control can no longer resend it. The retired provider's "old" delegation still submits nothing.
        assertTrue(await{fake.prompts.size==1});assertEquals(target,fake.prompts.single().first)
        app.live.confirm("new",target,"follow up");settle();assertEquals(1,fake.prompts.size)
        assertEquals("follow up",fake.prompts.single().second);assertEquals(0,fake.speakRequests.get())
    }
    @Test fun explicitEndAndOffAfterIdleRevokeLateMicrophonePermission(){
        val target=conversation("alpha");ready(target);idleLive();app.live.end();arrival(target,"explicit");settle();assertEquals(1,media.size)
        ready(target);idleLive();PhoneViewModel(app).setLiveMode(com.rumi.hermesvoice.core.VoiceOrigin.PHONE,false)
        arrival(target,"off");settle();assertEquals(2,media.size);assertFalse(app.live.active)
    }
    @Test fun aMissingPermissionPlaysWithNoMicrophoneAndABackgroundAdmissionRefusalKeepsFinalWithoutFallbackOrRetry(){
        // The first answer is confirmed and heard. Unconfirmed, it would still be owed and take a start of its own below.
        confirms=true
        val target=conversation("alpha");ready(target);idleLive();shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        arrival(target,"denied");assertTrue(await{media.size==2&&app.live.state.value.ready&&app.live.state.value.listenOnly});assertFalse(app.phoneMic.occupied)
        assertTrue(await{media.last().packets.any{it.contains("late-denied")}});settle();idleLive()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO);ready(target);idleLive()
        // No background microphone admission. The one playback-only start itself is refused.
        app.live.backgroundMicAdmitted={false}
        var attempts=0
        app.live.admission={attempts++;throw IllegalStateException("synthetic OS background admission refusal")}
        arrival(target,"background");assertTrue(await{attempts==1&&!app.live.active});assertFalse(app.live.state.value.endFailed);assertTrue(app.live.state.value.status.isBlank());assertEquals(3,media.size);assertFalse(app.phoneMic.occupied)
        app.finalRecovery.requestReconcile();app.live.onForeground();settle();assertEquals(1,attempts);assertEquals(3,media.size);assertTrue(fake.prompts.isEmpty());assertEquals(0,fake.speakRequests.get())
    }
    @Test fun aRefusedStartSpendsOnlyTheAnswerItCarriedAndNeitherAnswerIsRetried(){
        val target=conversation("alpha");ready(target);idleLive();arrival(target,"unconfirmed")
        assertTrue(await{media.size==2&&media.last().packets.any{it.contains("late-unconfirmed")}})
        app.live.backgroundMicAdmitted={false}
        var attempts=0
        app.live.admission={attempts++;throw IllegalStateException("synthetic OS background admission refusal")}
        // The provider never confirmed the first answer, so it is still owed and gets one more start.
        idleLive();app.finalRecovery.requestReconcile();assertTrue(await{attempts==1&&!app.live.active});settle();assertEquals(1,attempts)
        arrival(target,"next");assertTrue(await{attempts==2&&!app.live.active})
        repeat(3){app.finalRecovery.requestReconcile();app.live.onForeground();settle()}
        assertEquals("one start for each answer",2,attempts);assertEquals(2,media.size);assertFalse(app.live.state.value.endFailed)
        assertTrue(fake.prompts.isEmpty());assertEquals(0,fake.speakRequests.get())
    }
    @Test fun actualNavigationAndLogoutFencesRejectStaleBoundReply(){
        val target=conversation("alpha");val other=conversation("other");ready(target);idleLive()
        val model=PhoneViewModel(app);model.openOrResume(app.wiring().core.sessions.registry.find(other)!!)
        assertTrue(await{app.selectedConversationId==other});arrival(target,"wrong-conversation");settle();assertEquals(1,media.size)
        app.selectedConversationId=null;ready(target);idleLive();app.tokens.clear();app.invalidateSessionTitles();arrival(target,"old-auth");settle();assertEquals(2,media.size);assertFalse(app.live.active)
    }
    @Test fun oneSecondIdleGraceBeginsAtActualSessionStartedNotDuringNegotiation(){
        conversation("alpha");PhoneViewModel(app).setLiveIdleSeconds("1")
        var event:((String)->Unit)?=null
        app.live.transportFactory={object:LiveTransport{
            override suspend fun connect(history:JSONArray,receiver:(String)->Unit){event=receiver}
            override fun send(json:String)=true;override fun mute(muted:Boolean){};override fun output(enabled:Boolean){};override fun silence(){};override fun close(){}
        }}
        assertTrue(app.live.start());assertTrue(await{event!=null})
        now+=5000;app.live.checkLifetime()
        assertTrue("a connecting call has an independent deadline, not a one-second dialogue timeout",app.live.active)
        assertFalse(app.live.state.value.ready)
        event!!("{\"type\":\"session.started\",\"session\":{\"id\":\"p\"}}")
        assertTrue(await{app.live.state.value.ready})
        now+=999;app.live.checkLifetime();assertTrue(app.live.active)
        now++;app.live.checkLifetime();assertFalse(app.live.active);assertEquals("idle",app.live.state.value.endReason)
    }
    @Test fun actualEditableGraceUpdatesOneRuntimeTimerAndSpeechOutlastsGrace(){
        val target=conversation("alpha");val model=PhoneViewModel(app)
        model.setLiveIdleSeconds("60");assertEquals(60,app.settings.watchSettings().liveIdleSeconds);assertTrue(media.isEmpty())
        ready(target);now+=59999;app.live.checkLifetime();assertTrue(app.live.active)
        model.setLiveIdleSeconds("1");app.live.checkLifetime();assertFalse(app.live.active);assertEquals(1,media.size)
        ready(target)
        repeat(20){now+=900;media.last().activity!!(true);app.live.checkLifetime();assertTrue(app.live.active)}
        now+=1000;app.live.checkLifetime();assertFalse(app.live.active);assertEquals(2,media.size)
        app.live.checkLifetime();assertEquals(2,media.size)
    }
}
