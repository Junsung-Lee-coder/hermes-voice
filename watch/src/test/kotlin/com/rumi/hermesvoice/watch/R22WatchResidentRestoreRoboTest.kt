package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Service
import android.content.Intent
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.settings.WatchSettings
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

/**
 * The Watch's resident as the normal operating condition while its Live is on, and the Phone's account leaving it. A fresh process is stood in for by re-running the real Application.onCreate with the saved
 * settings and no Live service running; a null intent stands for Android's sticky restart. The Phone's retained item arrives through the real listener service. Simulated: OS answers and the Data Layer. Nothing here shows a device keeping the process alive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@LooperMode(LooperMode.Mode.PAUSED)
class R22WatchResidentRestoreRoboTest {
    private lateinit var app:WatchApp;private lateinit var live:WatchLiveVoiceRuntime
    private val intents=ArrayList<Intent>();private var revision=100L
    private fun idle(ms:Long=100)=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun settings(on:Boolean=true){revision++;app.applySettings(WatchSettings(watchLiveEnabled=on,revision=revision).toJson());idle()}
    @Before fun setup(){
        app=RuntimeEnvironment.getApplication() as WatchApp
        app.localStore.putString("live_control_id","");app.localStore.putString("live_control_node","")
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS)
        mockkStatic(Wearable::class);val messages=mockk<MessageClient>()
        val node=mockk<Node>();every{node.id}returns "phone";every{node.isNearby}returns true
        val caps=mockk<CapabilityClient>(relaxed=true);val info=mockk<CapabilityInfo>();every{info.nodes}returns setOf(node)
        every{caps.getCapability(any(),any())}returns Tasks.forResult(info);every{Wearable.getCapabilityClient(any<android.content.Context>())}returns caps
        every{Wearable.getDataClient(any<android.content.Context>())}returns mockk<DataClient>(relaxed=true)
        every{Wearable.getChannelClient(any<android.content.Context>())}returns mockk<ChannelClient>(relaxed=true)
        every{messages.sendMessage(any(),any(),any())}returns Tasks.forResult(1)
        every{Wearable.getMessageClient(any<android.content.Context>())}returns messages
        live=app.live
        settings()
        drain();intents.clear()
    }
    @After fun cleanup(){live.end();idle();WatchLiveVoiceService.running?.finish();app.scope.coroutineContext[Job]?.cancel();unmockkAll()}
    private fun drain(){var n=shadowOf(app).nextStartedService;while(n!=null){intents+=n;n=shadowOf(app).nextStartedService}}
    private fun residentIntent():Intent?{drain();return intents.firstOrNull{it.component?.className==WatchLiveVoiceService::class.java.name&&it.action?.endsWith("LIVE_RESIDENT")==true}?.also{intents-=it}}
    private fun resident(microphone:Boolean=false)=Robolectric.buildService(WatchLiveVoiceService::class.java,WatchLiveVoiceService.resident(app,microphone)).create().startCommand(0,1).get()
    private fun service()=Robolectric.buildService(WatchLiveVoiceService::class.java).create().get()
    private fun receive(path:String,raw:String){
        val item=mockk<DataItem>();every{item.uri}returns android.net.Uri.parse("wear://r22-phone$path")
        val map=DataMap();map.putString("json",raw)
        val mapped=mockk<DataMapItem>();every{mapped.dataMap}returns map
        mockkStatic(DataMapItem::class);every{DataMapItem.fromDataItem(item)}returns mapped
        val event=mockk<DataEvent>();every{event.type}returns DataEvent.TYPE_CHANGED;every{event.dataItem}returns item
        val buffer=mockk<DataEventBuffer>();every{buffer.iterator()}answers{mutableListOf(event).iterator()}
        val listener=Robolectric.buildService(WatchListenerService::class.java).create()
        try{listener.get().onDataChanged(buffer);idle()}finally{listener.destroy()}
    }
    private fun account(signedIn:Boolean,seq:Long)=receive(ACCOUNT,JSONObject().put("v",1).put("signed_in",signedIn).put("seq",seq).toString())

    // R22-03
    @Test fun R2203_aNewProcessWithLiveOnAsksForTheNonMicrophoneResident(){
        app.onCreate();idle()
        val intent=residentIntent()
        assertNotNull("a new process with Live on asks for the resident",intent)
        assertFalse("hidden: no microphone type",intent!!.getBooleanExtra("microphone",true))
        assertFalse(live.state.value.active);assertFalse(app.voice.capturing)
    }
    @Test fun R2203_aRefusalInANewProcessIsSaid(){
        mockkStatic(ContextCompat::class)
        every{ContextCompat.startForegroundService(any(),any())}throws IllegalStateException("synthetic background refusal")
        app.onCreate();idle()
        assertTrue("not pretended: ${live.state.value.status}",live.state.value.status.contains("notification service"))
        assertNull(WatchLiveVoiceService.running)
    }
    private fun refusedInANewProcess(){
        mockkStatic(ContextCompat::class)
        every{ContextCompat.startForegroundService(any(),any())}throws IllegalStateException("synthetic background refusal")
        app.onCreate();idle()
        assertTrue("stated: ${live.state.value.status}",live.state.value.status.contains("notification service"))
        unmockkStatic(ContextCompat::class);drain();intents.clear()
    }
    /** Seen on a watch with v100: refused in Application.onCreate, allowed 0.3 s later while still hidden. */
    @Test fun aRefusalEndsWhenAHiddenRetryBringsTheResidentUp(){
        refusedInANewProcess()
        live.settingsChanged();idle()
        val retry=residentIntent()
        assertNotNull("the next setting asks again",retry);assertFalse(retry!!.getBooleanExtra("microphone",true))
        assertTrue("asking alone is not a start",live.state.value.status.contains("notification service"))
        val service=Robolectric.buildService(WatchLiveVoiceService::class.java,retry).create().startCommand(0,1).get()
        assertTrue(service.resident)
        assertEquals("Watch Live",live.state.value.status)
    }
    @Test fun aRefusalEndsWhenLiveIsSwitchedOff(){
        refusedInANewProcess()
        settings(on=false)
        assertEquals("Watch Live",live.state.value.status)
    }
    @Test fun aServiceThatCannotEnterTheForegroundKeepsTheRefusal(){
        refusedInANewProcess()
        mockkStatic(androidx.core.app.ServiceCompat::class)
        every{androidx.core.app.ServiceCompat.startForeground(any(),any(),any(),any())}throws SecurityException("synthetic refusal")
        val service=resident()
        assertFalse(service.resident)
        assertTrue(live.state.value.status,live.state.value.status.contains("notification service"))
    }
    @Test fun G_aNewProcessWithLiveOffAsksForNothing(){
        settings(on=false);drain();intents.clear()
        app.onCreate();idle()
        assertNull(residentIntent())
    }
    @Test fun R2203_theResidentRoleAsksAndroidToRestartIt(){
        assertEquals(Service.START_STICKY,service().onStartCommand(WatchLiveVoiceService.resident(app,false),0,1))
    }
    @Test fun R2203_aStickyRestartWithLiveOnBecomesTheNonMicrophoneResident(){
        val s=service()
        s.onStartCommand(null,0,1);idle()
        assertTrue(s.resident);assertFalse(s.microphoneHeld)
        assertSame(s,WatchLiveVoiceService.running);assertFalse(shadowOf(s).isStoppedBySelf)
    }
    @Test fun G_aStickyRestartWithLiveOffStopsItself(){
        settings(on=false)
        val s=service()
        assertEquals(Service.START_NOT_STICKY,s.onStartCommand(null,0,1));idle()
        assertFalse(s.resident);assertTrue(shadowOf(s).isStoppedBySelf);assertNull(WatchLiveVoiceService.running)
    }
    /** Its role decides, not the last start: a stale media request reaching the resident does not take away its restart. */
    @Test fun R2203_aLaterRequestToTheResidentKeepsItRestartable(){
        val s=resident()
        assertEquals(Service.START_STICKY,s.onStartCommand(Intent(app,WatchLiveVoiceService::class.java).putExtra("generation",999_999L),0,2))
    }
    @Test fun G_aMediaRequestIsNotSticky(){
        assertEquals(Service.START_NOT_STICKY,service().onStartCommand(Intent(app,WatchLiveVoiceService::class.java).putExtra("generation",999_999L),0,1))
    }

    @Test fun reenabledResidentClearsOnlyTheIdleEndLineAndKeepsItsLocalNotification() {
        live.end(liveOff=true)
        settings(false)
        assertEquals("Watch Live ended; Hermes work continues",live.state.value.status)
        settings()
        val service=resident()
        assertTrue(service.resident)
        assertEquals("Watch Live",live.state.value.status)
        val n=shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(49)
        assertTrue(n.flags and android.app.Notification.FLAG_LOCAL_ONLY != 0)
        assertTrue(n.actions.isNullOrEmpty())
        assertNotNull(n.contentIntent)
        account(false,1)
        assertTrue(live.state.value.status.contains("Sign in on Phone"))
    }

    // R22-05
    @Test fun R2205_thePhonesSignOutReleasesTheResidentAndSaysWhy(){
        val s=resident()
        account(false,1)
        assertNull("released",WatchLiveVoiceService.running);assertTrue(shadowOf(s).isStoppedBySelf)
        assertTrue(live.state.value.status,live.state.value.status.contains("Sign in on Phone"))
    }
    @Test fun signOutWithoutNearbyLookupAndFailedCommitStillReleasesResident() {
        val service = resident()
        val caps = Wearable.getCapabilityClient(app)
        every { caps.getCapability(any(), any()) } returns Tasks.forException(IllegalStateException("discovery failed"))
        mockkObject(app.localStore)
        var fail = true
        every { app.localStore.commitString("live_account_v1", any()) } answers { if (fail) false else callOriginal() }
        account(false, 1)
        assertFalse(app.phoneSignedIn)
        assertNull(WatchLiveVoiceService.running)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(live.state.value.status.contains("Sign in on Phone"))
        fail = false
        idle(2_000)
        assertFalse(com.rumi.hermesvoice.core.watchlink.LiveAccountItem.parse(
            requireNotNull(app.localStore.getString("live_account_v1")))!!.signedIn)
    }

    /** The real platform only delivers an item whose path the listener declares; the direct call above does not show that. */
    @Test fun R2205_theListenerDeclaresTheRetainedAccountItem(){
        val root=generateSequence(java.io.File(System.getProperty("user.dir")!!).absoluteFile){it.parentFile}.first{java.io.File(it,"settings.gradle.kts").isFile}
        val manifest=java.io.File(root,"watch/src/main/AndroidManifest.xml").readText()
        assertTrue(Regex("""com\.google\.android\.gms\.wearable\.DATA_CHANGED"\s*/>\s*<data[^>]*android:path="/hv/v1/live/account"""").containsMatchIn(manifest))
    }
    @Test fun R2205_aNewProcessAfterASignOutAsksForNoResident(){
        account(false,1);drain();intents.clear()
        app.onCreate();idle()
        assertNull(residentIntent())
        assertTrue(live.state.value.status,live.state.value.status.contains("Sign in on Phone"))
    }
    @Test fun R2205_signingInAgainAsksForTheResidentAgain(){
        account(false,1);drain();intents.clear()
        account(true,2)
        assertNotNull(residentIntent())
    }
    @Test fun G_anOlderItemDoesNotReleaseANewerSignIn(){
        account(false,1);account(true,3);val s=resident()
        account(false,2)
        assertSame("a stale account item changes nothing",s,WatchLiveVoiceService.running);assertTrue(s.resident)
    }
    @Test fun G_anAccountItemDoesNotCutAMediaOrStartOne(){
        val s=resident()
        account(true,1)
        assertSame(s,WatchLiveVoiceService.running);assertFalse(live.state.value.active)
    }
    private companion object{const val ACCOUNT="/hv/v1/live/account"}
}
