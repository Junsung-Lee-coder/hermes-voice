package com.rumi.hermesvoice.watch

import com.rumi.hermesvoice.core.diag.DiagClassified
import com.rumi.hermesvoice.core.diag.DiagLabels
import com.rumi.hermesvoice.core.diag.DiagTrace
import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.diag.LiveObservation
import com.rumi.hermesvoice.core.diag.LiveBound
import com.rumi.hermesvoice.core.diag.liveWait
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.diag.DiagClassify
import com.rumi.hermesvoice.core.diag.DiagCode
import com.rumi.hermesvoice.core.diag.DiagFail
import com.rumi.hermesvoice.core.diag.DiagOrigin
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.live.*
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import com.rumi.hermesvoice.core.watchlink.HapticEvent
import org.json.JSONObject
import java.util.UUID

/** [listening]: the Phone confirmed this Watch call's speech can reach the provider now (started, verified input, not muted). */
data class WatchLiveState(val active:Boolean=false,val muted:Boolean=false,val status:String="Watch Live",val pending:Boolean=false,val listenOnly:Boolean=false,val inputActive:Boolean=false,val listening:Boolean=false,val focusPaused:Boolean=false,
                          val billingNotice: String? = null)

/** Watch owns its real audio peripherals; Phone owns authentication, the session request, settings and Hermes work. Provider media/network is
 *  the Phone's paired relay, except where the Phone's open chose this Watch's own direct peer for ordinary Watch audio (B). */
class WatchLiveVoiceRuntime(private val app:WatchApp,private val phone:suspend()->String?) {
    private val mutable=MutableStateFlow(WatchLiveState())
    val state:StateFlow<WatchLiveState> = mutable
    // The wearer's own microphone-state haptic when this Watch call starts and stops genuinely listening (no screen text).
    init{app.scope.launch{state.map{it.listening}.distinctUntilChanged().drop(1).collect{
        Log.i(TAG,"media listening=$it")
        app.haptic(if(it)HapticEvent.RECORDING_START else HapticEvent.RECORDING_END)
    }}}
    private var id=app.localStore.getString("live_control_id")?.takeIf{it.isNotBlank()}
    private var node=app.localStore.getString("live_control_node")?.takeIf{it.isNotBlank()}
    private var sequence=-1L;private var phoneEpoch:String?=null;private var pendingProbe:String?=null
    @Volatile private var authorized=false;@Volatile private var mediaId:String?=null;private val retired=HashSet<String>()
    private var rx=0L;private var tx=0L;@Volatile private var generation=0L;private var lastPhone=0L
    private var media:WatchLiveMedia?=null;private var route:WatchLiveRoute?=null
    private var focusPaused=false
    private var privateOwned=false;@Volatile private var outputToken:String?=null;private var streamId:String?=null
    /** B: the Phone's open chose this media to be the Watch's own direct peer (never a relay fallback, never private). */
    private var direct=false
    private var providerEventRelay: WatchDirectLive.EventRelay? = null
    /** This media only plays: no Watch capture exists on it. */
    private var listenOnly=false
    /** This media is an automatic late-reply playback, whose microphone (if any) is only the opt-in's. */
    private var automaticMedia=false
    private var quietFailure=false
    /** This Watch told the Phone once, for this media, that it decided by itself the media has no microphone. */
    private var listenOnlyReported=false
    /** One-way and once per media, on the exact media fence. The Phone's own word needs none. */
    private fun reportListenOnly(){if(!listenOnlyReported){listenOnlyReported=true;emit("listen_only")}}
    /** B: the Phone's newest state says muted. That state crosses ahead of the ordered Phone commands, so an older queued unmute cannot undo it. */
    private var phoneMuted=false
    private var inputHold:String?=null
    private var inputHeld=false
    private var cpu:android.os.PowerManager.WakeLock?=null
    private var answer:CompletableDeferred<String>?=null
    private enum class DirectControlObservation { ANSWER_WAITING, ANSWER_WITH_WAITER, ANSWER_WITHOUT_WAITER, SILENCE, INACTIVE, CLOSE, RETIRED }
    private fun observeDirectControl(observation: DirectControlObservation) {
        if (!direct) return
        val step = media?.setupStep
        Log.i(TAG, "direct_control=${observation.name}" + (step?.let { " adapter_step=${it.name}" } ?: ""))
    }
    private var connection:Job?=null;private var guard:Job?=null;private var lifetime:LiveLifetime?=null
    private var outgoing:Channel<ByteArray>?=null;private var sender:Job?=null
    private var pendingWakeClaim:String?=null
    private var wakeSent=false
    private var wakeStartDeadline:Job?=null
    private var backgroundMicrophone:WatchVoiceService?=null
    /** The Phone's latest word on whether it still owes this control. A hang-up assumes it does until the Phone says. */
    private var owedHere=false
    /** This control's Start was sent and its media has not opened yet; an active Phone state meanwhile is still pending work, not idle. */
    private var awaitingMedia=false
    private var wakeCaptureEnded:(()->Unit)?=null
    private fun settleWakeCapture(){val ended=wakeCaptureEnded;wakeCaptureEnded=null;ended?.invoke()}
    /** R32: this media's open time, whether its one setup observation was made and whether the Phone relayed its session.started. */
    private var openedAtMs=0L;private var setupObserved=false;private var callStarted=false
    private var talkAt: Long? = null
    private var setup = DiagTrace()
    private var failure: WatchLiveWire.Refusal? = null
    /** R41: whether this media's one relay observation (its packet counts, however it ended after Started) was made. */
    private var relayObserved=false
    internal var now:()->Long={android.os.SystemClock.elapsedRealtime()}
    internal var mediaFactory:()->WatchLiveMedia={if(direct)WatchWebRtcMedia(app,listenOnly) else relayMedia()}
    private fun relayMedia():WatchLiveMedia{
        val g=generation
        lateinit var created:WatchChannelMedia
        return WatchChannelMedia(app,node?:error("Phone node missing"),WatchRelayAudio.Address(id?:error("Control missing"),mediaId?:error("Media missing"),phoneEpoch?:error("Epoch missing"),streamId?:error("Paired relay version unavailable")),
            {isCurrent(g)&&eligible()},{isCurrent(g)&&!privateOwned&&route?.valid()==true},
            {if(isCurrent(g))refuse("Phone audio relay unavailable; Watch audio stopped without fallback",created.lossStep?:WatchLiveSetupStep.RELAY_LOST,created.lossError)},listenOnly).also{created=it}
    }
    /** B: this Watch's own speaker and microphone are the ordinary route: no private output policy and no personal output connected here. */
    private fun ordinaryAudio():Boolean{
        if(app.settings.value.privateAudio)return false
        val audio=app.getSystemService(android.media.AudioManager::class.java)?:return false
        return audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).none{it.isSink&&com.rumi.hermesvoice.core.headset.HeadsetClassifier.isPersonalOutput(com.rumi.hermesvoice.core.headset.AudioEndpoint(it.id,it.type,it.address.orEmpty()))}
    }
    internal var routeFactory:(()->Unit)->WatchLiveRoute={WatchNativeLiveRoute(app,it)}
    internal var admission:(Long)->Unit={token->
        val standby=WatchVoiceService.running
        when{
            WatchLiveVoiceService.running?.admitCall(token)==true->Unit
            !app.isInForeground&&!automaticMedia&&!listenOnly&&standby!=null&&standby.holdLiveCall(token)->{
                backgroundMicrophone=standby
                Log.i(TAG,"media admission path=background-resident")
                admitted(token)
            }
            else->{
                Log.i(TAG,"media admission path=new-service microphone=${!listenOnly} visible=${app.isInForeground}")
                ContextCompat.startForegroundService(app,Intent(app,WatchLiveVoiceService::class.java).putExtra("generation",token).putExtra("listen_only",listenOnly))
            }
        }
    }
    internal fun backgroundMicrophoneLost(token:Long){
        if(isCurrent(token))refuse("Watch background microphone ended; open Watch and say a new wake phrase",WatchLiveSetupStep.BACKGROUND_MICROPHONE_LOST)
    }
    internal fun listenOnlyMedia()=listenOnly
    /** Live ON is this device's notification-backed resident service too: a media's end leaves it, and it starts no media or capture by itself. */
    internal fun syncResident(){
        val running=WatchLiveVoiceService.running
        if(!app.settings.value.watchLiveEnabled){
            running?.residentReleased()
            if(mutable.value.status==RESIDENT_REFUSED_STATUS)mutable.value=mutable.value.copy(status="Watch Live")
            return
        }
        if(!app.phoneSignedIn){running?.residentReleased();if(mediaId==null)mutable.value=mutable.value.copy(status=SIGN_IN_STATUS);return}
        // Visibility decides only the microphone type, which Android refuses to add from the background. The resident itself is always asked for; a refusal is said, and the next visit or setting change asks again.
        val microphone=app.isInForeground&&app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
        if(running?.resident==true&&(running.microphoneHeld||!microphone)){residentStarted();return}
        try{ContextCompat.startForegroundService(app,WatchLiveVoiceService.resident(app,microphone))}
        catch(error:Exception){
            Log.w(TAG,"resident start refused cause=${error.javaClass.simpleName}")
            if(mediaId==null)mutable.value=mutable.value.copy(status=RESIDENT_REFUSED_STATUS)
        }
    }
    /** The resident is in the foreground: the last media's end line, or an earlier refusal of this service, no longer describes it. */
    internal fun residentStarted() {
        if (residentWanted() && mediaId == null && !awaitingMedia && !mutable.value.active && !mutable.value.pending &&
            (mutable.value.status == "Watch Live ended; Hermes work continues" || mutable.value.status == RESIDENT_REFUSED_STATUS)) {
            mutable.value = mutable.value.copy(status = "Watch Live")
        }
    }
    internal fun residentWanted()=app.settings.value.watchLiveEnabled&&app.phoneSignedIn
    /** The Phone's account for Live changed. It ends media itself; here the resident and its words follow. */
    internal fun accountChanged(){
        if(!app.phoneSignedIn&&id!=null)end(phoneRevoked=true)
        syncResident()
        if(app.phoneSignedIn&&mediaId==null&&mutable.value.status==SIGN_IN_STATUS)mutable.value=mutable.value.copy(status="Watch Live")
    }
    /** May an automatic late playback hold this Watch's microphone now: on screen, or a foreground service already holds that type. A new microphone service cannot start from the background. */
    internal var backgroundMicAdmitted:()->Boolean={app.isInForeground||WatchLiveVoiceService.running?.microphoneHeld==true||app.voice.background.status.let{it.running&&it.microphone}}
    private fun save(){app.localStore.putString("live_control_id",id.orEmpty());app.localStore.putString("live_control_node",node.orEmpty())}
    fun start(recognizedText:String?=null,wakeTurn:Boolean=false,wakeClaimId:String?=null,captureEnded:(()->Unit)?=null):Boolean {
        fun refused(reason:String):Boolean{
            if(wakeTurn||wakeClaimId!=null)Log.i(TAG,"wake start refused reason=$reason")
            if(wakeClaimId!=null && !(id!=null && pendingWakeClaim==wakeClaimId))
                app.sendWakeClaim(com.rumi.hermesvoice.core.wake.WakeClaimMessage(com.rumi.hermesvoice.core.wake.WakeClaimMessage.Op.RELEASE,wakeClaimId))
            return false
        }
        if(!app.settings.value.watchLiveEnabled)return refused("live_off")
        if(!app.phoneSignedIn){app.notice(SIGN_IN_STATUS);return refused("signed_out")}
        if(wakeTurn&&!hasMicrophonePermission()){
            app.notice("Watch microphone permission is required")
            return refused("microphone_permission")
        }
        if(mediaId!=null&&listenOnly)hangup() // a late reply playing with no microphone gives way to a valid wake phrase
        if(id!=null){if(mediaId!=null || mutable.value.pending)return refused("busy");end(restart=true)}
        toggle(recognizedText,wakeTurn || wakeClaimId!=null,wakeClaimId,captureEnded);return true
    }
    fun toggle(recognizedText:String?=null,wakeTurn:Boolean=false,wakeClaimId:String?=null,captureEnded:(()->Unit)?=null){
        if(id!=null){if(mediaId!=null){hangup();return};if(mutable.value.pending){end();return};end(restart=app.settings.value.watchLiveEnabled)}
        if(!app.settings.value.watchLiveEnabled)return
        talkAt=now()
        authorized=true;awaitingMedia=true;id=UUID.randomUUID().toString();sequence=-1;phoneEpoch=null
        pendingWakeClaim=wakeClaimId;wakeSent=false
        wakeCaptureEnded=captureEnded
        mutable.value=WatchLiveState(status="Preparing Watch Live",pending=true)
        if(wakeTurn){
            val request=id
            wakeStartDeadline=app.scope.launch{
                delay(WAKE_START_TIMEOUT_MS)
                if(id==request&&awaitingMedia){
                    val step=WatchLiveSetupStep.PHONE_OPEN
                    val result=DiagClassified(DiagFail.TIMEOUT, DiagCause.TIMEOUT, null)
                    val call=LiveObservation(DiagOrigin.WATCH,talkAt ?: now(),now)
                    call.failed(step.stage,LiveBound.WATCH_OPEN,result,step=step.n)
                    app.diag.record(DiagCode.LIVE_SETUP_FAILED,DiagOrigin.WATCH,n=step.n,ms=call.elapsed(),
                        stage=step.stage,fail=result.fail,cause=result.cause)
                    failWakeStart("phone_open_timeout","Watch Live setup timed out while ${DiagLabels.stage(step.stage)}. Phone did not open Watch Live. Say a new wake phrase")
                }
            }
            Log.i(TAG,"wake start queued recognized=${!recognizedText.isNullOrBlank()} claim=${wakeClaimId!=null}")
        }
        command("start",recognizedText,wakeTurn,wakeClaimId,app.settings.value.revision)
    }
    private fun failWakeStart(reason:String,message:String){
        Log.i(TAG,"wake start ended reason=$reason")
        end()
        mutable.value=WatchLiveState(status=message)
    }
    /** R37: [restart]: a new control is published as pending right after this end, so no ended (idle) state is published in
     * between; the app's wake recognizer would reopen for that moment while the Watch Live call is still the microphone's owner. */
    fun end(restart:Boolean=false,revoke:Boolean=false,phoneRevoked:Boolean=false,liveOff:Boolean=false){
        val old=id;val target=node
        authorized=false;stopMedia(settleCapture=true);id=null;node=null;save();if(!restart)mutable.value=WatchLiveState(status="Watch Live ended; Hermes work continues")
        // Live OFF takes back this control's reopen authority. The marker lets the Phone keep accepted work.
        if(!phoneRevoked&&old!=null&&target!=null)app.scope.launch{sendControl(target,JSONObject().put("v",1).put("id",old).put("op","end").put("probe",UUID.randomUUID().toString()).apply{
            if(liveOff)put("off",true) else if(!revoke)put("hangup",true)
        })}
    }
    /** The wearer hung up: media and microphone stop now. The control stays, because work this call already delegated may still reopen this Watch, under the same admission as any Watch Live call. */
    fun hangup(){
        val old=id;val target=node
        if(mediaId==null||!authorized||old==null||target==null){end();return}
        owedHere=true
        stopMedia(settleCapture=true);mutable.value=WatchLiveState(status="Watch Live ended; Hermes work continues")
        app.scope.launch{sendControl(target,JSONObject().put("v",1).put("id",old).put("op","end").put("hangup",true).put("probe",UUID.randomUUID().toString()))}
    }
    fun mute(){if(id!=null)command("mute")}
    internal fun selectionChanged() {
        val request = id ?: return
        val target = node ?: return
        if (!authorized || (!awaitingMedia && mediaId == null) || automaticMedia) return
        val message = app.liveSelection(target).writeTo(
            JSONObject().put("v", 1).put("id", request).put("op", WatchLiveSelection.UPDATE))
        app.scope.launch {
            if (id == request && node == target && authorized) sendControl(target, message)
        }
    }

    internal fun confirmsSelection(source: String, query: JSONObject): Boolean {
        val control = id ?: return false
        if (source != node || !authorized || !app.phoneSignedIn || !app.settings.value.watchLiveEnabled ||
            query.opt(WatchLiveSelection.CHECK_CONTROL) != control) return false
        val requested = WatchLiveSelection.read(query) ?: return false
        return requested.target != null && requested.account != null && requested == app.liveSelection(source)
    }
    /** Origin-device navigation closes a call's media locally BEFORE any reader/network/foreground wait. It is no revocation: delegated work goes on, and with no media up there is nothing to tell the Phone. */
    fun navigationChanged(){
        val old=id?:return;val target=node
        if(mediaId!=null){hangup();return}
        if(mutable.value.pending){end();return}
        if(owedHere)return
        // Nothing is owed to this control: it ends with the screen, and the Phone's follow of it too. A debt the Phone has not reported goes on, and hears "lost" if it comes for this control.
        authorized=false;id=null;node=null;save()
        if(target!=null)app.scope.launch{sendControl(target,JSONObject().put("v",1).put("id",old).put("op","end").put("hangup",true).put("navigated",true).put("probe",UUID.randomUUID().toString()))}
    }
    fun setIdle(seconds:Int){
        if(seconds !in 1..60)return
        app.scope.launch{val target=phone()?:return@launch;sendControl(target,JSONObject().put("v",1).put("id",UUID.randomUUID().toString()).put("op","idle").put("seconds",seconds).put("revision",app.settings.value.revision))}
    }
    fun setMode(enabled:Boolean){
        if(!enabled)end(liveOff=true)
        app.scope.launch{val target=phone()?:return@launch;sendControl(target,JSONObject().put("v",1).put("id",UUID.randomUUID().toString()).put("op","mode").put("enabled",enabled).put("revision",app.settings.value.revision))}
    }
    /** R37: [keepPending]: a failed status probe of a call that was pending leaves it pending while its media is still awaited (never raises it).
     * R38 (T6): so does a failed send of the call's own Start: sendMessage is best-effort, so the Start may have arrived. */
    private suspend fun sendControl(target:String,j:JSONObject,keepPending:Boolean=false){
        try{Wearable.getMessageClient(app).sendMessage(target,COMMAND,j.toString().toByteArray()).await()}
        catch(c:CancellationException){throw c}
        // R37: a failed message (an End, Start or status) of a control that a newer control has replaced leaves the newer one alone.
        // R38: so does any late failure once this control's media is open: the Phone answered, so the call's state is the media's.
        catch(error:Exception){
            val op=j.optString("op")
            Log.w(TAG,"Phone control send unconfirmed op=$op cause=${error.javaClass.simpleName}")
            if(op!="end" && op!=WatchLiveSelection.UPDATE && (id==null || j.optString("id")==id) && mediaId==null)mutable.value=mutable.value.copy(status="Phone control not confirmed; check Phone",pending=keepPending&&awaitingMedia&&mutable.value.pending)
        }
    }
    private fun command(op:String,recognizedText:String?=null,wakeTurn:Boolean=false,wakeClaimId:String?=null,wakeRevision:Long?=null){
        val request=id?:return
        // A probe overtaking a wake Start on Phone can retire the still-pending control.
        if(op!="start"&&wakeStartDeadline!=null)return
        app.scope.launch{
            val target=phone()
            if(id!=request)return@launch
            if(target==null || (node!=null && node!=target)){
                if(wakeTurn)failWakeStart("phone_unavailable","Paired Phone unavailable. Say a new wake phrase when connected")else end()
                return@launch
            }
            if(wakeTurn && (!app.settings.value.watchLiveEnabled || app.settings.value.revision!=wakeRevision)){
                failWakeStart("settings_changed","Wake settings changed. Say a new wake phrase");return@launch
            }
            node=target;save();val probe=UUID.randomUUID().toString();pendingProbe=probe
            val wasPending=mutable.value.pending
            mutable.value=mutable.value.copy(pending=true)
            val message=JSONObject().put("v",1).put("id",request).put("op",op).put("probe",probe).apply{
                if(op=="mute")put("muted",!mutable.value.muted)
                if(op=="start")app.liveSelection(target).writeTo(this)
                if(op=="start"&&!recognizedText.isNullOrBlank())put("recognized",recognizedText)
                if(op=="start"&&ordinaryAudio()&&directMediaNetwork(app))put(WatchDirectLive.START,true) // B: the Phone may choose this Watch's own direct media; otherwise it opens its relay
                if(op=="start"&&wakeTurn){put("wake",true);put("wake_revision",wakeRevision);if(wakeClaimId!=null)put("wake_claim_id",wakeClaimId)}
            }
            if(op=="start" && wakeTurn)wakeSent=true
            if(op=="start")Log.i(TAG,"Phone control start sending wake=$wakeTurn")
            sendControl(target,message,keepPending=(op=="start"||op=="status")&&wasPending)
        }
    }
    fun onStatus(source:String,bytes:ByteArray){
        if((source!=node&&node!=null) || bytes.size>WatchLiveWire.MAX_PACKET)return
        val j=try{JSONObject(bytes.toString(Charsets.UTF_8))}catch(_:Exception){return}
        if(source!=node){if(j.optInt("v")==2)WatchLiveWire.parse(bytes)?.let{onMedia(source,it)};return}
        if(j.optInt("v")==2){WatchLiveWire.parse(bytes)?.let{onMedia(source,it)};return}
        if(bytes.size>4096 || j.optInt("v")!=1 || j.optString("id")!=id || j.opt("watch_audio")!=true || j.opt("phone_audio")!=false)return
        val seq=(j.opt("seq") as? Number)?.toLong()?:return
        val active=j.opt("active") as? Boolean?:return;val muted=j.opt("muted") as? Boolean?:return
        val epoch=(j.opt("epoch") as? String)?.takeIf{it.length in 1..80}?:return
        if(epoch!=phoneEpoch){
            if(pendingProbe==null || j.optString("probe")!=pendingProbe)return
            // A positively answered status probe from a NEW Phone process revokes the old
            // process's media. This is not an unbound same-epoch idle/End instruction.
            if(mediaId!=null){authorized=false;stopMedia()}
            phoneEpoch=epoch;sequence=-1
        }
        if(seq<=sequence)return
        // v1 sequence and v2 media sequence are different domains. A delayed state for m1
        // cannot terminate/mute m2, even when its v1 sequence is newer. Unbound old v1 is
        // presentation-only once a v2 peer exists; current End carries the exact media id.
        if(mediaId!=null && j.optString("media")!=mediaId)return
        sequence=seq;if(j.optString("probe")==pendingProbe)pendingProbe=null
        if(!active){
            if(awaitingMedia)Log.i(TAG,"Phone returned inactive before media open")
            observeDirectControl(DirectControlObservation.INACTIVE)
            val kind=when(val reason=j.optString("end_reason")){
                "idle","provider","failure","scope","fence","privacy","cap" -> reason
                else -> "explicit"
            }
            stopMedia(settleCapture=true,kind=kind)
            owedHere=j.opt("owes")==true
            // Work the Phone still owes this device keeps its control through any end: a reopen is a fresh media with fresh admission. With nothing owed, an end that is no hang-up or idle clears it.
            if(j.opt("owes")==true)authorized=app.settings.value.watchLiveEnabled
            else if(j.optString("end_reason") !in WORK_KEEPING_ENDS){authorized=false;id=null;node=null;save()}
        }
        // B: a Mute takes effect on the Watch's own capture when the Phone's state says so, not behind any queued provider commands.
        if(direct&&muted!=phoneMuted){phoneMuted=muted;media?.mute(muted)}
        val billing = (j.opt("billing_notice") as? String)?.takeIf { active && mediaId != null && it.isNotBlank() }
        mutable.value=mutable.value.copy(active=active&&mediaId!=null,muted=muted,billingNotice=billing?.take(300),
            status=if(focusPaused)"Watch Live audio temporarily interrupted" else j.optString("status").take(300),pending=active&&awaitingMedia,listening=!focusPaused&&active&&mediaId!=null&&j.opt("listening")==true)
    }
    private fun onMedia(source:String,p:WatchLiveWire.Packet){
        if(source!=node || p.id!=id || !authorized || !app.settings.value.watchLiveEnabled){
            // The Phone is reopening a control this Watch cannot honour: it hears that now, and its fallback does not wait for the setup bound.
            if(p.op=="open"){
                Log.i(TAG,"media open ignored reason=control_authority")
                if(node==null||source==node)app.scope.launch{sendControl(source,JSONObject().put("v",1).put("id",p.id).put("op","lost").put("probe",UUID.randomUUID().toString()))}
            }
            return
        }
        if(p.op=="open"){
            if(p.media==mediaId || p.media in retired || retired.size>=1024 || p.seq!=1L){Log.i(TAG,"media open ignored reason=media_sequence_or_history");return}
            if(phoneEpoch!=null && phoneEpoch!=p.epoch){Log.i(TAG,"media open ignored reason=phone_epoch");return}
            // R37: the new media is published active and pending below, in this same turn: replacing the old one publishes no idle state.
            phoneEpoch=p.epoch;stopMedia(publish=false);mediaId=p.media;rx=1;tx=0;lastPhone=now()
            openedAtMs=now();setupObserved=false;callStarted=false;relayObserved=false
            lifetime=LiveLifetime(openedAtMs,app.settings.value.liveIdleSeconds*1000L,waitingForConnection=true)
            val target=node?:return
            val q=Channel<ByteArray>(64);outgoing=q
            sender=app.scope.launch{try{for(b in q)Wearable.getMessageClient(app).sendMessage(target,COMMAND,b).await()}catch(c:CancellationException){throw c}catch(error:Exception){if(mediaId==p.media)refuse("Watch signaling failed; no Phone audio fallback",WatchLiveSetupStep.SIGNALING,error)}}
            val declaredMute=runCatching{p.body.isNotBlank() && JSONObject(p.body).optBoolean("muted")}.getOrDefault(false)
            val options=runCatching{JSONObject(p.body)}.getOrNull()
            streamId=options?.optString("stream")?.takeIf{it.matches(Regex("[A-Za-z0-9-]{1,80}"))}
            privateOwned=app.settings.value.privateAudio || options?.optBoolean("private")==true
            direct=options?.optBoolean(WatchDirectLive.OPEN)==true;phoneMuted=false
            providerEventRelay = if (direct) WatchDirectLive.EventRelay(
                openedAtMs, options?.opt(WatchDirectLive.NORMALIZED_TRANSCRIPTS) == true,
                framelessTurns = options?.opt(WatchDirectLive.FRAMELESS_TURNS) == true,
                framelessControl = options?.opt(WatchDirectLive.FRAMELESS_CONTROL) == true,
            ) else null
            automaticMedia=options?.optBoolean("automatic")==true
            // Proactive messages also use automatic media. Only Phone knows which opens carry replies.
            quietFailure=automaticMedia && options?.optBoolean("quiet_failure")==true
            val trigger = when {
                automaticMedia -> "automatic"
                options?.optString("trigger") == "wake" || pendingWakeClaim != null -> "wake"
                else -> "manual"
            }
            val reason = options?.optString("automatic_reason")?.takeIf { it == "report" || it == "reply" }
            val start = if (automaticMedia) openedAtMs else talkAt ?: openedAtMs
            talkAt=null
            failure=null
            val observation = FieldTrace.current?.let { LiveObservation(DiagOrigin.WATCH, start, now) }
            observation?.event("live_admitted", "trigger" to trigger, "automatic" to reason)
            setup=DiagTrace(DiagStage.LIVE_INPUT, observation)
            observation?.watchStep(WatchLiveSetupStep.ADMISSION_SETUP)
            // Never inferred: the wearer's opt-in, as this Watch holds it, and its current admission. The Phone's word can only take a microphone away.
            val phoneSaidListenOnly=options?.optBoolean("listen_only")==true
            // A phrase already heard keeps its claim and handoff: this media plays and leaves them alone.
            listenOnly=phoneSaidListenOnly||(automaticMedia&&(app.voice.wakeEpisodePending||!(app.settings.value.lateReplyLiveMic&&hasMicrophonePermission()&&backgroundMicAdmitted())))
            listenOnlyReported=false
            outputToken=options?.optString("output")?.takeIf{it.matches(Regex("[A-Za-z0-9-]{1,80}"))}
            inputHold=options?.optString("input_hold")?.takeIf{it.matches(Regex("[A-Za-z0-9-]{1,80}"))}
            mutable.value=WatchLiveState(active=true,muted=declaredMute,pending=true,status=if(listenOnly)"Preparing late reply playback · microphone off" else "Admitting Watch microphone…",listenOnly=listenOnly)
            if(listenOnly&&!phoneSaidListenOnly)reportListenOnly()
            val token=++generation
            Log.i(TAG,"media open direct=$direct automatic=$automaticMedia listen_only=$listenOnly")
            guard=app.scope.launch{
                val deadline=openedAtMs+LiveLifetime.CONNECT_MS
                var pinged=now()
                while(isCurrent(token)){
                    delay(500)
                    if(backgroundMicrophone?.holdsLiveCall(token)==false){backgroundMicrophoneLost(token);break}
                    if(!eligible()){refuse("Watch microphone permission/private route changed",WatchLiveSetupStep.ELIGIBILITY_CHANGED,fail=ineligible());break}
                    if(now()-lastPhone>=5000){refuse("Phone control lease expired; Watch microphone closed",WatchLiveSetupStep.CONTROL_LEASE);break}
                    if(media==null && now()>=deadline){refuse(if(listenOnly)"Android did not admit Watch Live playback" else "Android did not admit Watch microphone",WatchLiveSetupStep.NOT_ADMITTED);break}
                    // B: the Phone hears that this Watch's own direct media is alive (the relay's PCM stream shows that for the relay).
                    if(direct&&now()-pinged>=1000){pinged=now();emit("ping")}
                    checkLifetime()
                }
            }
            try{admission(token)}catch(error:Exception){if(!downgradeLateMicrophone(token))refuse(if(listenOnly)"Android refused Watch Live playback" else "Android refused Watch foreground microphone; allow access and use Talk",WatchLiveSetupStep.SERVICE_START,error)}
            return
        }
        if(p.media!=mediaId || p.epoch!=phoneEpoch || p.seq<=rx)return
        if(p.seq!=rx+1){refuse("Phone control sequence lost; Watch microphone closed",WatchLiveSetupStep.CONTROL_SEQUENCE);return}
        rx=p.seq;lastPhone=now()
        when(p.op){
            "dialogue"->if(p.body=="output"||p.body=="input")lifetime?.dialogue(now())
            "wake_pending" -> when (p.body) {
                "true" -> lifetime?.holdWakeIdle(now())
                "false" -> lifetime?.releaseWakeIdle(now())
                else -> Unit
            }
            "answer"->{
                val waiter=answer
                observeDirectControl(if(waiter?.isActive==true)DirectControlObservation.ANSWER_WITH_WAITER else DirectControlObservation.ANSWER_WITHOUT_WAITER)
                waiter?.complete(p.body)
            }
            "event"->{if(runCatching{JSONObject(p.body).optString("type")}.getOrNull()=="session.started")providerStarted()}
            "send"->{
                if(media?.send(p.body)!=true)refuse("Watch DataChannel unavailable; message not delivered",WatchLiveSetupStep.DATA_CHANNEL)
                // The Phone can send an exact read after an extended quiet hold.
                // Give its actual provider handoff the same bounded output grace.
                else if(direct && callStarted)lifetime?.holdReportIdle(now()+LiveLifetime.REPORT_OUTPUT_GRACE_MS)
            }
            "mute"->{val muted=p.body=="true"
                if(direct&&!muted&&phoneMuted)return // an older queued unmute; only the newer state can unmute
                media?.mute(muted);mutable.value=mutable.value.copy(muted=muted)}
            "output"->{if(p.body=="true" && !focusPaused && route?.valid()!=true)refuse("Watch output route unconfirmed",WatchLiveSetupStep.OUTPUT_ROUTE)else media?.output(p.body=="true")}
            "private"->{selectPrivate(p.body.takeIf{it.matches(Regex("[A-Za-z0-9-]{1,80}"))})}
            "input_watch"->{if(p.body==inputHold&&inputHold!=null){
                if(inputHeld&&media?.holdInput(false)!=true){refuse("Watch input release unavailable; start a new Talk",WatchLiveSetupStep.INPUT_RELEASE);return}
                inputHeld=false;inputHold=null
            }}
            "silence"->{observeDirectControl(DirectControlObservation.SILENCE);media?.silence()}
            "listen_only"->dropMicrophone()
            "close"->{observeDirectControl(DirectControlObservation.CLOSE);stopMedia(settleCapture=true)}
            "ping"->Unit
        }
    }
    private fun providerStarted(){
        if(!callStarted){
            setup.live?.milestone("session_started")
            setup.live?.event("live_started")
            Log.i(TAG,"session.started direct=$direct")
        }
        lifetime?.connected(now());callStarted=true
    }
    internal fun isCurrent(token:Long)=authorized&&mediaId!=null&&generation==token
    internal fun admissionRefused(token:Long,error:Throwable?=null,foreground:Boolean=false){
        if(isCurrent(token))refuse(if(listenOnly)"Android refused Watch Live playback" else "Android refused Watch foreground microphone; allow access and use Talk",if(foreground)WatchLiveSetupStep.ADMISSION_SETUP else WatchLiveSetupStep.SERVICE_FOREGROUND,error)
    }
    private fun hasMicrophonePermission()=app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
    private fun eligible()=app.settings.value.watchLiveEnabled&&(listenOnly||hasMicrophonePermission())
    /** The opt-in went off during its own automatic playback: capture and transmission stop; the reply and its output stay. */
    private fun dropMicrophone(){listenOnly=true;media?.dropMicrophone();mutable.value=mutable.value.copy(inputActive=false,listening=false,listenOnly=true,status=LISTEN_ONLY_STATUS);WatchLiveVoiceService.running?.wordsChanged()}
    /** The microphone an automatic late reply opted into was refused before its media began: once, the reply goes on as output only, or that media is refused if this is refused too. False: not such a media. A deliberate Talk or wake never comes here. */
    internal fun downgradeLateMicrophone(token:Long):Boolean{
        if(!isCurrent(token)||!automaticMedia||listenOnly||media!=null)return false
        listenOnly=true
        mutable.value=mutable.value.copy(inputActive=false,listening=false,listenOnly=true,status="Preparing late reply playback · microphone off")
        reportListenOnly()
        try{admission(token)}catch(error:Exception){refuse("Android refused Watch Live playback",WatchLiveSetupStep.SERVICE_START,error)}
        return true
    }
    /** The notification's words for the media that is up. */
    internal fun mediaWords()=when{
        listenOnly&&privateOwned->"Late reply playback · Phone private Live output · microphone off"
        listenOnly->"Late reply playback · microphone off · End stops Live, not Hermes work"
        direct->"Watch microphone/speaker · Watch network (direct) · End leaves Hermes work running"
        else->"Watch microphone · Phone network relay · End leaves Hermes work running"
    }
    private fun captureOnlyRoute()=object:WatchLiveRoute{override fun open()=true;override fun valid()=true;override fun close(){}}
    private var directPrivateLoggedFor:Long?=null
    /** Sticky private ownership: removal never re-enables a public Watch speaker. Only a fresh Talk may choose local output. */
    private fun selectPrivate(token:String?) {
        if(direct){
            if(directPrivateLoggedFor!=generation){
                directPrivateLoggedFor=generation
                Log.i(TAG,"direct call kept its Watch output")
            }
            return
        }
        privateOwned=true;outputToken=token
        val local=media?:return // admission still pending: no stop receipt until the real adapter exists
        try{
            local.phoneOutput() // returns only after the default adapter has stopped/released its native player
            route?.close();route=captureOnlyRoute();check(route?.open()!=false)
        }catch(error:Exception){refuse("Watch private-output stop was not confirmed; Live stopped without speaker fallback",WatchLiveSetupStep.PRIVATE_STOP,error);return}
        if(token!=null&&!emit("private_ready",token))refuse("Private output confirmation unavailable; Live stopped without fallback",WatchLiveSetupStep.PRIVATE_CONFIRMATION)
    }
    internal fun admitted(token:Long){
        if(!isCurrent(token)||media!=null)return
        if(!eligible()){refuse("Watch microphone is denied or busy; no Phone microphone fallback",WatchLiveSetupStep.NOT_ELIGIBLE,fail=ineligible());return}
        if(app.voice.capturing){
            if(!automaticMedia){refuse("Watch microphone is denied or busy; no Phone microphone fallback",WatchLiveSetupStep.BUSY);return}
            // The microphone is someone else's now: the reply still plays, and what reads the state and the Phone are told.
            if(!listenOnly){
                listenOnly=true
                mutable.value=mutable.value.copy(inputActive=false,listening=false,listenOnly=true,status="Preparing late reply playback · microphone off")
                reportListenOnly();WatchLiveVoiceService.running?.wordsChanged()
            }
        }
        if(direct&&(privateOwned||!ordinaryAudio())){refuse("Watch audio is private or on a headset; direct Watch Live stopped before microphone or network. Start a new Talk",WatchLiveSetupStep.DIRECT_AUDIO);return}
        Log.i(TAG,"media admitted direct=$direct listen_only=$listenOnly")
        if(!listenOnly)app.voice.coordinator.onBusy();app.stopPlayback("Watch Live owns audio")
        cpu=app.getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"HermesVoice:watch-live").apply{setReferenceCounted(false);acquire(LiveLifetime.ABSOLUTE_CAP_MS + 60_000L)}
        val trace=setup
        connection=app.scope.launch(trace){
            var step=WatchLiveSetupStep.ROUTE_THREW;trace.live?.watchStep(step) // R32: the setup step this connection is in, for its one observation
            // Inside connect the media names its own Channel step.
            fun at():WatchLiveSetupStep {
                val adapterStep=media?.setupStep
                return when {
                    step==WatchLiveSetupStep.CHANNEL_OPEN -> adapterStep ?: step
                    direct&&step==WatchLiveSetupStep.ANSWER&&adapterStep?.stage==DiagStage.LIVE_ANSWER -> adapterStep
                    else -> step
                }
            }
            try{
                val r=if(privateOwned)captureOnlyRoute() else routeFactory{if(isCurrent(token)&&!privateOwned){media?.silence();app.scope.launch{if(isCurrent(token)&&!privateOwned)refuse("Watch audio route/focus lost; no speaker fallback",WatchLiveSetupStep.ROUTE_LOST)}}}
                route=r;val opened=r.open();if(!opened)step=r.refusal?:WatchLiveSetupStep.ROUTE_NOT_VALID
                check(opened){"Watch communication audio route unavailable"}
                if(!isCurrent(token)){r.close();return@launch}
                Log.i(TAG,"media route opened direct=$direct")
                r.observeFocus{held->
                    if(isCurrent(token)&&!privateOwned)try{
                        if(!held){
                            val edge=!focusPaused
                            focusPaused=true
                            mutable.value=mutable.value.copy(focusPaused=true,inputActive=false,listening=false,status="Watch Live audio temporarily interrupted")
                            media?.focusPaused(true)
                            // R146 F10: the Phone holds owed answers only on this explicit pause of this call's authenticated stream.
                            if(edge)emit("focus","paused")
                        }else if(focusPaused){
                            // Same generation/Phone epoch/control lease and policy only. No new focus or peer.
                            if(!eligible()||!app.phoneSignedIn||!r.valid()||now()-lastPhone>=5000)
                                refuse("Watch Live resume no longer authorized; no fallback",WatchLiveSetupStep.ROUTE_LOST)
                            else{
                                focusPaused=false
                                mutable.value=mutable.value.copy(focusPaused=false,listening=false,status="Watch Live audio resumed; checking microphone")
                                media?.focusPaused(false)
                                emit("focus","resumed")
                            }
                        }
                    }catch(error:Exception){if(isCurrent(token))refuse("Watch audio interruption could not be applied safely; no fallback",WatchLiveSetupStep.ROUTE_LOST,error)}
                }
                step=WatchLiveSetupStep.MEDIA_FACTORY;trace.live?.watchStep(step)
                val t=mediaFactory();media=t
                if(focusPaused)t.focusPaused(true)
                step=WatchLiveSetupStep.MEDIA_SETUP;trace.live?.watchStep(step)
                if(privateOwned)selectPrivate(outputToken)
                t.observeActivity{input->app.scope.launch{if(isCurrent(token)){lifetime?.dialogue(now());emit("activity",if(input) "input" else "output")}}}
                t.observeMicrophone{active->app.scope.launch{if(isCurrent(token)&&!listenOnly){val admitted=active&&!focusPaused;mutable.value=mutable.value.copy(inputActive=admitted);emit("microphone",admitted.toString())}}}
                t.observeInputRoute{description->app.scope.launch{if(isCurrent(token))emit("input_route",description)}}
                t.mute(mutable.value.muted||listenOnly) // a mute received before admission is the native capture state before connect
                if(listenOnly)t.dropMicrophone()
                inputHold?.takeUnless{listenOnly}?.let{hold->if(t.holdInput(true)){inputHeld=true;check(emit("input_ready",hold))}}
                step=WatchLiveSetupStep.CHANNEL_OPEN
                t.connect({offer->
                    step=WatchLiveSetupStep.OFFER_NOT_SENT;trace.live?.watchStep(step)
                    val deferred=CompletableDeferred<String>()
                    answer=deferred
                    check(emit("offer",offer))
                    Log.i(TAG,"media offer queued")
                    step=WatchLiveSetupStep.ANSWER;trace.live?.watchStep(step)
                    observeDirectControl(DirectControlObservation.ANSWER_WAITING)
                    liveWait(LiveBound.WATCH_ANSWER,150_000){deferred.await()}
                }) { raw ->
                    val receivedAtMs = now()
                    app.scope.launch {
                        if (isCurrent(token)) {
                            if (runCatching { JSONObject(raw).optString("type") }.getOrNull() == "session.started") providerStarted()
                            if (direct && !callStarted && raw == """{"type":"error"}""")
                                observeSetup(WatchLiveSetupStep.DIRECT_PEER,java.net.SocketException(),null)
                            if (!direct) emit("event", raw)
                            // The Phone handles the canonical caption or allowed control on its owned call.
                            else for (event in providerEventRelay?.forwardAll(raw, receivedAtMs).orEmpty()) {
                                if (emit("event", event)) continue
                                refuse("Watch could not hand a Live event to the Phone; direct Live stopped, nothing is retried", WatchLiveSetupStep.DIRECT_EVENTS)
                                break
                            }
                        }
                    }
                }
                if(!isCurrent(token)){t.close();return@launch}
                step=WatchLiveSetupStep.CONNECTED_NOT_SENT;trace.live?.watchStep(step)
                check(emit("connected"));if(focusPaused)emit("focus","paused") // R146 F10: a pause from before the stream existed
                Log.i(TAG,"media connected direct=$direct")
                mutable.value=mutable.value.copy(pending=false,status=if(listenOnly)LISTEN_ONLY_STATUS else if(privateOwned)"Watch microphone · Phone private Live output" else if(direct)"Watch microphone/speaker · Watch network (direct)" else "Watch microphone/speaker · Phone network relay")
            }catch(c:TimeoutCancellationException){
                // Our own setup bound, not a caller's Stop: close only this current generation
                // and settle its accepted handoff even while healthy Phone pings keep arriving.
                if(isCurrent(token)) {
                    if(trace.peerFailed)refuse(networkPathText(at()),at(),java.net.SocketException())
                    else refuse(timeoutText(at()),at(),c)
                }
                throw c
            }catch(c:CancellationException){
                // Preserve ordinary caller/Task cancellation and stale-generation semantics.
                // A Stop already retired its generation; only internal setup timeouts above add a refusal.
                if(isCurrent(token))observeSetup(at(),c,null)
                throw c
            }
            catch(error:Exception){if(isCurrent(token)){
                // A route that refused is the app's own refusal, not an exception.
                val at=at()
                if(at==WatchLiveSetupStep.DIRECT_NETWORK)refuse("Watch Live connection failed while ${DiagLabels.stage(at.stage)}. Watch has no validated internet route (Wi-Fi or LTE); direct Watch Live stopped, no Phone audio relay",at)
                else refuse("Watch Live unavailable: check paired Phone/network, Watch microphone/background permission and audio route; no automatic retry",at,error.takeUnless{at.n in 11..16})
            }}
        }
    }
    internal fun checkLifetime(){
        lifetime?.grace(app.settings.value.liveIdleSeconds)
        val reason=lifetime?.expired(now())?:return
        if(reason=="idle"){val muted=mutable.value.muted;emit("suspend");stopMedia(settleCapture=true,kind="idle");mutable.value=WatchLiveState(muted=muted,status="Watch Live idle; replies from its conversations can still resume Live")}
        else refuse("Watch Live absolute cost limit reached",WatchLiveSetupStep.COST_LIMIT)
    }
    private fun networkPathText(step: WatchLiveSetupStep) =
        "Watch Live connection failed while ${DiagLabels.stage(step.stage)} (network path); no automatic retry"

    private fun timeoutText(step: WatchLiveSetupStep) =
        "Watch Live setup timed out while ${DiagLabels.stage(step.stage)}; microphone closed, no automatic retry"

    private fun emit(op:String,body:String="",evidence:WatchLiveWire.Refusal?=null):Boolean {
        val i=id?:return false;val m=mediaId?:return false;val e=phoneEpoch?:return false
        val packet=runCatching{WatchLiveWire.packet(i,m,e,++tx,op,body,evidence)}.getOrNull()?:return false
        return outgoing?.trySend(packet)?.isSuccess==true
    }
    /** [step]: where this Watch refusal happened; [error]: the exception that ended it, if one did; [fail]: the type of the app's own refusal. */
    private fun refuse(message:String,step:WatchLiveSetupStep,error:Throwable?=null,fail:DiagFail?=null){
        if(direct)Log.w(TAG,"direct_refusal=${step.name}")
        else Log.w(TAG,"media refused step=$step cause=${error?.javaClass?.simpleName ?: "none"}")
        observeSetup(step,error,fail,refusal=true)
        val text = when {
            callStarted -> message
            failure?.result?.fail == DiagFail.TIMEOUT -> timeoutText(step)
            step in listOf(WatchLiveSetupStep.CHANNEL_OPEN, WatchLiveSetupStep.CHANNEL_STREAMS,
                WatchLiveSetupStep.DIRECT_PEER, WatchLiveSetupStep.DIRECT_REMOTE_DESCRIPTION) &&
                (error is ApiException || failure?.result?.fail in listOf(DiagFail.DISCONNECTED, DiagFail.IO)) -> networkPathText(step)
            else -> message
        }
        val status = if (quietFailure) "" else text
        emit("refused",text,failure);authorized=false;stopMedia(settleCapture=true);mutable.value=WatchLiveState(status=status)
    }
    private fun ineligible()=if(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)DiagFail.AUTH else DiagFail.CANCELLED
    /** R32: a Watch refusal of this media before the Phone relayed its session.started, or a setup bound that elapsed (a cancellation
     * that was no Stop), is recorded once, before teardown, in the Watch's own journal: live_setup_failed (origin watch), n the fixed
     * [WatchLiveSetupStep], stage, fail/cause by the error's TYPE (or the step's own refusal type), status a Play services Task status,
     * ms since the Watch received this media's open. Never a message, id, device, endpoint or SDP. A Stop, a Phone end and stale
     * callbacks are not refusals; a refusal after the start is not setup. R34: such a [refusal] after the relayed session.started is
     * where the Watch stopped the started call: recorded once per media as live_ended (origin watch, stage live_start), [DiagEvent.n]
     * the same fixed step (for a media loss, the step the media reported); nothing else is recorded after the start. A loss the Phone's
     * own teardown caused before its silence arrived is recorded the same way: only the Phone's end tells the two apart. */
    private fun observeSetup(step:WatchLiveSetupStep,error:Throwable?,fail:DiagFail?,refusal:Boolean=false){
        if(mediaId==null||setupObserved||(callStarted&&!refusal))return
        setupObserved=true
        val chain=generateSequence(error){it.cause?.takeIf{cause->cause!==it}}.take(6).toList()
        val notAllowed=chain.any{it.javaClass.simpleName=="ForegroundServiceStartNotAllowedException"}
        val typed=error?.let{DiagClassify.of(it)}
        val kind=when{notAllowed->DiagFail.REFUSED;typed!=null->typed.fail;else->fail?:step.fail}
        val cause=when{notAllowed->DiagCause.REJECTED;typed!=null->typed.cause;kind==DiagFail.AUTH->DiagCause.AUTH;kind==DiagFail.TIMEOUT->DiagCause.TIMEOUT;kind==DiagFail.CANCELLED->DiagCause.CANCELLED;kind==DiagFail.DISCONNECTED->DiagCause.CONNECT;else->DiagCause.LOCAL}
        val bound=when {
            kind!=DiagFail.TIMEOUT -> if (setup.peerFailed) setup.expired else LiveBound.NONE
            step==WatchLiveSetupStep.CONTROL_LEASE -> LiveBound.CONTROL_LEASE
            step==WatchLiveSetupStep.NOT_ADMITTED -> LiveBound.WATCH_ADMISSION
            setup.expired!=LiveBound.NONE -> setup.expired
            else -> LiveBound.CONNECT
        }
        val result=DiagClassified(kind,cause,null)
        failure=WatchLiveWire.Refusal(step.n,step.stage,result,bound)
        if(!callStarted)setup.live?.failed(step.stage,bound,result,error,step.n)
        app.diag.record(if(callStarted)DiagCode.LIVE_ENDED else DiagCode.LIVE_SETUP_FAILED,DiagOrigin.WATCH,n=step.n,ms=(now()-openedAtMs).coerceAtLeast(0),fail=kind,
            stage=if(callStarted)DiagStage.LIVE_START else step.stage,cause=cause,status=chain.firstNotNullOfOrNull{(it as? ApiException)?.statusCode})
    }
    /** R41: once per media whose call started, however it stops (a Phone End or close too, which records no refusal): its relay counts in
     * the Watch's own journal, fixed numbers only, before teardown. */
    private fun observeRelay(media:WatchLiveMedia?){
        if(media==null||!callStarted||relayObserved)return
        val r=media.relay?:return
        relayObserved=true
        fun count(v:Long)=minOf(v,com.rumi.hermesvoice.core.diag.DiagLog.MAX_NUMBER.toLong()).toInt()
        app.diag.record(DiagCode.LIVE_RELAY_CAPTURE,DiagOrigin.WATCH,n=count(r.captured),ms=r.readWaitMs)
        app.diag.record(DiagCode.LIVE_RELAY_NONZERO,DiagOrigin.WATCH,n=count(r.nonzero),ms=r.speechMs)
        app.diag.record(DiagCode.LIVE_RELAY_SENT,DiagOrigin.WATCH,n=count(r.written),ms=r.writeMs)
    }
    /** R37: [publish] false only where the caller publishes the call's next busy state in the same turn (a new media's open). */
    private fun stopMedia(settleCapture:Boolean=false,publish:Boolean=true,kind:String="explicit"){
        if(mediaId!=null)setup.live?.event("live_ended","kind" to when(failure?.step){
            null -> kind
            WatchLiveSetupStep.COST_LIMIT.n -> "cap"
            else -> "failure"
        },
            "step" to failure?.step,"fail" to failure?.result?.fail?.wire,"bound" to failure?.bound?.wire)
        observeDirectControl(DirectControlObservation.RETIRED)
        ++generation;awaitingMedia=false;mediaId?.let{retired+=it};mediaId=null
        wakeStartDeadline?.cancel();wakeStartDeadline=null
        guard?.cancel();guard=null;connection?.cancel();connection=null;answer?.cancel();answer=null
        val old=media;media=null
        observeRelay(old)
        old?.silence();old?.close();route?.close();route=null;lifetime=null
        outputToken=null;streamId=null;privateOwned=false;direct=false;inputHold=null;inputHeld=false;listenOnly=false;automaticMedia=false;quietFailure=false;focusPaused=false
        providerEventRelay = null
        outgoing?.close();outgoing=null;val worker=sender;sender=null
        if(worker!=null)app.scope.launch{withTimeoutOrNull(3000){worker.join()};worker.cancel()}
        cpu?.let{if(it.isHeld)it.release()};cpu=null
        backgroundMicrophone?.liveCallEnded();backgroundMicrophone=null
        WatchLiveVoiceService.running?.callEnded()
        // The native owner is stopped before shared custody is settled; presence sees idle last.
        if(settleCapture){
            // Only positive pre-send cancellation returns a claim. An uncertain send may have reached Phone.
            val unsentClaim=pendingWakeClaim?.takeUnless{wakeSent}
            pendingWakeClaim=null;wakeSent=false
            unsentClaim?.let{app.sendWakeClaim(com.rumi.hermesvoice.core.wake.WakeClaimMessage(com.rumi.hermesvoice.core.wake.WakeClaimMessage.Op.RELEASE,it))}
            settleWakeCapture()
        }
        if(publish)mutable.value=mutable.value.copy(active=false,inputActive=false,pending=false,listening=false,listenOnly=false,focusPaused=false,billingNotice=null)
    }
    fun settingsChanged(){
        if(!app.settings.value.watchLiveEnabled){if(id!=null)end(liveOff=true)}
        else if(app.settings.value.privateAudio && !privateOwned && mediaId!=null)selectPrivate(outputToken)
        if(mediaId!=null&&automaticMedia&&!listenOnly&&!app.settings.value.lateReplyLiveMic)dropMicrophone()
        lifetime?.grace(app.settings.value.liveIdleSeconds)
        syncResident()
    }
    fun refresh(){if(id!=null)command("status")}
    companion object {
        private const val TAG="HermesVoiceWatchLive"
        private const val WAKE_START_TIMEOUT_MS=270_000L
        const val COMMAND=WatchLinkPaths.LIVE_CONTROL;const val STATUS=WatchLinkPaths.LIVE_STATUS
        private const val LISTEN_ONLY_STATUS="Late reply playback · microphone off"
        private const val SIGN_IN_STATUS="Sign in on Phone to use Watch Live"
        private const val RESIDENT_REFUSED_STATUS="Live is on, but Android refused its notification service; opening the app tries again"
        /** Phone ends that say nothing about delegated work: the control stays so that work can reopen this Watch. Every other end takes it back. */
        private val WORK_KEEPING_ENDS=setOf("hangup","idle","cap","provider","handoff")
    }
}
