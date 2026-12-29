package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.diag.LiveBound
import com.rumi.hermesvoice.core.diag.liveWait
import com.rumi.hermesvoice.core.diag.DiagClassify
import com.rumi.hermesvoice.core.live.LiveLifetime
import android.util.Log
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.diag.DiagTrace
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.WatchDirectLive
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import com.rumi.hermesvoice.core.net.LiveAuthFallback
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.SessionReplyInput
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.tasks.await
import com.rumi.hermesvoice.core.live.LiveStartupContext
import org.json.JSONArray
import org.json.JSONObject

/** A Watch-origin media whose audio route the Watch has confirmed (the controller's Watch route reads it). */
internal interface WatchMediaRoute {
    val routeReady: Boolean
    fun wakePending(pending: Boolean) {}
}

/** B (Watch-direct experiment): ordinary Watch-origin Live whose media the Watch owns: its microphone, speaker, WebRTC peer and provider data
 *  channel, on the Watch's own OS default network. The Phone owns only the authenticated session request made with the Watch's offer, the
 *  startup context, settings and every policy decision: no Phone peer, microphone, PCM stream or speaker. Offer, answer and events cross the
 *  exact paired control (node, control, media, process epoch, next sequence) and are never logged. */
internal class WatchDirectLiveTransport(
    private val app:PhoneApp,private val dashboard:HermesDashboardClient,
    val node:String,val id:String,val media:String,val epoch:String,
    private val transmit:(ByteArray)->Task<Int>,
):LiveTransport,WatchMediaRoute {
    @Volatile private var closed=false
    @Volatile private var accepting=true
    private val scope=app.bodyScope()
    private fun current()=accepting&&!closed&&scope!=null&&app.live.active&&app.live.callIdentity()==media&&app.liveBodyScope()==scope&&app.existingWiring()?.dashboard===dashboard
    private var inputSequence=0L;private var outputSequence=0L
    private var offerConsumed=false;private var opened=false
    @Volatile private var inputMuted=false
    private val listenOnly=app.live.listenOnly
    private val automatic=app.live.automaticCall
    private var setup = DiagTrace(DiagStage.LIVE_RELAY)
    private var micDropped=false
    @Volatile private var outputEnabled=false
    private val ready=CompletableDeferred<Unit>()
    /** The Watch opened its own audio route before its offer; the Watch checks that route again before it enables any output. */
    @Volatile override var routeReady=false;private set
    private var prepareStartup: (suspend () -> Pair<JSONArray, LiveStartupContext?>?)? = null
    private var events:((String)->Unit)?=null
    val evidence = WatchDirectCallEvidence()
    private var activity:((Boolean)->Unit)?=null
    private var microphone:((Boolean)->Unit)?=null
    private var session:Job?=null;private var heartbeat:Job?=null;private var deadline:Job?=null
    private enum class SetupProgress {
        OPEN, STARTUP, SESSION_REQUEST, ANSWER_ENQUEUE, ANSWER_QUEUED, ANSWER_SENDING, ANSWER_SENT, CONNECTED
    }
    private var setupProgress = SetupProgress.OPEN
    /** One ordered bound for controls and provider commands (true: a provider command). Provider commands may hold at most
     *  [PROVIDER_SLOTS] of it (about the relay data channel's 64 KiB of append packets), so Stop, Mute and the lease always have room. */
    private data class Command(val op:String?,val body:String="",val provider:Boolean=false,val permit:SessionReplyInput.AudioPermit?=null,
                               val beforeSend: (() -> Unit)? = null, val denied: (() -> Unit)? = null,
                               val afterSend: (() -> Unit)? = null)
    private val queue=Channel<Command>(128)
    private val providerQueued=java.util.concurrent.atomic.AtomicInteger()
    /** When the exact owner Watch was last heard (its own direct media pings, as the relay's PCM stream shows the relay is alive). */
    @Volatile private var lastWatch=0L
    /** Serialize only at the actual handoff. A denied UNSENT reply consumes no sequence;
     * controls can pass a pending typed-admission hold without a receiver sequence gap. */
    private suspend fun dispatch(c:Command):Boolean {
        var task:Task<Int>?=null
        val handoff={
            val next=outputSequence+1
            val bytes=WatchLiveWire.packet(id,media,epoch,next,c.op!!,c.body)
            if(c.op=="answer")setupProgress=SetupProgress.ANSWER_SENDING
            c.beforeSend?.invoke()
            task=transmit(bytes);outputSequence=next
        }
        val decision=if(c.permit!=null) {
            if(!current())SessionReplyInput.Dispatch.DENIED else app.replyInput.dispatch(c.permit,handoff)
        }else{handoff();SessionReplyInput.Dispatch.READY}
        if(decision==SessionReplyInput.Dispatch.HOLD)return false
        if (decision == SessionReplyInput.Dispatch.DENIED) c.denied?.invoke()
        if(c.provider)providerQueued.decrementAndGet()
        task?.await() // permission's monitor never spans this suspension or a network wait
        if(decision==SessionReplyInput.Dispatch.READY)c.afterSend?.invoke()
        if(c.op=="answer"&&setupProgress==SetupProgress.ANSWER_SENDING){
            setupProgress=SetupProgress.ANSWER_SENT
            Log.i(PHONE_LIVE_DIAGNOSTICS_TAG,"direct_setup_progress=${setupProgress.name}")
        }
        return true
    }
    private val sender=app.mainScope.launch{
        val held=ArrayDeque<Command>()
        try{for(c in queue){
            repeat(held.size){val waiting=held.removeFirst();if(!dispatch(waiting))held.addLast(waiting)}
            if(c.op!=null&&!dispatch(c))held.addLast(c)
        }}
        catch(c:CancellationException){throw c}catch(error:Exception){fail("Watch control transport unavailable",LiveFailureStage.WATCH_CONTROL_TRANSPORT,error=error)}
    }
    /** The sequence advances only at actual dispatch. [backpressure] (a provider command): refused alone when its share is full (the caller
     *  offers it again, as with the relay's data channel); a control that finds the queue full ends the call. */
    @Synchronized private fun command(op:String,body:String="",backpressure:Boolean=false,permit:SessionReplyInput.AudioPermit?=null,
                                           beforeSend: (() -> Unit)? = null, denied: (() -> Unit)? = null,
                                           afterSend: (() -> Unit)? = null):Boolean {
        if(closed)return false
        if(backpressure&&providerQueued.get()>=PROVIDER_SLOTS)return false
        if(runCatching{WatchLiveWire.packet(id,media,epoch,1,op,body)}.isFailure)return false
        if(backpressure)providerQueued.incrementAndGet()
        if(op=="answer")setupProgress=SetupProgress.ANSWER_QUEUED
        if(queue.trySend(Command(op,body,backpressure,permit,beforeSend,denied,afterSend)).isSuccess)return true
        if(op=="answer")setupProgress=SetupProgress.ANSWER_ENQUEUE
        if(backpressure){providerQueued.decrementAndGet();return false}
        fail("Watch control queue full",LiveFailureStage.WATCH_CONTROL_QUEUE);return false
    }
    private companion object { const val PROVIDER_SLOTS=96 }
    @Volatile override var dialect = LiveDialect.PUBLIC
        private set
    @Volatile override var authFallback: LiveAuthFallback? = null
        private set

    override suspend fun connect(history: JSONArray, event: (String) -> Unit) = connect(history, null, event)
    override suspend fun connect(history: JSONArray, startupContext: LiveStartupContext?, event: (String) -> Unit) =
        connectAtOffer({ history to startupContext }, event)

    /** The admitted controller supplies this call's final startup input once, on Main for the consumed offer. */
    suspend fun connectAtOffer(startup: suspend () -> Pair<JSONArray, LiveStartupContext?>?, event: (String) -> Unit) {
        setup = currentCoroutineContext()[DiagTrace] ?: setup
        check(current());prepareStartup=startup;events=event;opened=true;lastWatch=app.live.clockNow()
        check(command("open", JSONObject().put(WatchDirectLive.OPEN, true)
            .put(WatchDirectLive.NORMALIZED_TRANSCRIPTS, true).put(WatchDirectLive.FRAMELESS_TURNS, true).put(WatchDirectLive.FRAMELESS_CONTROL, true).put("muted", inputMuted).put("private", false)
            .put("automatic", automatic).put("listen_only",listenOnly).put("trigger",app.live.trigger).put("automatic_reason",app.live.automaticReason)
            .apply { if (app.live.quietAutomaticReply) put("quiet_failure", true) }.toString()))
        Log.i(PHONE_LIVE_TAG,"media open queued path=direct")
        heartbeat=app.mainScope.launch{while(!closed){delay(1000);if(!current()){fail("Watch Live account or media scope ended",LiveFailureStage.WATCH_SCOPE,observed=false);break};privateChanged()
            if(app.live.clockNow()-lastWatch>=5000){fail(if(app.live.state.value.started)"Watch stopped answering; direct Live stopped without Phone audio fallback" else setupTimeoutText(DiagStage.LIVE_RELAY),
                LiveFailureStage.WATCH_HEARTBEAT,error=java.util.concurrent.TimeoutException(),bound=LiveBound.HEARTBEAT);break};command("ping");app.liveWatch.repeatState()}}
        deadline=app.mainScope.launch{delay(LiveLifetime.CONNECT_MS);if(!ready.isCompleted)
            fail(setupTimeoutText(setup.stage), LiveFailureStage.WATCH_SETUP, setup.stage,
                java.util.concurrent.TimeoutException(), bound=LiveBound.DIRECT_CONNECT)}
        liveWait(LiveBound.DIRECT_CONNECT,LiveLifetime.CONNECT_MS){ready.await()}
    }
    private val privatePolicy=object {
        val enabledAtOpen=app.headset.enabled
        var changed=false
        var appearanceLogged=false
    }
    fun privateChanged(){
        if(closed)return
        if(app.headset.enabled!=privatePolicy.enabledAtOpen)privatePolicy.changed=true
        if(!opened||app.headset.route().privateEndpoint==null)return
        if(privatePolicy.changed){
            fail("Phone private output selected during a direct Watch call; Live stopped without Watch speaker or Phone audio fallback. Start a new Talk",LiveFailureStage.ROUTE_POLICY_CHANGED)
        }else if(!privatePolicy.appearanceLogged){
            privatePolicy.appearanceLogged=true
            Log.i(PHONE_LIVE_TAG,"direct call kept its Watch output")
        }
    }
    fun receive(source:String,p:WatchLiveWire.Packet){
        if(closed||source!=node||p.id!=id||p.media!=media||p.epoch!=epoch||p.seq<=inputSequence)return
        if(p.seq!=inputSequence+1){fail("Watch media sequence lost; no automatic reconnect",LiveFailureStage.WATCH_SEQUENCE);return}
        inputSequence=p.seq;lastWatch=app.live.clockNow()
        if(p.op=="event"){
            // The provider's events come from the Watch's own data channel. After the end only its close receipt still finalizes the call.
            if(current())events?.invoke(p.body)
            else if(runCatching{JSONObject(p.body).optString("type")}.getOrNull()=="session.closed")events?.invoke(p.body)
            return
        }
        if(!current())return
        when(p.op){
            "offer"->{
                if(offerConsumed)return
                offerConsumed=true
                if(!WatchDirectLive.offer(p.body)){fail("Watch media version unavailable; update the paired apps, no Phone audio fallback",LiveFailureStage.WATCH_SETUP);return}
                val startup=prepareStartup?:return fail("Watch media arrived outside admission",LiveFailureStage.WATCH_SETUP)
                prepareStartup=null
                val trace=setup
                trace.stage=DiagStage.LIVE_MEDIA
                session=app.mainScope.launch(trace){
                    try{
                        if(!current())return@launch
                        ensureActive()
                        setupProgress=SetupProgress.STARTUP
                        val (history, context) = startup() ?: return@launch
                        ensureActive()
                        if(!current())return@launch
                        routeReady=true
                        setupProgress=SetupProgress.SESSION_REQUEST
                        Log.i(PHONE_LIVE_TAG,"media session request path=direct")
                        val answer=dashboard.createLiveSession(p.body, history, startupCurrent = ::current,
                            phoneOrigin = false, startupContext = context) // ONCE with the Watch's own offer; never retried after uncertainty.
                        dialect = answer.dialect
                        authFallback = answer.authFallback
                        trace.stage=DiagStage.LIVE_ANSWER
                        if(!current())return@launch
                        setupProgress=SetupProgress.ANSWER_ENQUEUE
                        check(command("answer",answer.sdp))
                        Log.i(PHONE_LIVE_TAG,"media answer queued path=direct")
                    }catch(refused:LiveStartupRefused){fail(refused.message.orEmpty(),LiveFailureStage.WATCH_SETUP,DiagStage.LIVE_CATALOG,refused.cause)}
                    catch(timeout:TimeoutCancellationException){fail(setupTimeoutText(trace.stage),LiveFailureStage.WATCH_SETUP,trace.stage,timeout,bound=trace.expired)}
                    catch(c:CancellationException){throw c}
                    catch(error:Exception){fail(setupFailureText(trace.stage,DiagClassify.of(error)),LiveFailureStage.WATCH_SETUP,trace.stage,error)}
                }
            }
            "connected"->{setupProgress=SetupProgress.CONNECTED;Log.i(PHONE_LIVE_TAG,"media connected path=direct");deadline?.cancel();ready.complete(Unit)}
            "activity" -> {
                evidence.activity(p.body)
                activity?.invoke(p.body == "input")
            }
            "microphone"->microphone?.invoke(p.body=="true")
            "focus"->if(p.body=="paused"||p.body=="resumed")app.live.watchFocusPaused(media,p.body=="paused") // R146 F10
            "listen_only"->app.live.watchListenOnly(media)
            "input_route"->app.live.inputPending(p.body.take(200))
            "suspend"->app.live.end("Watch Live idle; replies from its conversations can still resume Live",kind="idle")
            "end","refused"->fail(p.body.take(300).ifBlank{"Watch Live stopped"},if(p.op=="refused")LiveFailureStage.WATCH_REFUSED else LiveFailureStage.WATCH_END,observed=p.op=="refused",watch=p.refusal)
        }
    }
    /** As the relay: a setup failure (before the Watch connected) is observed once, type-only, before `ready` can resume connect inline. */
    private fun fail(message:String,substage:LiveFailureStage,stage:DiagStage=DiagStage.LIVE_RELAY,error:Throwable?=null,observed:Boolean=true,
                     bound:LiveBound=LiveBound.NONE,watch:WatchLiveWire.Refusal?=null){
        if(closed||!accepting)return
        Log.w(PHONE_LIVE_DIAGNOSTICS_TAG,"direct_failure=${substage.name} direct_setup_progress=${setupProgress.name}")
        if(observed&&current()){
            if(!ready.isCompleted || (!app.live.state.value.started && (watch!=null || bound==LiveBound.HEARTBEAT)))
                app.liveSetupFailed(com.rumi.hermesvoice.core.VoiceOrigin.WATCH,watch?.stage?:stage,error,bound=bound,watch=watch)
        }
        ready.completeExceptionally(LiveSetupFailure(message,error,substage))
        if(app.live.active&&app.live.callIdentity()==media)app.live.endFailure(message, substage)
    }
    override fun observeActivity(listener:(Boolean)->Unit){activity=listener}
    override fun observeMicrophone(listener:(Boolean)->Unit){microphone=listener}
    /** The Watch plays the provider's speech on its own admitted route once output is enabled. */
    override fun outputReady()=current()&&outputEnabled&&routeReady
    override fun wakePending(pending: Boolean) { command("wake_pending", pending.toString()) }
    override fun send(json:String)=!closed&&command("send",json,backpressure=true)
    internal fun sendReply(json:String,permit:SessionReplyInput.AudioPermit,
                           beforeSend: (() -> Unit)? = null, denied: (() -> Unit)? = null, afterSend: (() -> Unit)? = null) =
        !closed && command("send", json, backpressure = true, permit = permit, beforeSend = beforeSend, denied = denied, afterSend = afterSend)
    internal fun inputModeChanged(){if(!closed)queue.trySend(Command(null))}
    override fun dropMicrophone(){mute(true);micDropped=true;if(opened)command("listen_only")}
    override fun mute(muted:Boolean){if(micDropped&&!muted)return;inputMuted=muted;if(opened)command("mute",muted.toString())}
    override fun output(enabled:Boolean){outputEnabled=enabled;command("output",enabled.toString())}
    override fun silence(){
        accepting=false;prepareStartup=null;outputEnabled=false;heartbeat?.cancel()
        if(!routeReady)session?.cancel() // cancel offer preparation before the dashboard request
        command("silence")
    }
    override fun close(){
        if(closed)return
        command("close");closed=true;accepting=false;routeReady=false;heartbeat?.cancel();deadline?.cancel();session?.cancel()
        Log.i(PHONE_LIVE_DIAGNOSTICS_TAG, evidence.record())
        queue.close();ready.cancel();prepareStartup=null;events=null;activity=null;microphone=null
        app.mainScope.launch{withTimeoutOrNull(3000){sender.join()};sender.cancel()}
    }
}
