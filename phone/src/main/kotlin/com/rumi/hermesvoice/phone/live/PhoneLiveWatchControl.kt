package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.headset.HeadsetText
import com.rumi.hermesvoice.core.headset.VoiceRoute
import android.util.Log
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.live.WatchLiveSelection
import com.rumi.hermesvoice.core.wake.WakeAdmission
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.phone.DataLayerWatchTransport
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.WatchSettingsSync
import com.rumi.hermesvoice.phone.confirmWatchSelection
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.flow.collect
import org.json.JSONObject

/** Exact-node controls only. No PCM, backend credential, provider route field or playback receipt travels here. */
class PhoneLiveWatchControl(private val app: PhoneApp) {
    private var remote: WatchLiveTransport? = null
    /** B: the current call's Watch-owned direct media, when the Phone chose it instead of [remote]; at most one of the two exists. */
    private var direct: WatchDirectLiveTransport? = null
    fun privateChanged(){remote?.privateChanged();direct?.privateChanged()}
    fun outputAdmitted(ok:Boolean){remote?.outputAdmitted(ok)}
    internal fun inputRequested(request:String)=remote?.inputRequested(request)==true
    internal fun inputAdmitted(request:String,ok:Boolean){remote?.inputAdmitted(request,ok)}
    fun audioChannel(channel:ChannelClient.Channel){
        if(remote?.receiveAudio(channel)!=true)Wearable.getChannelClient(app).close(channel)
    }
    internal fun admitting(node:String,call:String){if(owner?.first==node)ownerCall=call}
    /** This Watch's control is the only way to its microphone; without it a reopen is futile. */
    internal fun canReopen(node:String)=owner?.first==node
    internal suspend fun confirmSelection(node: String, id: String, selection: WatchLiveSelection): Boolean {
        if (owner != (node to id)) return false
        val query = selection.writeTo(JSONObject().put(WatchLiveSelection.CHECK_CONTROL, id))
        val transport = runCatching { DataLayerWatchTransport(app, node) }.getOrNull() ?: return false
        return confirmWatchSelection(transport, query) && owner == (node to id)
    }
    internal fun transport(w:PhoneApp.Wiring,node:String):LiveTransport {
        val (ownerNode,id)=owner ?: error("Watch control lease missing")
        check(ownerNode==node)
        ownerCall=app.live.callIdentity()
        val transmit:suspend(ByteArray)->Unit={ bytes -> Wearable.getMessageClient(app).sendMessage(node,WatchLinkPaths.LIVE_STATUS,bytes).await() }
        // B: the Watch's own Start said its audio is ordinary and no Phone private output is selected: the Watch owns the media directly.
        // Otherwise the qualified Phone-owned relay, unchanged. Decided here, before any media; never switched inside a call.
        val output = app.headset.route()
        check(app.settings.effectiveWatchSettings().watchLiveEnabled && output !is VoiceRoute.Blocked)
        if(ownerDirect && output.device(VoiceOrigin.WATCH) == VoiceOrigin.WATCH){Log.i(TAG,"media selected path=direct");remote=null;return WatchDirectLiveTransport(app,w.dashboard,node,id,ownerCall!!,processEpoch,
            {bytes->Wearable.getMessageClient(app).sendMessage(node,WatchLinkPaths.LIVE_STATUS,bytes)}).also{direct=it}}
        direct=null
        Log.i(TAG,"media selected path=relay")
        return WatchLiveTransport(app,w.dashboard,node,id,ownerCall!!,processEpoch,transmit).also { remote=it }
    }
    private var owner: Pair<String,String>? = null
    /** B: the owner's Start declared ordinary Watch audio ([com.rumi.hermesvoice.core.live.WatchDirectLive.START]). */
    private var ownerDirect = false
    /** B: what [transport] chooses for the owner on the current inputs (the foreground notification's words only, never authority). */
    internal fun directPlanned()=owner!=null&&ownerDirect && app.headset.route().device(VoiceOrigin.WATCH) == VoiceOrigin.WATCH
    /** B: a direct call's Watch acts on this state at once, and a lost send has no other retry: its heartbeat repeats the current state. */
    internal fun repeatState(){sendState()}
    private var ownerCall: String? = null
    private val retired = HashSet<Pair<String, String>>()
    private class PendingStart(val selection: WatchLiveSelection?) {
        var conflict = false
        var waiters = 0

        fun update(selection: WatchLiveSelection) {
            if (this.selection?.target != null && this.selection.conflictsWithStart(selection)) conflict = true
        }
    }
    private val pendingStarts = HashMap<Pair<String, String>, PendingStart>()
    private var pendingStartCount = 0
    // The listener can receive End while Main is still in startCall, even before WakeStart is
    // published. Track just these claim-bearing controls across receipt and synchronous start.
    private class PendingWakeControl(val node: String, val id: String, val claim: String) {
        var cancelled = false
        var hold: WakeAdmission.LiveStartHold? = null
    }
    private val pendingWakeLock = Any()
    private val pendingWakes = ArrayList<PendingWakeControl>()

    internal fun holdForWakeStart(coordinator: WakeAdmission, node: String, id: String, claim: String): WakeAdmission.LiveStartHold? =
        synchronized(pendingWakeLock) {
            val hold = coordinator.holdForLiveStart(claim, VoiceOrigin.WATCH, node) ?: return null
            for (pending in pendingWakes) {
                if (pending.node == node && pending.id == id && pending.claim == claim) {
                    pending.hold = hold
                    if (pending.cancelled) hold.revoke()
                }
            }
            hold
        }

    private fun revokePendingWake(node: String, id: String) {
        synchronized(pendingWakeLock) {
            for (pending in pendingWakes) {
                if (pending.node == node && pending.id == id) {
                    pending.cancelled = true
                    pending.hold?.revoke()
                }
            }
        }
        // After start returns, an asynchronous media admission may still own the hold.
        app.existingLive()?.revokePendingWatchWake(node, id)
    }
    private val processEpoch = java.util.UUID.randomUUID().toString()
    private var sequence = 0L
    init { app.mainScope.launch { app.live.state.collect { sendState() } } }

    fun receive(node:String,bytes:ByteArray) {
        if(bytes.size>com.rumi.hermesvoice.core.live.WatchLiveWire.MAX_PACKET) return
        val j=try{JSONObject(bytes.toString(Charsets.UTF_8))}catch(_:Exception){return}
        if(j.optInt("v") !in 1..2) return
        val id=j.optString("id").takeIf{it.matches(Regex("[a-zA-Z0-9-]{1,80}"))}?:return
        val op=j.optString("op")
        if(j.optInt("v")==1 && op !in setOf("start","end","mute","mode","status","idle","lost",WatchLiveSelection.UPDATE)) return
        val selection = if (op == "start" || op == WatchLiveSelection.UPDATE) WatchLiveSelection.read(j) else null
        val malformedSelection = op == "start" && selection == null && WatchLiveSelection.hasEnvelope(j)
        if (op == WatchLiveSelection.UPDATE && selection == null) return
        val probe=(j.opt("probe") as? String)?.takeIf{it.length<=80}.orEmpty()
        val wakeControl=op=="start" && (j.opt("wake")==true || j.has("wake_claim_id") || j.has("recognized"))
        val wakeClaim=(j.opt("wake_claim_id") as? String)?.takeIf{com.rumi.hermesvoice.core.wake.WakeClaimMessage.isValidClaimId(it)}
        if(op=="start" && ((j.has("wake") && j.opt("wake") !is Boolean) || (j.has("wake_claim_id") && wakeClaim==null))){
            Log.i(TAG,"start refused reason=bad_wake_fields");return
        }
        if(j.optInt("v")==1 && op=="end") revokePendingWake(node,id)
        if(op=="start")Log.i(TAG,"start received wake=$wakeControl claim=${wakeClaim!=null}")
        val wakeWiring=if(op=="start")runCatching{app.wiring()}.getOrNull() else null
        val wakeScope=if(op=="start")app.bodyScope() else null
        val wakeRevision=if(op=="start")app.settings.watchSettings().revision else null
        val startAuthority=if(op=="start")app.live.startAuthority() else null
        val pendingWake = if (j.optInt("v")==1 && op=="start" && wakeClaim!=null) {
            PendingWakeControl(node,id,wakeClaim).also { synchronized(pendingWakeLock) { pendingWakes.add(it) } }
        } else null
        fun releaseUnadmitted(){
            if(wakeControl && wakeClaim!=null && !app.live.holdsWakeClaim(VoiceOrigin.WATCH,node,wakeClaim))
                wakeWiring?.core?.wakeAdmission?.release(wakeClaim,VoiceOrigin.WATCH,node)
        }
        fun refuseStart(reason:String,status:String?=null){
            Log.i(TAG,"start refused reason=$reason")
            releaseUnadmitted()
            if(status!=null)inactive(node,id,probe,status)
        }
        val processing = app.mainScope.launch {
            // R35: a Watch v2 media packet is handed on before any wait, so the current transport sees exactly the Wear listener's own
            // arrival order (one listener thread, FIFO onto main). Only that transport consumes it, and it admits only its exact owner
            // node (admitted by the capability check of its Start below), control, media, process epoch and next sequence, under the
            // current account and call. The reachable-capability lookup discovers a Watch-role node for v1 controls; per media packet
            // independent lookups could only reorder (Task completion order) or silently drop the owner's own packets into a sequence gap.
            if(j.optInt("v")==2){com.rumi.hermesvoice.core.live.WatchLiveWire.parse(bytes)?.let{remote?.receive(node,it);direct?.receive(node,it)};return@launch}
            val pending=node to id
            // Loss is terminal for this already-admitted control. It may be the
            // last message from an unreachable Watch, so its known owner is enough.
            if (op == "lost") {
                if (owner == pending) {
                    // An automatic reopen still relies on this exact control before
                    // service admission binds its new media ID in admitting().
                    val ownsCall = ownerCall == app.live.callIdentity() ||
                        (app.live.active && app.live.automaticCall && app.live.callNode() == node)
                    owner = null
                    ownerCall = null
                    if (ownsCall && app.live.active && app.live.state.value.origin == VoiceOrigin.WATCH) {
                        val kind = if (app.live.automaticCall) "resume_refused" else "failure"
                        app.live.endFailure("Watch can no longer open this call; what was owed is saved", LiveFailureStage.WATCH_CONTROL_LOST, kind = kind)
                    }
                    if (ownsCall || !app.live.active) app.live.watchOutputLost(node)
                }
                return@launch
            }
            // Terminal intent overtakes capability lookup, but only cancels this node's pending
            // starts; it cannot open media, change settings or end another active owner here.
            if(op=="end" && pending in pendingStarts && retired.size<1024)retired+=pending
            if(op=="mode" && j.opt("enabled")==false){
                for(request in pendingStarts.keys)if(request.first==node && retired.size<1024)retired+=request
            }
            // The admitted owner or pending Start's capability result authenticates the exact node.
            // Deliver selection evidence in arrival order, before independent lookups can reorder it.
            if (selection != null) {
                if (owner == pending && ownerCall == app.live.callIdentity() && app.live.active) {
                    app.live.watchSelectionChanged(selection)
                    if (op == "start") sendState(probe)
                    return@launch
                }
                if (op == WatchLiveSelection.UPDATE) {
                    pendingStarts[pending]?.update(selection)
                    return@launch
                }
            }
            if(op=="start"){
                if(pendingStartCount>=1024){refuseStart("pending_history_full","Pending control history full; use a new Talk press");return@launch}
                val previous = pendingStarts.getOrPut(pending) { PendingStart(selection) }
                // Competing Starts for one control must agree on the captured selection.
                // Otherwise capability completion order could choose the destination.
                if (malformedSelection || previous.selection != selection) previous.conflict = true
                previous.waiters++
                pendingStartCount++
            }
            try {
            val capable=try{Wearable.getCapabilityClient(app).getCapability(WatchLinkPaths.CAPABILITY_WATCH,CapabilityClient.FILTER_REACHABLE).await().nodes.any{it.id==node}}
                catch(cancelled:CancellationException){releaseUnadmitted();throw cancelled}
                catch(error:Exception){Log.w(TAG,"Watch capability lookup failed cause=${error.javaClass.simpleName}");false}
            if(!capable){if(op=="start")refuseStart("watch_not_reachable");return@launch}
            if (op == "start" && malformedSelection) {
                refuseStart("malformed_selection", if (owner != pending) "Invalid Watch selection; use a new Talk press" else null)
                return@launch
            }
            if(op=="start" && (wakeWiring==null || wakeScope==null || app.existingWiring()!==wakeWiring || app.bodyScope()!=wakeScope || app.settings.watchSettings().revision!=wakeRevision || (app.live.startAuthority()!=startAuthority && !(owner==(node to id) && ownerCall==app.live.callIdentity() && app.live.active)))){
                refuseStart("start_authority_changed","Live settings, account or control changed; use a new Talk press or wake phrase");return@launch
            }
            if(op=="mode" || op=="idle") {
                val latest=app.settings.watchSettings()
                // An old Watch form is not authority to overwrite a newer Phone-owned snapshot.
                if(!(op=="mode" && j.opt("enabled")==false) && (j.opt("revision") as? Number)?.toLong()!=latest.revision){publish(latest);return@launch}
                val requested=if(op=="mode") {
                    val enabled=j.opt("enabled") as? Boolean?:return@launch
                    latest.copy(watchLiveEnabled=enabled)
                } else {
                    val seconds=(j.opt("seconds") as? Int)?.takeIf{it in 1..60}?:return@launch
                    latest.copy(liveIdleSeconds=seconds)
                }
                val saved=app.settings.saveWatchSettings(requested)
                app.sharedVoiceSettings.value=saved;app.live.settingsChanged();publish(saved);return@launch
            }
            val owns=owner==(node to id) && ownerCall==app.live.callIdentity()
            // The owning control's OFF is also the mode change. A separate settings message may never arrive.
            if(op=="end"&&j.opt("off")==true&&!j.has("hangup")) {
                if(owner==pending){
                    val latest=app.settings.watchSettings()
                    val saved=if(app.settings.effectiveWatchSettings().watchLiveEnabled)app.settings.saveWatchSettings(latest.copy(watchLiveEnabled=false)) else null
                    app.live.watchLiveOff(node,owns)
                    if(owns)sendState(probe)
                    owner=null;ownerCall=null
                    if(saved!=null){app.sharedVoiceSettings.value=saved;app.live.settingsChanged();publish(saved)}
                    if(owns)return@launch
                }
                inactive(node,id,probe,"Previous Phone Live call ended")
                return@launch
            }
            // An unmarked revoking End takes back this device's work authority.
            if(op=="end"&&j.opt("hangup")!=true&&owner==pending)app.live.watchRevoked(node)
            if(op=="end"&&j.opt("navigated")==true&&owner==pending)app.live.watchNavigated(node)
            if(op=="status") {
                // Work still owed to this control keeps it through any other call: only a control nothing is owed to is retired.
                if(owns||(owner==(node to id)&&app.live.owesTo(VoiceOrigin.WATCH,node))) sendState(probe) else inactive(node,id,probe,"Previous Phone Live call ended; Talk starts a new call")
                return@launch
            }
            if(op=="start") {
                if(owns && app.live.active){
                    selection?.let(app.live::watchSelectionChanged)
                    sendState(probe);return@launch
                }
                if(pending in retired || retired.size>=1024){refuseStart("retired_or_history_full","Previous control was closed or the control history is full; use a new Talk press or Phone Talk");return@launch}
                retired+=pending // before any foreground/media admission; duplicate start never creates a second session.
                if (pendingStarts[pending]?.conflict == true) {
                    refuseStart("selection_changed", "Watch selection changed during verification; use a new Talk press")
                    return@launch
                }
                if(app.live.active&&!app.live.listenOnly){refuseStart("busy","Phone audio is busy");return@launch} // a late reply playing with no microphone gives way
                if(!app.settings.effectiveWatchSettings().watchLiveEnabled){refuseStart("live_off","Watch Live is off on Phone");return@launch}
                if (app.headset.route() is VoiceRoute.Blocked) {
                    refuseStart("output_missing", HeadsetText.LIVE_MISSING)
                    return@launch
                }
                val recognized=j.opt("recognized") as? String
                if(recognized!=null && recognized.length>6000){refuseStart("request_too_long","Wake request is too long; open Live and restate it");return@launch}
                val sentRevision=j.opt("wake_revision")
                if(wakeControl && j.has("wake_revision") && ((sentRevision !is Long && sentRevision !is Int) || (sentRevision as Number).toLong()!=wakeRevision)){
                    refuseStart("wake_revision","Wake settings changed; say a new wake phrase");return@launch
                }
                owner=node to id;ownerDirect=j.opt(com.rumi.hermesvoice.core.live.WatchDirectLive.START)==true
                app.live.start(VoiceOrigin.WATCH,node,recognized,wakeTurn=wakeControl,wakeClaimId=wakeClaim,wakeSettingsRevision=wakeRevision,
                    watchSelection=selection,watchControlId=id)
                ownerCall=if(app.live.active) app.live.callIdentity() else null
                Log.i(TAG,"start replying active=${app.live.active}")
                sendState(probe);return@launch
            }
            if(owns) {
                if(op=="end") { if(j.opt("hangup")==true) app.live.end("Ended from Watch; Hermes work continues",kind="hangup") else app.live.end("Ended from Watch; Hermes work continues",originOnly=true) }
                if(op=="mute") (j.opt("muted") as? Boolean)?.let{app.live.setMuted(it)}
                sendState(probe)
            } else inactive(node,id,probe,"Previous Phone Live call ended")
            } finally {
                if (op == "start") {
                    pendingStartCount--
                    val previous = checkNotNull(pendingStarts[pending])
                    if (--previous.waiters == 0) pendingStarts.remove(pending)
                }
            }
        }
        if (pendingWake != null) processing.invokeOnCompletion {
            synchronized(pendingWakeLock) { pendingWakes.remove(pendingWake) }
        }
    }
    private suspend fun publish(settings:com.rumi.hermesvoice.core.settings.WatchSettings) {
        try{WatchSettingsSync.publish(app,settings)}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){}
    }
    private fun envelope(id:String,probe:String)=JSONObject().put("v",1).put("id",id).put("epoch",processEpoch).put("seq",++sequence)
        .put("probe",probe).put("media",ownerCall.orEmpty()).put("phone_audio",false).put("watch_audio",true)
    private fun inactive(node:String,id:String,probe:String,status:String) {
        if(retired.size<1024) retired+=(node to id) // an End/status that overtakes an old Start is a tombstone, not permission to reopen it.
        send(node,envelope(id,probe).put("active",false).put("muted",false).put("status",status))
    }
    private fun sendState(probe:String="") {
        val(node,id)=owner?:return
        val s=app.live.state.value
        val owns=ownerCall==app.live.callIdentity()
        // "listening": the Phone-confirmed moment Watch speech can reach the provider (an older Watch ignores the field).
        send(node,envelope(id,probe).put("active",s.active&&owns).put("muted",s.muted).put("end_reason",s.endReason).put("owes",app.live.owesTo(VoiceOrigin.WATCH,node)).put("listening",owns&&s.listening)
            .apply { if (owns && s.active) s.billingNotice?.let { put("billing_notice", it) } }
            .put("status",if(!s.active||owns)(s.status+if(s.inputNotice.isNotBlank())" · "+s.inputNotice else "").take(300) else "Previous Watch-controlled Live ended"))
    }
    private fun send(node:String,json:JSONObject) {
        val bytes=json.toString().toByteArray(Charsets.UTF_8)
        app.mainScope.launch {
            try{Wearable.getMessageClient(app).sendMessage(node,WatchLinkPaths.LIVE_STATUS,bytes).await()}
            catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){Log.w(TAG,"Watch Live state send unconfirmed cause=${error.javaClass.simpleName}")}
        }
    }
    companion object { private const val TAG="HermesVoiceLiveControl";const val COMMAND=WatchLinkPaths.LIVE_CONTROL;const val STATE=WatchLinkPaths.LIVE_STATUS }
}
