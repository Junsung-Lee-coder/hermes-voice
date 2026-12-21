package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.attachments.AttachmentRefs
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import io.mockk.*
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowNetworkInfo



/** Native preparation only. Existing HTTP/JSON-RPC/Data Layer shapes; no delta/ETag API is invented.
 * Server fixture payload bytes AND actual OkHttp responseBodyEnd byteCount are recorded separately.
 * Neither is cellular/codec/SDK/server traffic attribution. Timers use real elapsed time, not scheduler edits.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk=[34])
class MeteredResidentNetworkC130RoboTest : PhoneRoboBase() {
    private data class Rx(val route: String,val path: String,val bytes: Long)
    private val served=CopyOnWriteArrayList<Rx>()
    private val consumed=CopyOnWriteArrayList<Rx>()
    private val failed=CopyOnWriteArrayList<String>()
    private val metadata=ConcurrentHashMap<String,String>()
    private val frozenHits=java.util.concurrent.atomic.AtomicInteger()
    private val models=ArrayList<ViewModelStore>()
    private lateinit var original: Dispatcher
    private lateinit var http: okhttp3.OkHttpClient
    @Volatile private var freeze=false
    private var resident: PhoneLiveVoiceService?=null
    private val media=CopyOnWriteArrayList<Media>()
    private val control="c130-watch-control"
    private var fixtureClockReady=false
    private var fixtureUptimeBase=0L
    private var fixtureRealBase=0L
    /** PAUSED Robolectric needs its looper clock pumped. Mirror elapsed wall time 1:1,
     * rather than the inherited pump's 50ms virtual advance per 25ms sleep.
     * Product clocks/delays are not injected or edited. This is not a device timer proof.
     */
    override fun pump() {
        val main=shadowOf(android.os.Looper.getMainLooper())
        if(!fixtureClockReady) { main.idle();return }
        val target=fixtureUptimeBase+(System.nanoTime()-fixtureRealBase)/1_000_000L
        val advance=target-android.os.SystemClock.uptimeMillis()
        if(advance>0) main.idleFor(java.time.Duration.ofMillis(advance)) else main.idle()
    }
    private fun route(path:String):String = when {
        path=="/api/sessions" -> "list"
        path.startsWith("/api/sessions/") && path.endsWith("/messages") -> "history"
        path.startsWith("/api/sessions/") -> "detail"
        path.startsWith("/api/files/") || path=="/api/media" -> "file"
        path=="/api/audio/voice-live/session" -> "provider"
        else -> "other"
    }
    private class Media:LiveTransport {
        @Volatile var event:((String)->Unit)?=null
        val sends:MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun connect(history:JSONArray,event:(String)->Unit) { this.event=event;event("{\"type\":\"session.started\",\"session\":{\"id\":\"c130-synthetic\"}}") }
        override fun send(json:String):Boolean {
            sends+=json;val j=JSONObject(json);val t=j.optString("type")
            if(t.endsWith(".append")) event?.invoke(JSONObject().put("type",t.removeSuffix(".append")+".appended").put("client_event_id",j.getString("event_id")).toString())
            speakTestReport(j, event)
            return true
        }
        override fun mute(muted:Boolean) {}
        override fun output(enabled:Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun request() {
            event!!.invoke(JSONObject().put("type","session.input_transcript.delta").put("event_id","c130-words").put("delta","alpha 에 일을 부탁해").put("start_ms",0).put("end_ms",100).toString())
            event!!.invoke(JSONObject().put("type","session.delegation.created").put("event_id","c130-delegate").put("offset_ms",101).put("delegation",JSONObject().put("id","c130-work").put("type","delegation").put("target","client")).toString())
        }
        fun told(words:String):Int = synchronized(sends) { sends.map { JSONObject(it) }.count { it.optString("type")=="session.commentary.append" && it.optString("content").contains(words) } }
    }
    @Before fun setup() {
        baseSetUp()
        fixtureUptimeBase=android.os.SystemClock.uptimeMillis()
        fixtureRealBase=System.nanoTime();fixtureClockReady=true
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS,Manifest.permission.RECORD_AUDIO)
        val cm=app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,ConnectivityManager.TYPE_MOBILE,0,true,true))
        if(!cm.isActiveNetworkMetered) throw C130Setup("fixture network is not actually metered")
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled=true,watchLiveEnabled=true,liveIdleSeconds=60))
        // Instrument the exact existing public HTTP client's newCall boundary. No graph, product or protocol replacement.
        http=app.http
        val measured=http.newBuilder().eventListenerFactory {
            object:EventListener() {
                override fun responseBodyEnd(call:Call,byteCount:Long) {
                    val u=call.request().url;consumed+=Rx(route(u.encodedPath),u.encodedPath,byteCount)
                }
                override fun callFailed(call:Call,ioe:IOException) { failed+=call.request().url.encodedPath }
            }
        }.build()
        mockkObject(http)
        every { http.newCall(any()) } answers { measured.newCall(firstArg()) }
        original=fake.server.dispatcher
        fake.server.dispatcher=object:Dispatcher() {
            override fun dispatch(request:RecordedRequest):MockResponse {
                val response=original.dispatch(request);val url=request.requestUrl ?: return response
                val category=route(url.encodedPath)
                if(freeze && category in setOf("list","detail")) {
                    val current=response.getBody()?.clone()?.readUtf8()
                    if(current!=null) {
                        val previous=metadata.putIfAbsent(request.path.orEmpty(),current)
                        if(previous!=null) { response.setBody(previous);frozenHits.incrementAndGet() }
                    }
                }
                // This consumes authentic fixture Buffer bytes, not an assumed length or fabricated wire result.
                val bytes=response.getBody()?.clone()?.readByteArray()?.size?.toLong() ?: 0L
                served+=Rx(category,url.encodedPath,bytes)
                return response
            }
        }
        app.live.transportFactory={ Media().also { media+=it } }
        app.live.watchTransportFactory={ _,_-> Media().also { media+=it } }
        app.live.routeFactory={ object:LiveRoute { override fun open()=true;override fun valid()=true;override fun close(){} } }
        app.live.watchRouteFactory={ object:LiveRoute { override fun open()=true;override fun valid()=true;override fun close(){} } }
        app.live.admission={ app.live.admitted(it) }
        val node=mockk<Node>();every { node.id } returns "watch-node"
        val info=mockk<CapabilityInfo>();every { info.nodes } returns setOf(node)
        val caps=mockk<CapabilityClient>();every { caps.getCapability(any(),any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        fake.liveRouter={ prompt -> JSONObject().put("ref",Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1]).put("action","route").put("destination","alpha").put("request","일을 해 줘").toString() }
    }
    @After fun cleanup() {
        try {
            models.forEach { it.clear() }
            closeFixture130(app) { pump() }
        } finally {
            fake.server.dispatcher=original
            unmockkObject(http)
            baseTearDown()
        }
    }
    private fun until(why:String,ms:Long=20_000,done:()->Boolean) { if(!await(ms,done)) throw C130Setup(why) }
    private fun reconcile()=runBlocking { withTimeout(60_000) { app.finalRecovery.reconcile() } }
    private fun cohort(n:Int):List<String> = (0 until n).map { i ->
        fake.addStoredSession(AppSources.CONVERSATION,"c130 cohort $i",false) { emptyList() }.also { id -> repeat(49) { j -> fake.injectRow(id,"user","cohort-$i-$j|"+"x".repeat(256)) } }
    }
    private fun warm(ids:List<String>):List<Rx> {
        runBlocking { app.wiring().core.sessions.listConversations(false) };reconcile()
        if(ids.any { app.received.cursor(it)==null }) throw C130Setup("warm cohort incomplete")
        val warm=consumed.filter { it.route=="history" }
        if(warm.size<ids.size || warm.sumOf { it.bytes }==0L) throw C130Setup("actual HTTP body consumer meter did not see positive warm reads")
        return warm
    }
    private fun residentUp() {
        app.onActivityStarted();settle()
        val intents=ArrayList<Intent>();var next=shadowOf(app).nextStartedService
        while(next!=null) { intents+=next;next=shadowOf(app).nextStartedService }
        val intent=intents.firstOrNull { it.component?.className==PhoneLiveVoiceService::class.java.name } ?: throw C130Setup("resident service was not requested")
        resident=Robolectric.buildService(PhoneLiveVoiceService::class.java,intent).create().startCommand(0,1).get()
        app.onActivityStopped();settle()
        if(resident?.resident!=true || app.activityVisible) throw C130Setup("not a real cold resident-only interval")
    }
    private fun realInterval(ms:Long) {
        val end=System.nanoTime()+ms*1_000_000
        while(System.nanoTime()<end) { pump();Thread.sleep(25) }
    }
    private fun log(name:String,items:List<Rx>,server:List<Rx>) {
        println("C130_TRAFFIC $name consumed_routes=${items.groupingBy { it.route }.eachCount()} consumed_bytes=${items.sumOf { it.bytes }} fixture_routes=${server.groupingBy { it.route }.eachCount()} fixture_bytes=${server.sumOf { it.bytes }} failed_calls=${failed.size}")
    }
    @Test fun N03_tenMinuteMeteredIdleResidentDoesNotRepeatFiveSecondBulkHistoryOrStartPaidMedia() {
        val ids=cohort(100);val warm=warm(ids);residentUp()
        val start=consumed.size;val serverStart=served.size;val revision=app.finalRecovery.revision.value
        realInterval(600_000) // actual elapsed 10min; the product's 5sec loop is untouched.
        reconcile() // completed caller barrier after the measured interval, not an early-stop performance oracle.
        val actual=consumed.drop(start);val server=served.drop(serverStart);log("resident600s",actual,server)
        if(app.finalRecovery.revision.value<=revision || server.none { it.route=="list" }) throw C130Setup("resident recovery did not genuinely keep running")
        if(failed.isNotEmpty()) throw C130Setup("HTTP transport failed; not an efficiency RED")
        assertTrue("resident preserved",resident?.resident==true)
        assertTrue("LiveON privacy unchanged",app.settings.watchSettings().let { it.phoneLiveEnabled && it.watchLiveEnabled })
        assertTrue("at most one additional full-cohort history pass over idle10min, not 120 full passes",actual.count { it.route=="history" }<=100)
        assertTrue("actual consumed history payload limited to one warm pass",actual.filter { it.route=="history" }.sumOf { it.bytes }<=warm.sumOf { it.bytes })
        assertEquals("resident itself never creates paid media",0,served.count { it.route=="provider" })
        assertTrue(media.isEmpty());assertFalse(app.phoneMic.occupied);assertFalse(app.live.active)
        assertFalse("resident readiness is not a provider/microphone handshake",app.live.state.value.ready)
        assertTrue(fake.rawPrompts.isEmpty())
    }
    @Test fun N04_realIncomingRowWithFrozenMetadataStillReturnsAfterWatchHangupAndReconnect() = incoming(false,true)
    @Test fun N05_newerRealTypedInputSuppressesAutomaticMediaButKeepsLateBodyAndResident() = incoming(true,false)
    private fun incoming(typed:Boolean,reconnect:Boolean) {
        freeze=true
        val target=conversation("alpha");repeat(49) { fake.injectRow(target,"user","alpha-history-$it") }
        val ids=cohort(99)+target;warm(ids);residentUp()
        val uid="c130-late-$typed-$reconnect";val text="c130 genuinely new late answer $typed $reconnect"
        fake.turnBehavior={ if(it==target) "hold" else "start_first" }
        fake.scripts[target]={ listOf(FakeHermesDashboard.complete(text).let { (k,p)-> k to p.put("message_uid",uid) }) }
        val before=consumed.size;val sb=served.size
        app.liveWatch.receive("watch-node",JSONObject().put("v",1).put("id",control).put("op","start").put("direct",true).toString().toByteArray())
        until("public Watch call not ready") { app.live.state.value.ready && app.live.state.value.origin==VoiceOrigin.WATCH }
        app.live.bindSession(target)
        until("actual followed session did not bind") { app.live.state.value.boundSessionId==target }
        media.last().request()
        until("actual delegated work not accepted") { fake.heldTurns.containsKey(target) && media.sumOf { it.told("Hermes accepted") }==1 }
        // Hold for >2 product periods without editing its clock, feed or work state.
        val followOwner=(app.live.javaClass.getDeclaredField("historyJob").also { it.isAccessible=true }.get(app.live) as? kotlinx.coroutines.Job) ?: throw C130Setup("real bound follow lifetime is missing")
        if(!followOwner.isActive) throw C130Setup("real bound follow lifetime is not active")
        realInterval(6_500)
        val followRequests=consumed.drop(before).count { it.route=="history" && it.path=="/api/sessions/$target/messages" }
        if(!followOwner.isActive) throw C130Setup("bound follow was disabled during the unchanged interval")
        println("C130_FOLLOW active=true held_history_requests=$followRequests")
        app.liveWatch.receive("watch-node",JSONObject().put("v",1).put("id",control).put("op","end").put("hangup",true).toString().toByteArray())
        until("public Hangup did not end media") { !app.live.active }
        val hungUpConnections=media.size
        if(reconnect) {
            val resumes=fake.rpcLog.count { it.optString("method")=="session.resume" }
            fake.dropGateway()
            until("real gateway reattach did not occur",30_000) { fake.rpcLog.count { it.optString("method")=="session.resume" }>resumes }
        }
        if(typed) {
            val store=ViewModelStore().also { models+=it }
            val model=ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[PhoneViewModel::class.java]
            model.open(app.wiring().core.sessions.registry.find(target) ?: throw C130Setup("target absent"))
            until("typed destination not open") { model.state.value.selected?.storedSessionId==target && !model.state.value.opening }
            model.setDraft("c130 newer typed input");model.send()
            until("actual typed admission did not supersede audio") { app.replyInput.state().text && !app.replyInput.state().pending && fake.rawPrompts.count { it.first==target }==2 }
        }
        fake.finishHeldTurn(target,finalUid=uid,finalTimestamp=1_800_000_000.0)
        val stable=app.sessionListScope() ?: throw C130Setup("stable disappeared")
        assertTrue("fresh final is durably received despite unchanged list/detail bodies",await(30_000) { app.messageArchive.window(stable,target,Long.MAX_VALUE,50)?.messages?.any { it.messageUid==uid && it.text==text }==true })
        if(typed) {
            realInterval(6_500)
            assertEquals("typed-last is not automatic speech",0,media.sumOf { it.told(text) })
            assertEquals(hungUpConnections,media.size);assertFalse(app.live.active)
        } else {
            assertTrue("Watch's retained return actually reopens on Watch",await(20_000) { media.sumOf { it.told(text) }==1 && app.live.state.value.origin==VoiceOrigin.WATCH })
            assertFalse(app.phoneMic.occupied)
        }
        assertTrue("unchanged metadata really replayed; not a post-download-only fingerprint",frozenHits.get()>0)
        assertTrue("resident kept",resident?.resident==true)
        assertTrue(app.settings.watchSettings().let { it.phoneLiveEnabled && it.watchLiveEnabled })
        assertEquals("no automatic work resubmission",if(typed) 2 else 1,fake.rawPrompts.count { it.first==target })
        log("incoming-$typed-$reconnect",consumed.drop(before),served.drop(sb))
        // Preservation controls: no invented zero-traffic assertion on genuine incoming data.
    }
    @Test fun N07_unchangedBoundFollowDoesNotRedownloadBulkBodiesEveryTwoSeconds() {
        freeze=true
        val target=conversation("alpha");repeat(49) { fake.injectRow(target,"user","c130 followed $it|"+"x".repeat(256)) }
        val ids=cohort(99)+target;val warm=warm(ids);residentUp()
        app.liveWatch.receive("watch-node",JSONObject().put("v",1).put("id",control).put("op","start").put("direct",true).toString().toByteArray())
        until("Watch context call not ready") { app.live.state.value.ready }
        app.live.bindSession(target)
        until("bound context absent") { app.live.state.value.boundSessionId==target }
        val owner=(app.live.javaClass.getDeclaredField("historyJob").also { it.isAccessible=true }.get(app.live) as? kotlinx.coroutines.Job) ?: throw C130Setup("follow lifetime absent")
        val start=consumed.size;val sb=served.size
        realInterval(30_000)
        if(!owner.isActive || !app.live.active || app.live.state.value.boundSessionId!=target) throw C130Setup("follow/media was disabled, not made efficient")
        if(failed.isNotEmpty()) throw C130Setup("transport failed instead of efficiency observation")
        val history=consumed.drop(start).filter { it.route=="history" && it.path=="/api/sessions/$target/messages" }
        val warmTarget=warm.filter { it.path=="/api/sessions/$target/messages" }.sumOf { it.bytes }
        if(warmTarget<=0) throw C130Setup("positive followed history bytes absent")
        log("bound-follow30s",consumed.drop(start),served.drop(sb))
        assertTrue("30sec unchanged bound context allows at most two actual target-history reads, not every 2sec",history.size<=2)
        assertTrue("actual target bytes are bounded to two warm target pages",history.sumOf { it.bytes }<=2*warmTarget)
        assertTrue(fake.rawPrompts.isEmpty());assertTrue(app.settings.watchSettings().let { it.phoneLiveEnabled && it.watchLiveEnabled })
        assertTrue(resident?.resident==true);assertFalse(app.phoneMic.occupied)
    }

    @Test fun C02_ordinaryClearWhileWatchWorkIsHeldKeepsLiveTextMediaDebtAndReturnControl() {
        val target=conversation("alpha");app.wiring()
        fake.turnBehavior={ if(it==target) "hold" else "start_first" }
        val finalWords="c130 live work survives ordinary clear"
        fake.scripts[target]={ listOf(FakeHermesDashboard.complete(finalWords).let { (k,p)-> k to p.put("message_uid","c130-after-clear") }) }
        residentUp()
        app.liveWatch.receive("watch-node",JSONObject().put("v",1).put("id",control).put("op","start").put("direct",true).toString().toByteArray())
        until("Watch Live not ready before clear") { app.live.state.value.ready }
        app.live.bindSession(target)
        until("bound Live missing") { app.live.state.value.boundSessionId==target }
        media.last().request()
        until("real held debt absent") { fake.heldTurns.containsKey(target) && media.sumOf { it.told("Hermes accepted") }==1 }
        runBlocking { app.liveTranscript.flush() }
        val liveWords=app.liveTranscript.view.value.rows.firstOrNull { it.text.contains("alpha 에 일을 부탁해") }?.text ?: throw C130Setup("actual shown Live transcript missing")
        val stable=app.sessionListScope() ?: throw C130Setup("stable missing")
        if(!app.messageArchive.putRow(stable,target,com.rumi.hermesvoice.core.net.HistoryMessage(999,"user",liveWords,1.0))) throw C130Setup("ordinary duplicate not saved")
        val before=app.liveTranscript.view.value.rows.map { it.text }
        val wiring=app.existingWiring();val ns=app.bodyScope();val count=media.size;val flags=app.settings.watchSettings()
        assertTrue(runBlocking { app.deleteChatMessages() })
        assertSame(wiring,app.existingWiring());assertEquals(ns,app.bodyScope());assertEquals(flags,app.settings.watchSettings())
        assertEquals(before,app.liveTranscript.view.value.rows.map { it.text })
        assertEquals(0,MessageArchive(java.io.File(app.noBackupFilesDir,"messages_v1")).count(stable,target))
        assertTrue(app.live.active);assertEquals(count,media.size)
        fake.finishHeldTurn(target,finalUid="c130-after-clear",finalTimestamp=1_800_000_003.0)
        assertTrue("ordinary clear did not revoke a real Live debt or ACK/return control",await(20_000) { media.sumOf { it.told(finalWords) }==1 })
        assertEquals(1,fake.rawPrompts.count { it.first==target })
        assertFalse(app.phoneMic.occupied)
    }

    @Test fun N06_sameAuthorizedAttachmentIsReusedWithoutSecondPayloadDownloadWhileLiveResidentStaysOn() {
        val target=conversation("alpha");val path="/synthetic/c130-reuse.txt";val bytes=("c130 attachment|"+"a".repeat(64*1024)).toByteArray()
        fake.storedFiles[path]="text/plain" to bytes;fake.injectRow(target,"assistant","@file:$path")
        val store=ViewModelStore().also { models+=it };val model=ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[PhoneViewModel::class.java]
        model.open(app.wiring().core.sessions.registry.find(target) ?: throw C130Setup("target absent"))
        until("actual displayed source row absent") { model.state.value.history.any { it.text.contains(path) } && !model.state.value.opening }
        residentUp()
        val ref=AttachmentRefs.extract(model.state.value.history.first { it.text.contains(path) }.text).single()
        val start=consumed.size;val sb=served.size
        model.openAttachment(ref);until("first genuine viewer did not finish") { model.state.value.viewer?.phase==ViewerPhase.READY }
        if(model.state.value.viewer?.file?.bytes?.contentEquals(bytes)!=true) throw C130Setup("first actual received payload not equal to fixture")
        val firstGets=fake.storedFileRequests.size
        val firstPayload=consumed.drop(start).filter { it.route=="file" }.sumOf { it.bytes }
        val firstFixture=served.drop(sb).filter { it.route=="file" }.sumOf { it.bytes }
        // /api/files/read is genuine JSON+base64, NOT raw attachment bytes.
        if(firstGets!=1 || firstPayload<=0 || firstPayload!=firstFixture) throw C130Setup("positive actual JSON/base64 file transfer not observed")
        model.closeViewer();settle();model.openAttachment(ref)
        until("second genuine viewer did not finish") { model.state.value.viewer?.phase==ViewerPhase.READY }
        assertEquals("same authorized attachment reuses exact body; source authorization may still revalidate",1,fake.storedFileRequests.size)
        assertTrue("no second JSON/base64 payload, measured at real consumer boundary",consumed.drop(start).filter { it.route=="file" }.sumOf { it.bytes }<=firstPayload)
        assertTrue(resident?.resident==true);assertTrue(app.settings.watchSettings().phoneLiveEnabled)
        assertTrue(media.isEmpty());assertTrue(fake.rawPrompts.isEmpty())
        log("attachment-reuse",consumed.drop(start),served.drop(sb))
    }
}
