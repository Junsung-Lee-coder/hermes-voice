package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import androidx.core.app.ServiceCompat
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeClaim
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import io.mockk.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Actual Phone service caller; platform FGS admission is synthetic, not a physical-background claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class WatchPhoneRelayServiceRoboTest:PhoneRoboBase(){
    private var token=0L;private var type=-1
    private lateinit var platformAdmission:(Long)->Unit
    @Before fun setup(){
        baseSetUp();shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled=false,watchLiveEnabled=true))
        platformAdmission=app.live.admission;app.live.admission={token=it}
        app.live.watchRouteFactory={object:com.rumi.hermesvoice.phone.live.LiveRoute{override fun open()=true;override fun valid()=true;override fun close(){}}}
        app.live.watchTransportFactory={_,_->object:com.rumi.hermesvoice.phone.live.LiveTransport{
            override suspend fun connect(history:org.json.JSONArray,event:(String)->Unit){event("""{"type":"session.started","session":{"id":"service-fixture"}}""")}
            override fun send(json:String)=true;override fun mute(muted:Boolean){};override fun silence(){};override fun output(enabled:Boolean){};override fun close(){}
        }}
        mockkStatic(ServiceCompat::class)
        every{ServiceCompat.startForeground(any(),any(),any(),any())}answers{type=arg(3)}
        every{ServiceCompat.stopForeground(any(),any())}just Runs
    }
    @After fun cleanup(){app.live.end();settle();baseTearDown()}
    @Test fun realWatchRelayForegroundLeaseIsConnectedDeviceNotPhoneMicrophoneEvenWhenPermissionDenied(){
        assertTrue(app.live.start(VoiceOrigin.WATCH,"watch"));val controller=Robolectric.buildService(PhoneLiveVoiceService::class.java).create();val service=controller.get()
        try{service.onStartCommand(Intent(app,PhoneLiveVoiceService::class.java).putExtra("generation",token),0,1)
            assertEquals("Live ON retains connected-device and media-playback residency without Phone capture",ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,type)
            assertEquals(0,type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);assertFalse(app.phoneMic.occupied);assertTrue(app.live.active)
        }finally{controller.destroy()}
    }
    @Test fun realAndroidRelayAdmissionRefusalEndsOnlyLiveWithoutHermesResubmitOrPhoneMicFallback(){
        every{ServiceCompat.startForeground(any(),any(),any(),any())}throws SecurityException("synthetic OS refusal")
        assertTrue(app.live.start(VoiceOrigin.WATCH,"watch"));val controller=Robolectric.buildService(PhoneLiveVoiceService::class.java).create()
        try{controller.get().onStartCommand(Intent(app,PhoneLiveVoiceService::class.java).putExtra("generation",token),0,1);settle();assertFalse(app.live.active);assertFalse(app.phoneMic.occupied);assertTrue(fake.prompts.isEmpty());assertEquals(0,fake.speakRequests.get())}finally{controller.destroy()}
    }
    @Test fun hiddenWatchWakeWithOnlyTheBackgroundRelayUsesItsForegroundAdmission(){
        val settings=app.settings.saveWatchSettings(app.settings.watchSettings().copy(wakeLocation=WakeLocation.BOTH))
        app.onActivityStarted()
        assertTrue(app.startRelay().running)
        val relayIntent=generateSequence{shadowOf(app).nextStartedService}
            .first{it.component?.className==PhoneRelayService::class.java.name}
        val relay=Robolectric.buildService(PhoneRelayService::class.java,relayIntent).create().startCommand(0,1)
        try{
            app.onActivityStopped();settle()
            while(shadowOf(app).nextStartedService!=null)Unit
            assertTrue(PhoneRelayService.foregroundActive)
            assertNull(PhoneLiveVoiceService.running)
            app.live.admission=platformAdmission
            val wake=app.wiring().core.wakeAdmission
            val epoch=wake.epoch
            val claim=WakeClaim("watch-relay-claim",VoiceOrigin.WATCH,"watch",settings.revision,1,epoch)
            assertEquals(ClaimVerdict.GRANTED,wake.claim(claim))

            assertTrue(app.live.start(VoiceOrigin.WATCH,"watch",wakeTurn=true,wakeClaimId=claim.claimId,wakeSettingsRevision=settings.revision))
            assertTrue(await{app.live.state.value.started})
            assertEquals(epoch+1,wake.epoch)
            assertFalse(app.phoneMic.occupied)
            assertNull(shadowOf(app).nextStartedService)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,type)
        }finally{
            relay.destroy()
        }
        assertFalse(app.live.active)
        assertFalse(app.phoneMic.occupied)
    }
    @Test fun debugActivityCanConfigureTheSameWatchSettingsAsThePhoneUi(){
        val flags=app.applicationInfo.flags
        try{
            app.applicationInfo.flags=flags or ApplicationInfo.FLAG_DEBUGGABLE
            val intent=Intent(app,MainActivity::class.java).putExtra("hv_qa_wake_location","BOTH")
                .putExtra("hv_qa_watch_live",true).putExtra("hv_qa_watch_standby",true).putExtra("hv_qa_watch_screen_off",false)
            app.settings.saveWatchSettings(app.settings.watchSettings().copy(watchLiveEnabled=false,watchBackgroundWakeScreenOffEnabled=true))
            controller=Robolectric.buildActivity(MainActivity::class.java,intent).create()
            val current=app.settings.watchSettings()
            assertEquals(WakeLocation.BOTH,current.wakeLocation)
            assertTrue(current.watchLiveEnabled)
            assertTrue(current.watchBackgroundWakeEnabled)
            assertFalse(current.watchBackgroundWakeScreenOffEnabled)
        }finally{
            app.applicationInfo.flags=flags
        }
    }
    @Test fun nonDebugActivityIgnoresWatchLiveQaExtras(){
        val flags=app.applicationInfo.flags
        try{
            app.applicationInfo.flags=flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
            val before=app.settings.watchSettings()
            val intent=Intent(app,MainActivity::class.java).putExtra("hv_qa_watch_live",false).putExtra("hv_qa_watch_standby",true)
            controller=Robolectric.buildActivity(MainActivity::class.java,intent).create()
            assertEquals(before,app.settings.watchSettings())
            assertTrue(controller!!.get().intent.hasExtra("hv_qa_watch_live"))
        }finally{
            app.applicationInfo.flags=flags
        }
    }
}
