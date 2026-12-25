package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.diag.DiagClassified
import com.rumi.hermesvoice.core.diag.DiagFail
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.diag.LiveBound
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import io.mockk.*
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Real Phone control + authenticated HTTP API + canonical recovery, synthetic Watch/provider peers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class WatchLiveRelayRoboTest:PhoneRoboBase(){
    private val packets=java.util.concurrent.ConcurrentLinkedQueue<WatchLiveWire.Packet>()
    private val creates=AtomicInteger();private var now=1000L
    private val mediaFixtures=ArrayList<PhoneRelayFixture>()
    private var offerBody:JSONObject?=null;private var refusal=false
    private var selected:WatchLiveWire.Packet?=null;private var sequence=0L
    @Before fun setup(){
        baseSetUp();app.live.monotonicMs={now};app.live.admission={app.live.admitted(it)}
        // This class's automatic continuation is about the origin microphone: the owner's late-reply opt-in. Its default OFF is LiveReturnR51's M06 and WatchLiveLateMicR53.
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled=false,watchLiveEnabled=true,lateReplyLiveMic=true))
        val node=mockk<Node>();every{node.id}returns "watch-node"
        val info=mockk<CapabilityInfo>();every{info.nodes}returns setOf(node)
        val caps=mockk<CapabilityClient>();every{caps.getCapability(any(),any())}returns Tasks.forResult(info)
        every{Wearable.getCapabilityClient(any<Context>())}returns caps
        val messages=mockk<MessageClient>();every{messages.sendMessage(any(),any(),any())}answers{
            WatchLiveWire.parse(thirdArg<ByteArray>())?.let{packets+=it};Tasks.forResult(1)
        };every{Wearable.getMessageClient(any<Context>())}returns messages
        val original=fake.server.dispatcher
        fake.server.dispatcher=object:Dispatcher(){override fun dispatch(request:RecordedRequest):MockResponse{
            if(request.path=="/api/audio/voice-live/session"){
                creates.incrementAndGet();offerBody=JSONObject(request.body.readUtf8())
                if(refusal)return MockResponse().setResponseCode(503).setBody("synthetic uncertain creation")
                return MockResponse().setHeader("Content-Type","application/json").setBody(JSONObject().put("ok",true)
                    .put("session",JSONObject().put("id","synthetic-provider"))
                    .put("transport",JSONObject().put("type","webrtc").put("sdp","v=0\r\nanswer\r\n")).toString())
            };return original.dispatch(request)
        }}
    }
    @After fun cleanup(){app.live.end();mediaFixtures.forEach{it.close()};settle();baseTearDown()}
    private fun command(op:String){app.liveWatch.receive("watch-node",JSONObject().put("v",1).put("id","watch-call").put("op",op).put("probe","probe").toString().toByteArray())}
    private fun open(){command("start");assertTrue(await{packets.any{it.op=="open"}});selectNewest()}
    private fun selectNewest(){selected=packets.last{it.op=="open"};sequence=0;mediaFixtures+=PhoneRelayFixture(app,selected!!)}
    private fun incoming(op:String,body:String="",source:String="watch-node"){
        val p=selected!!;app.liveWatch.receive(source,WatchLiveWire.packet(p.id,p.media,p.epoch,++sequence,op,body))
    }
    private fun negotiate(){
        incoming("offer",com.rumi.hermesvoice.core.live.WatchRelayAudio.OFFER)
        assertTrue(await{packets.any{it.op=="answer"&&it.media==selected!!.media}})
        incoming("microphone","true");incoming("event","{\"type\":\"session.started\",\"session\":{\"id\":\"synthetic-provider\"}}")
        incoming("connected");assertTrue(await{app.live.state.value.ready&&app.live.state.value.inputActive})
        assertFalse(app.phoneMic.occupied);assertFalse(app.audio.microphoneClaimed(com.rumi.hermesvoice.core.VoiceOrigin.PHONE))
    }
    @Test fun watchOfferUsesSupportedAuthenticatedSessionCreationOnceAndNeverPhoneAudio(){
        conversation("alpha");open();negotiate()
        assertEquals("v=0\r\nphone-fixture-offer\r\n",offerBody!!.getString("sdp"));assertTrue(offerBody!!.getJSONArray("history").length()>0)
        incoming("offer","duplicate");settle();assertEquals(1,creates.get())
        app.live.setMuted(true);assertTrue(await{packets.any{it.op=="mute"&&it.body=="true"}})
        assertEquals(0,fake.speakRequests.get());assertTrue(fake.prompts.isEmpty())
    }
    @Test fun canonicalLateFinalAfterIdleCreatesFreshWatchMediaAndOriginMicrophoneWithoutResubmit(){
        val target=conversation("alpha");open();negotiate();app.live.bindSession(target)
        assertFalse(JSONObject(selected!!.body).optBoolean("quiet_failure"))
        assertTrue(await{app.live.state.value.boundSessionId==target});val first=selected!!.media
        now+=10000;app.live.checkLifetime();assertFalse(app.live.active)
        fake.injectFinalRow(target,"late Watch answer",1_800_000_000.0,"late-watch")
        val done=java.util.concurrent.atomic.AtomicBoolean(false)
        app.appScope.launch{try{app.finalRecovery.reconcile()}finally{done.set(true)}}
        assertTrue(await{done.get()&&packets.count{it.op=="open"}==2});selectNewest();assertNotEquals(first,selected!!.media);negotiate()
        assertTrue(JSONObject(selected!!.body).getBoolean("quiet_failure"))
        assertTrue(await{app.live.state.value.boundSessionId==target&&mediaFixtures.any{fx->fx.sent.any{it.contains("late Watch answer")}}})
        app.finalRecovery.requestReconcile();settle();assertEquals(2,creates.get());assertTrue(fake.prompts.isEmpty());assertFalse(app.settings.watchSettings().phoneLiveEnabled)
    }
    @Test fun endAfterIdleRevokesWatchFollowAndOldPeerCannotResume(){
        val target=conversation("alpha");open();negotiate();app.live.bindSession(target);assertTrue(await{app.live.state.value.boundSessionId==target})
        now+=10000;app.live.checkLifetime();command("end");settle()
        fake.injectFinalRow(target,"do not speak",1_800_000_000.0,"after-stop");app.finalRecovery.requestReconcile();settle()
        incoming("event","{\"type\":\"session.started\",\"session\":{\"id\":\"old\"}}")
        settle();assertFalse(app.live.active);assertEquals(1,creates.get());assertFalse(app.phoneMic.occupied)
    }
    @Test fun uncertainSdpCreationIsNotRetriedByDuplicateOfferOrWatchStart(){
        conversation("alpha");refusal=true;open();incoming("offer",com.rumi.hermesvoice.core.live.WatchRelayAudio.OFFER)
        assertTrue(await{creates.get()==1&&!app.live.active});incoming("offer","duplicate");command("start");settle()
        assertEquals(1,creates.get());assertFalse(app.phoneMic.occupied);assertTrue(fake.prompts.isEmpty())
    }
    @Test fun endBeforeWatchOfferCannotCreateUsingRetiredConversationOrNewCredentials(){
        conversation("alpha");open();app.live.end()
        incoming("offer","v=0\r\nlate-offer\r\n");settle()
        assertEquals(0,creates.get());assertFalse(app.live.active);assertFalse(app.phoneMic.occupied)
    }
    @Test fun wrongNodeAndWrongMediaCannotCreateProviderSession(){
        conversation("alpha");open();incoming("offer","bad","other-node");settle();assertEquals(0,creates.get())
        val p=selected!!;app.liveWatch.receive("watch-node",WatchLiveWire.packet(p.id,"other-media",p.epoch,1,"offer","bad"));settle();assertEquals(0,creates.get())
    }

    // The Watch-relay/provider caller keeps its typed setup observation; wire words keep these readable without new symbols.
    private fun liveSetupEvents()=app.diagnostics.log.snapshot().filter{it.code.wire=="live_setup_failed"}
    @Test fun watchProviderRejectionKeepsTheSpecificTypedReasonInsteadOfTheGenericMask(){
        conversation("alpha");refusal=true;open();incoming("offer",com.rumi.hermesvoice.core.live.WatchRelayAudio.OFFER)
        assertTrue(await{creates.get()==1&&!app.live.active})
        val status=app.live.state.value.status
        assertEquals("the relay's HTTP reason survives controller finalization",
            "Live connection failed while requesting the Live session (HTTP 503); nothing is retried automatically",
            status.substringBefore(" · "))
        assertFalse(status,status.contains("Live setup timed out"))
        assertEquals("one typed Watch-relay setup observation",1,liveSetupEvents().size);val e=liveSetupEvents().single()
        assertEquals("watch",e.origin?.wire);assertEquals("live_session",e.stage?.wire);assertEquals(503,e.status);assertEquals("rejected",e.cause?.wire);assertNull(e.ref)
        val report=(kotlinx.coroutines.runBlocking{app.diagnostics.export()} as com.rumi.hermesvoice.core.diag.DiagExportResult.Ready).file.readText()
        assertTrue(report.contains("\"live_setup_failed\""))
        for(s in listOf("synthetic uncertain creation","phone-fixture-offer","synthetic-provider","Alpha",fake.accessToken,fake.refreshToken))assertFalse(s,report.contains(s)||status.contains(s))
        incoming("offer","duplicate");command("start");settle();assertEquals("never retried",1,creates.get())
    }
    @Test fun endDuringTheWatchProviderRequestIsCancellationNotAnObservedSetupFailureAndNeverRetried(){
        val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        val original=fake.server.dispatcher
        fake.server.dispatcher=object:Dispatcher(){override fun dispatch(request:RecordedRequest):MockResponse{
            if(request.path=="/api/audio/voice-live/session"){entered.countDown();release.await(10,java.util.concurrent.TimeUnit.SECONDS)}
            return original.dispatch(request)
        }}
        try{
            conversation("alpha");open();incoming("offer",com.rumi.hermesvoice.core.live.WatchRelayAudio.OFFER)
            assertTrue("the provider request is in flight",await{entered.count==0L})
            app.live.end();assertFalse(app.live.active)
        }finally{release.countDown()}
        assertTrue(await{creates.get()==1});settle()
        assertTrue(app.live.state.value.status,app.live.state.value.status.startsWith("Live ended"))
        assertTrue(liveSetupEvents().isEmpty())
        incoming("offer","duplicate");command("start");settle();assertEquals("never retried",1,creates.get());assertTrue(fake.prompts.isEmpty())
    }
    @Test fun typedWatchRefusalAfterConnectedKeepsItsOwnReasonOnceUntilSessionStart() {
        val reason = "Watch Live setup timed out while applying the Live session answer; microphone closed, no automatic retry"
        val rows = capturePhoneTrace {
            conversation("alpha"); open()
            incoming("connected"); settle()
            assertTrue(app.live.active && !app.live.state.value.started)
            val p = selected!!
            val refusal = WatchLiveWire.Refusal(25, DiagStage.LIVE_ANSWER,
                DiagClassified(DiagFail.TIMEOUT, DiagCause.TIMEOUT, null), LiveBound.WATCH_ANSWER)
            val packet = WatchLiveWire.packet(p.id, p.media, p.epoch, ++sequence, "refused", reason, refusal)
            repeat(2) { app.liveWatch.receive("watch-node", packet) }
            assertTrue(await { !app.live.active })
        }
        val status = app.live.state.value.status
        assertEquals(reason, status.substringBefore(" · "))
        assertFalse(status, status.contains("Live connection failed"))
        assertEquals(25, liveSetupEvents().single().n)
        assertEquals("watch_answer", rows.single { it.getString("ev") == "live_setup_failed" }.getString("bound"))
    }
    @Test fun watchAnswerTimeoutKeepsItsStepAndTypeOnThePhone() {
        conversation("alpha"); open()
        val p=selected!!
        val refusal=WatchLiveWire.Refusal(25, DiagStage.LIVE_ANSWER, DiagClassified(DiagFail.TIMEOUT,DiagCause.TIMEOUT,null),LiveBound.WATCH_ANSWER)
        app.liveWatch.receive("watch-node",WatchLiveWire.packet(p.id,p.media,p.epoch,++sequence,"refused","Watch Live setup timed out while applying the Live session answer",refusal))
        assertTrue(await{!app.live.active})
        val failure=liveSetupEvents().single()
        assertEquals(25,failure.n);assertEquals(DiagStage.LIVE_ANSWER,failure.stage)
        assertEquals(DiagFail.TIMEOUT,failure.fail);assertEquals(DiagCause.TIMEOUT,failure.cause)
        assertNotNull(failure.ms);assertEquals(0,creates.get())
    }

    @Test fun watchRefusalBeforeProviderIsObservedOnceAsRelaySetupAndKeepsTheWatchReason(){
        conversation("alpha");open();incoming("refused","Watch microphone permission unavailable")
        assertTrue(await{!app.live.active});assertEquals(0,creates.get())
        val status = app.live.state.value.status
        assertEquals("Watch microphone permission unavailable", status.substringBefore(" · "))
        assertFalse(status, status.contains("Live connection failed"))
        assertEquals("one Watch-relay setup observation",1,liveSetupEvents().size);val e=liveSetupEvents().single()
        assertEquals("live_relay",e.stage?.wire);assertEquals("watch",e.origin?.wire);assertEquals("local",e.cause?.wire);assertNull(e.status)
    }
    @Test fun watchStartWithUnconfirmedRelayRouteIsObservedOnceAsStartSetupRefusalWithoutRetry(){
        app.live.watchRouteFactory={object:com.rumi.hermesvoice.phone.live.LiveRoute{override fun open()=true;override fun valid()=false;override fun close(){}}}
        conversation("alpha");open();incoming("offer",com.rumi.hermesvoice.core.live.WatchRelayAudio.OFFER)
        assertTrue(await{creates.get()==1&&!app.live.active})
        assertTrue(app.live.state.value.status,app.live.state.value.status.startsWith("Live output route is not confirmed"))
        assertEquals("one Watch-origin setup observation",1,liveSetupEvents().size);val e=liveSetupEvents().single()
        assertEquals("watch",e.origin?.wire);assertEquals("live_start",e.stage?.wire);assertEquals("local",e.cause?.wire);assertNull(e.status)
        incoming("offer","duplicate");command("start");settle();assertEquals("never retried",1,creates.get());assertEquals(1,liveSetupEvents().size)
    }
}
