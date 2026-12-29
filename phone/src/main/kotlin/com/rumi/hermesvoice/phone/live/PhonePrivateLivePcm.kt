package com.rumi.hermesvoice.phone.live

import android.content.*
import android.media.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.rumi.hermesvoice.core.live.LivePcmFrame
import com.rumi.hermesvoice.core.live.LiveRouteRecovery
import com.rumi.hermesvoice.phone.PhoneApp

internal interface LivePcmOutput:AutoCloseable { fun write(frame:LivePcmFrame):Boolean }

/** Streaming decoded Live audio, never STT/TTS or Phone capture. Own zero-level route probing and no public fallback.
 * [callFocus]: the call's focus as its route ([LiveAudioRoute]) holds it. With it this output requests and abandons no focus of its own (a
 * second focus client of the same app takes the route's focus away) and plays only while that owner still holds it. It is separate from
 * [ownsAudioLease], the app's reply-audio gate. Without it (an output with no call focus owner, the Watch relay's) it requests and gives back
 * its own focus, as before. [trace]: the call's content-free audio attribution, if any. */
internal class PhonePrivateLivePcm(private val app:PhoneApp,private val deviceId:Int,private val current:()->Boolean,
    private val lost:()->Unit,private val ownsAudioLease:Boolean=false,private val selectedPolicy:(()->Boolean)?=null,
    private val callFocus:LiveFocusHold?=null,private val trace:LiveAudioTrace?=null,private val failure:PhoneMediaFailure?=null):LivePcmOutput {
    private val audio=app.getSystemService(AudioManager::class.java)
    private val handler=Handler(Looper.getMainLooper())
    private var track:AudioTrack?=null;private var format:Pair<Int,Int>?=null
    private var focus:AudioFocusRequest?=null;private var lease:AutoCloseable?=null
    private var ownPaused=false
    private var noisyDeadline: Long? = null
    private val noisyCheck = Runnable { synchronized(this) { finishNoisyHold() } }
    private var closed=false;private var probes=0;private var confirmed=false;private var shared=false;private var paused=false
    private val routing=AudioRouting.OnRoutingChangedListener{ synchronized(this){val actual=track?.routedDevice?.id;if((actual!=null&&actual!=deviceId)||(confirmed&&actual==null))refuse(LiveAudioTrace.Signal.OUTPUT_ROUTING)} }
    private val devices=object:AudioDeviceCallback(){override fun onAudioDevicesRemoved(removed:Array<out AudioDeviceInfo>){if(removed.any{it.id==deviceId})synchronized(this@PhonePrivateLivePcm){refuse(LiveAudioTrace.Signal.OUTPUT_DEVICE_REMOVED)}}}
    private val noisy=object:BroadcastReceiver(){override fun onReceive(c:Context?,i:Intent?){
        // The Phone call's route owner checks its binding. AudioTrack readback still gates every audible write.
        if(callFocus==null)synchronized(this@PhonePrivateLivePcm){holdNoisy()}
    }}
    init {
        try {
            audio.registerAudioDeviceCallback(devices,handler)
            ContextCompat.registerReceiver(app,noisy,IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch(error:Exception){
            failure?.report(PhoneMediaFailure.Reason.OUTPUT_REFUSED)
            runCatching{audio.unregisterAudioDeviceCallback(devices)};runCatching{app.unregisterReceiver(noisy)}
            throw error
        }
    }
    private fun selected() = selectedPolicy?.invoke() ?: (app.headset.route().privateEndpoint?.id == deviceId)
    private fun allowed()=!closed&&!ownPaused&&noisyDeadline==null&&current()&&(callFocus?.held()!=false)&&selected()
    /** A write racing a temporary pause is discarded while its output is still authorized. */
    private fun pausedFrame():Boolean {
        if(closed||(!ownPaused&&noisyDeadline==null&&callFocus?.paused()!=true)||!current()||!selected())return false
        return noisyDeadline!=null||quietTrack()
    }
    /** A frame that was not allowed is discarded, not refused, while the output is paused, and also when the pause ended between the two
     *  reads: a gain publishes held before it clears paused, so the output is then allowed again. */
    private fun withheld()=pausedFrame()||allowed()
    private fun quietTrack(): Boolean = try {
        track?.let {
            it.setVolume(0f)
            it.pause()
            it.flush()
        }
        paused = true
        true
    } catch (_: Exception) { false }

    private fun holdNoisy() {
        if (closed) return
        val now = SystemClock.uptimeMillis()
        // The broadcast names no device. Repeats move the check within the original deadline.
        val deadline = noisyDeadline ?: (now + LiveRouteRecovery.RECOVERY_MS)
        if (now >= deadline || (noisyDeadline == null && track != null && !quietTrack())) {
            refuse(LiveAudioTrace.Signal.OUTPUT_NOISY)
            return
        }
        noisyDeadline = deadline
        handler.removeCallbacks(noisyCheck)
        handler.postAtTime(noisyCheck, minOf(now + LiveRouteRecovery.CONVERGENCE_WAIT_MS, deadline))
    }

    private fun finishNoisyHold() {
        val deadline = noisyDeadline ?: return
        if (closed) return
        val canResume = runCatching {
            SystemClock.uptimeMillis() < deadline && current() && selected() &&
                audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.id == deviceId } &&
                (!confirmed || track?.routedDevice?.id == deviceId)
        }.getOrDefault(false)
        // The first authorized frame restarts this track and checks its route before unmuting.
        if (canResume) noisyDeadline = null else refuse(LiveAudioTrace.Signal.OUTPUT_NOISY)
    }
    @Synchronized override fun write(frame:LivePcmFrame):Boolean {
        if(!frame.valid()||(format!=null&&format!=(frame.sampleRate to frame.channels)))return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
        if(!allowed())return withheld()||refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
        try {
            var t=track
            if(t==null){
                val target=audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull{it.id==deviceId}?:return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
                if(!ownsAudioLease)lease=app.liveAudioGate.live()?:return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
                val attrs=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                if(callFocus!=null){
                    // allowed() just found the route still holding this call's focus: play under it, no request of our own.
                    shared=true;trace?.step(LiveAudioTrace.Step.OUTPUT_SHARED_FOCUS)
                }else{
                    val f=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener({synchronized(this){ownFocusChanged(it)}},handler).build()
                    if(audio.requestAudioFocus(f)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED){trace?.step(LiveAudioTrace.Step.OUTPUT_OWN_FOCUS_REFUSED);return fail()}
                    focus=f;trace?.step(LiveAudioTrace.Step.OUTPUT_OWN_FOCUS_GRANTED)
                }
                val mask=if(frame.channels==1)AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minimum=AudioTrack.getMinBufferSize(frame.sampleRate,mask,AudioFormat.ENCODING_PCM_16BIT)
                if(minimum<=0)return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
                t=AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(frame.sampleRate).setChannelMask(mask).build()).setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minimum,frame.sampleRate*frame.channels*2/10)).build()
                track=t;format=frame.sampleRate to frame.channels
                t.setVolume(0f) // before play, preference, or ANY PCM write
                if(!t.setPreferredDevice(target))return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
                t.addOnRoutingChangedListener(routing,handler);t.play()
            }
            if(format!=(frame.sampleRate to frame.channels))return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
            if(!allowed())return withheld()||refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
            if(t.routedDevice?.id!=deviceId){
                t.setVolume(0f)
                if(++probes>25)return refuse(LiveAudioTrace.Signal.OUTPUT_PROBE_LIMIT)
                val silence=ByteArray(frame.pcm.size)
                if(t.write(silence,0,silence.size,AudioTrack.WRITE_NON_BLOCKING)!=silence.size)return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
                return true // zero-only route probe, NOT playback confirmation
            }
            if(!allowed())return withheld()||refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
            if (paused) {
                t.play()
                paused = false
                if (callFocus == null && t.routedDevice?.id != deviceId) return refuse(LiveAudioTrace.Signal.OUTPUT_ROUTING)
            }
            confirmed=true;t.setVolume(1f)
            if(t.write(frame.pcm,0,frame.pcm.size,AudioTrack.WRITE_NON_BLOCKING)!=frame.pcm.size)return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
            return true
        }catch(_:Exception){return refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)}
    }
    /** The relay's own focus follows the same temporary-pause contract; a closed output never revives. */
    private fun ownFocusChanged(change:Int){
        if(change==AudioManager.AUDIOFOCUS_LOSS){refuse(LiveAudioTrace.Signal.OUTPUT_FOCUS,change);return}
        trace?.signal(LiveAudioTrace.Signal.OUTPUT_FOCUS,change,active=!closed,loss=false)
        if(closed)return
        try{when(change){
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK->{
                ownPaused=true
                if(!pausedFrame())refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
            }
            AudioManager.AUDIOFOCUS_GAIN->if(ownPaused){
                if(!current()||!selected()||
                    (confirmed&&track?.routedDevice?.id!=deviceId))refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)
                else ownPaused=false // first subsequent frame revalidates and resumes this same track
            }
        }}catch(_:Exception){refuse(LiveAudioTrace.Signal.OUTPUT_REFUSED)}
    }
    /** A loss or refusal of this output: attributed (acted on while open, else stale), then the unchanged fail-closed teardown. */
    private fun refuse(signal:LiveAudioTrace.Signal,code:Int?=null):Boolean{
        if(!closed)failure?.report(when(signal){
            LiveAudioTrace.Signal.OUTPUT_ROUTING -> PhoneMediaFailure.Reason.OUTPUT_ROUTING
            LiveAudioTrace.Signal.OUTPUT_DEVICE_REMOVED -> PhoneMediaFailure.Reason.OUTPUT_DEVICE_REMOVED
            LiveAudioTrace.Signal.OUTPUT_NOISY -> PhoneMediaFailure.Reason.OUTPUT_NOISY
            LiveAudioTrace.Signal.OUTPUT_PROBE_LIMIT -> PhoneMediaFailure.Reason.OUTPUT_PROBE_LIMIT
            else -> PhoneMediaFailure.Reason.OUTPUT_REFUSED
        })
        trace?.signal(signal,code,active=!closed);return fail()
    }
    private fun fail():Boolean {if(closed)return false;close();handler.post{lost()};return false}
    @Synchronized override fun close(){
        if(closed)return;closed=true
        handler.removeCallbacks(noisyCheck)
        noisyDeadline = null
        val t=track;track=null
        runCatching{t?.setVolume(0f)}
        LiveStartTiming.after("pcm_volume_zeroed")
        runCatching{t?.pause()}
        LiveStartTiming.after("pcm_paused")
        runCatching{t?.flush()}
        LiveStartTiming.after("pcm_flushed")
        runCatching{t?.stop()}
        LiveStartTiming.after("pcm_stopped")
        runCatching{t?.removeOnRoutingChangedListener(routing)}
        LiveStartTiming.after("pcm_routing_listener_removed")
        runCatching{t?.release()}
        LiveStartTiming.after("pcm_track_released")
        runCatching{audio.unregisterAudioDeviceCallback(devices)};runCatching{app.unregisterReceiver(noisy)}
        LiveStartTiming.after("pcm_callbacks_unregistered")
        // Only a focus this output requested itself is given back, once; a shared call focus stays with its route.
        val owned=focus;focus=null
        if(owned!=null){audio.abandonAudioFocusRequest(owned);trace?.step(LiveAudioTrace.Step.OUTPUT_OWN_FOCUS_ABANDONED)}
        else if(shared)trace?.step(LiveAudioTrace.Step.OUTPUT_RELEASED_SHARED_FOCUS)
        lease?.close();lease=null
    }
}
