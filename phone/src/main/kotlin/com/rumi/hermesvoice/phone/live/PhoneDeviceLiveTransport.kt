package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.diag.DiagStage
import com.rumi.hermesvoice.core.net.HermesDashboardClient
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.phone.PhoneApp
import kotlinx.coroutines.*
import com.rumi.hermesvoice.core.live.LiveStartupContext
import org.json.JSONArray

/** Phone-origin Live uses the same verified external capture as Watch-origin headset input.
 * The ordinary ADM capture factory is never a fallback. */
internal class PhoneDeviceLiveTransport(private val app:PhoneApp,private val dashboard:HermesDashboardClient):LiveTransport {
    private val call=app.live.callIdentity();private val scope=app.bodyScope()
    /** This call's focus as its route holds it: the private output plays under it and never asks for or gives back a focus itself (a second
     *  focus client of this app would take the route's focus away). Taken here, on the main thread, right after the route opened. */
    private val callFocus=app.live.callFocus(call)
    private val failure=PhoneMediaFailure { android.util.Log.w(PHONE_LIVE_DIAGNOSTICS_TAG,it) }
    private val audioTrace=app.live.audioTrace(call)
    @Volatile private var closed=false;private var muted=false;private var output=false
    @Volatile private var interrupted=false
    private var native:LiveTransport?=null;private var capture:LiveCaptureInput?=null;private var pcm:LivePcmOutput?=null
    private var microphone:((Boolean)->Unit)?=null;private var activity:((Boolean)->Unit)?=null
    private var inputName="Phone microphone"
    /** Output only: no capture source is ever made on this connection. */
    private val listenOnly=app.live.listenOnly
    private var micDropped=false
    internal var nativeFactory:(ExternalLiveInput,((LivePcmFrame)->Unit)?)->LiveTransport={source,sink->WebRtcLiveTransport(app,dashboard,source,sink, ::current, phoneOrigin=true)}
    private fun captureChanged(){app.mainScope.launch{if(current()){
        val active=capture?.active()==true
        if(active)app.live.inputPending(inputName+" · OS capture route verified")
        microphone?.invoke(active)
    }}}
    private val privateOutput=app.headset.route().privateEndpoint
    private val privateId=privateOutput?.id
    // Asked on the pinned ADM thread for every 10 ms frame: the exact scope without a per-frame Keystore decrypt (R33).
    private fun current()=!closed&&scope!=null&&app.live.active&&app.live.callIdentity()==call&&app.liveBodyScope()==scope&&app.existingWiring()?.dashboard===dashboard
    private fun policySelected():Boolean {
        val bound=privateOutput?:return false
        if(!app.headset.enabled && !app.settings.voiceOutput.requiresExternal)return false
        if(app.headset.connected(bound))return true
        val selected=app.headset.route().privateEndpoint?:return false
        return bound.address.isNotBlank()&&bound.address==selected.address&&selected.id==capture?.playbackDeviceId()
    }
    private fun outputCurrent()=current()&&policySelected()
    private fun lose(){if(current()){silence();app.mainScope.launch{if(current()){
        // Keep the existing coarse setup observation alongside the first operand.
        if(!app.live.state.value.started)app.liveSetupFailed(VoiceOrigin.PHONE,DiagStage.LIVE_INPUT,null)
        app.live.endFailure("Live input/output route lost; start a new Talk. No microphone splicing or speaker fallback",LiveFailureStage.ROUTE_OR_FOCUS_LOST)
    }}}}
    private fun decoded(frame:LivePcmFrame){
        if(!output||interrupted||!current())return
        if(callFocus?.paused()==true)return // a frame racing the main-thread pause is not route failure
        if(!outputCurrent()){failure.report(PhoneMediaFailure.Reason.OUTPUT_POLICY);lose();return}
        val player=pcm?:try { PhonePrivateLivePcm(app,capture?.playbackDeviceId()?:privateId?:return,::outputCurrent,::lose,ownsAudioLease=true,selectedPolicy=::policySelected,
            callFocus=callFocus,trace=audioTrace,failure=failure).also{pcm=it} }
        catch(_:Exception){failure.report(PhoneMediaFailure.Reason.OUTPUT_REFUSED);lose();return}
        if(!player.write(frame)&&!interrupted&&callFocus?.paused()!=true)lose()
    }
    override val dialect get() = native?.dialect ?: com.rumi.hermesvoice.core.live.LiveDialect.PUBLIC
    override val authFallback get() = native?.authFallback

    override suspend fun connect(history: JSONArray, event: (String) -> Unit) = connect(history, null, event)

    override suspend fun connect(history: JSONArray, startupContext: LiveStartupContext?, event: (String) -> Unit) {
        check(current())
        check(privateId != null || !app.settings.voiceOutput.requiresExternal)
        if(listenOnly){
            val t=nativeFactory(SilentLiveInput(),if(privateId!=null)::decoded else null);native=t
            t.observeActivity{activity?.invoke(it)};t.mute(true);t.output(output&&!interrupted)
            t.connect(history, startupContext, event)
            return
        }
        val personal=app.headset.route().privateEndpoint
        val preferred=if (personal != null) LiveCaptureInput.headset(app) else null
        // Original Phone input admits every OS-exposed built-in source; LiveCaptureInput pins the actually routed one.
        val selected=preferred?.let{listOf(it)}?:LiveCaptureInput.original(app)?:run {
            failure.report(PhoneMediaFailure.Reason.INPUT_MISSING_PRE)
            error("Original Phone microphone unavailable")
        }
        inputName=if(preferred!=null)"Headset microphone" else if(personal!=null)"Headset input unavailable; original Phone microphone" else "Phone microphone"
        app.live.inputPending(inputName+" · route pending")
        val source=LiveCaptureInput(app,selected,{current()&&(privateId==null||policySelected())},{captureChanged()},::lose,{activity?.invoke(true)},phoneFailure=failure,recoverRouteMismatch=privateId==null&&callFocus!=null&&preferred==null)
        capture=source
        source.mute(muted||interrupted)
        source.preflight()
        check(current())
        app.live.inputPending(inputName+if(muted)" selected · muted" else " · waiting for capture")
        val t=nativeFactory(source,if(privateId!=null)::decoded else null);native=t
        t.observeActivity{activity?.invoke(it)};t.mute(muted||interrupted);t.output(output&&!interrupted)
        t.connect(history, startupContext, event)
    }
    override fun sendResult(json: String): LiveSendResult = if (closed) LiveSendResult.NOT_SENT else native?.sendResult(json) ?: LiveSendResult.NOT_SENT
    override fun send(json:String)=!closed&&native?.send(json)==true // End may still send the owned session.close, never new work
    override fun mute(muted:Boolean){if(micDropped&&!muted)return;this.muted=muted;capture?.mute(muted||interrupted);native?.mute(muted||interrupted)}
    override fun dropMicrophone(){mute(true);micDropped=true;if(capture?.settled()==false)app.live.unsettledPhoneInput(call);microphone?.invoke(false)}
    override fun output(enabled:Boolean){output=enabled;native?.output(enabled&&!interrupted);if(!enabled){pcm?.close();pcm=null}}
    override fun focusPaused(paused:Boolean){
        if(closed||interrupted==paused)return
        interrupted=paused
        capture?.mute(muted||paused||micDropped);native?.mute(muted||paused||micDropped)
        native?.output(output&&!paused)
        if(paused){pcm?.close();pcm=null}
    }
    override fun observeActivity(listener:(Boolean)->Unit){activity=listener}
    override fun observeMicrophone(listener:(Boolean)->Unit){microphone=listener}
    override suspend fun counters():LiveMediaCounters?=native?.counters()
    override fun outputReady()=output&&!interrupted&&callFocus?.held()!=false&&current()&&(privateId==null||policySelected())
    override fun silence(){
        audioTrace?.step(LiveAudioTrace.Step.MEDIA_SILENCED);output=false
        LiveStartTiming.after("transport_silence_attributed")
        capture?.close()
        LiveStartTiming.after("transport_capture_closed")
        if(capture?.settled()==false)app.live.unsettledPhoneInput(call)
        native?.silence()
        LiveStartTiming.after("transport_native_silenced")
        pcm?.close();pcm=null
        LiveStartTiming.after("transport_pcm_closed")
    }
    override fun close(){if(closed)return;closed=true;silence();native?.close();native=null;microphone=null;activity=null}
}
