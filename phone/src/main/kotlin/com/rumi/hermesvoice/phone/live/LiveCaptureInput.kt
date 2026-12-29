package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.diag.LiveBound
import com.rumi.hermesvoice.core.diag.liveWait
import android.Manifest
import android.content.pm.PackageManager
import android.media.*
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.rumi.hermesvoice.core.headset.*
import com.rumi.hermesvoice.core.live.*
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.headsetEndpoint
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import com.rumi.hermesvoice.phone.live.PhoneMediaFailure.Reason
import java.util.concurrent.atomic.AtomicLong

/** App-owned 48 kHz capture feeding the pinned external ADM API. No native ADM Phone-mic fallback.
 * Every byte is checked against AudioRecord's actual SOURCE, including after read.
 * [admitted] is one exact source (a headset or a sole built-in), or every built-in source Android exposes for the original
 * Phone microphone (bottom and back both map to TYPE_BUILTIN_MIC): then the actually routed member is pinned once, before PCM. */
internal class LiveCaptureInput(private val app:PhoneApp,private val admitted:List<AudioEndpoint>,
    private val current:()->Boolean,private val microphone:(Boolean)->Unit,private val lost:()->Unit,private val activity:()->Unit={},
    private val phoneFailure:PhoneMediaFailure?=null,private val recoverRouteMismatch:Boolean=false):ExternalLiveInput {
    constructor(app:PhoneApp,target:AudioEndpoint,current:()->Boolean,microphone:(Boolean)->Unit,lost:()->Unit,activity:()->Unit={}):this(app,listOf(target),current,microphone,lost,activity)
    init{require(admitted.isNotEmpty()&&(admitted.size==1||admitted.all{it.type==AudioDeviceInfo.TYPE_BUILTIN_MIC}))}
    private val linked=HeadsetClassifier.needsCommunicationLink(admitted.first())
    /** The exact source. Never replaced once set: a later unmute must reach this same attachment. */
    @Volatile private var target:AudioEndpoint?=admitted.singleOrNull()
    private val audio=app.getSystemService(AudioManager::class.java)
    private val gate=Any()
    @Volatile private var closed=false
    @Volatile private var muted=false
    @Volatile private var record:AudioRecord?=null
    @Volatile private var verified=false

    @Volatile private var version=0L
    private var lastActivity=0L
    private var nextFrameNs=0L
    private var preparing:Job?=null
    @Volatile private var preparingToken=0L
    private var oldMode:Int?=null;private var oldDevice:AudioDeviceInfo?=null
    @Volatile private var chosen:AudioEndpoint?=null
    @Volatile private var clean=true
    private var unreleased:AudioRecord?=null
    internal fun settled()=clean&&unreleased==null&&record==null
    internal fun playbackDeviceId():Int?=chosen?.id
    internal fun playbackEndpoint():AudioEndpoint?=chosen
    internal fun active()=runCatching{verified&&!muted&&allowed()&&record?.let{same(it.routedDevice)}==true}.getOrDefault(false)
    private fun allowed()=!closed&&current()&&permitted()
    private fun permitted()=ContextCompat.checkSelfPermission(app,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED&&
        (!linked||Build.VERSION.SDK_INT<31||ContextCompat.checkSelfPermission(app,Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED)
    private fun matches(d:AudioDeviceInfo?,e:AudioEndpoint)=d!=null&&d.isSource&&d.id==e.id&&d.type==e.type&&d.address.orEmpty()==e.address
    private fun same(d:AudioDeviceInfo?)=target?.let{matches(d,it)}==true
    private fun connected()=audio.getDevices(AudioManager.GET_DEVICES_INPUTS).any{d->target?.let{matches(d,it)}?:admitted.any{matches(d,it)}}
    /** The admitted built-in the recorder was actually routed to, if exactly one admitted member is it and it is attached exactly once now. */
    private fun routedBuiltIn(routed:AudioDeviceInfo?):AudioEndpoint?{
        if(routed==null||routed.type!=AudioDeviceInfo.TYPE_BUILTIN_MIC)return null
        val member=admitted.filter{matches(routed,it)}.singleOrNull()?:return null
        return member.takeIf{audio.getDevices(AudioManager.GET_DEVICES_INPUTS).count{d->matches(d,member)}==1}
    }
    private suspend fun communication(){
        if(!linked)return
        if(Build.VERSION.SDK_INT<31)throw IllegalStateException("Bluetooth Live input unavailable on this Android version")
        chosen?.let{check(audio.communicationDevice?.id==it.id);return}
        check(ContextCompat.checkSelfPermission(app,Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED){"Bluetooth input permission unavailable"}
        val link=admitted.single()
        val candidates=audio.availableCommunicationDevices.filter{it.isSink&&it.type==link.type}
        val sink=if(link.address.isNotBlank())candidates.singleOrNull{it.address==link.address}
            else candidates.singleOrNull()
        check(sink!=null){"Headset communication input unavailable"}
        synchronized(gate){
            check(allowed())
            val existing=audio.communicationDevice
            check(audio.mode==AudioManager.MODE_NORMAL){"Another communication route is active"}
            if(audio.mode==AudioManager.MODE_NORMAL){oldMode=audio.mode;audio.mode=AudioManager.MODE_IN_COMMUNICATION}
            oldDevice=existing
            check(audio.setCommunicationDevice(sink)){"Communication route request refused"};chosen=AudioEndpoint(sink.id,sink.type,sink.address.orEmpty())
        }
        liveWait(LiveBound.INPUT_COMMUNICATION,1000){while(allowed()&&audio.communicationDevice?.id!=sink.id)delay(20)}
        check(allowed()&&audio.communicationDevice?.id==sink.id)
    }
    // Phone only. Retain the communication lease and exact pin, never the probe recorder.
    @Volatile private var demandDriven=false
    suspend fun preflight() {
        demandDriven=true
        prepare(probe=true)
        check(settled())
    }

    // Only the ADM thread touches partial frames. Never join samples across a mute/reopen.
    private val frame=ByteArray(960)
    private var frameVersion=-1L
    private var filled=0
    private var incomplete=0
    private var routeMismatch:Pair<Long,Reason>?=null
    private val requested=AtomicLong(-1)
    private fun demand(v:Long) {
        val token=preparingToken
        val previous=requested.get()
        if(previous>=token||closed||muted||version!=v||!requested.compareAndSet(previous,token))return
        app.mainScope.launch(Dispatchers.Main) {
            if(closed||muted||version!=v||token!=preparingToken)return@launch
            preparing=coroutineContext.job
            try { prepare() }
            catch(error:Exception) {
                if(error is CancellationException&&error !is TimeoutCancellationException)throw error
                if(!closed&&!muted&&token==preparingToken)lost()
            }
        }
    }

    suspend fun prepare(probe:Boolean=false) {
        if(muted)return
        val generation=version
        try {
            check(allowed())
            communication()
            withContext(Dispatchers.IO){
                val v=generation
                synchronized(gate){
                    check(allowed()&&!muted&&version==v&&clean)
                    if(!connected()){phoneFailure?.report(Reason.INPUT_MISSING_PRE);error("Input unavailable")}
                    if(record!=null)return@withContext
                }
                val min=AudioRecord.getMinBufferSize(48000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);check(min>0)
                // A possibly slow factory never holds the Stop gate. The IO continuation owns an
                // exact late handle until it is installed; cancellation never returns that handle.
                if(ContextCompat.checkSelfPermission(app,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)throw SecurityException("Live input permission revoked")
                val r=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(maxOf(min*2,3840)).build()
                var owned=false
                try{
                    synchronized(gate){check(allowed()&&!muted&&version==v&&record==null);record=r;owned=true}
                    check(r.state==AudioRecord.STATE_INITIALIZED)
                    // A known exact source is requested; several unpinned built-ins get no arbitrary preference: the OS route decides.
                    if(target!=null){
                        val source=audio.getDevices(AudioManager.GET_DEVICES_INPUTS).singleOrNull(::same)
                        if(source==null){phoneFailure?.report(Reason.INPUT_MISSING_PRE);error("Input unavailable")}
                        check(r.setPreferredDevice(source))
                    }
                    synchronized(gate){check(allowed()&&!muted&&version==v&&record===r);r.startRecording();check(r.recordingState==AudioRecord.RECORDSTATE_RECORDING)}
                    try { liveWait(LiveBound.INPUT_ROUTE,600){while(allowed()&&!muted&&version==v&&r.routedDevice==null)delay(20)} }
                    catch(timeout:TimeoutCancellationException){
                        if(!closed&&!muted&&version==v)phoneFailure?.report(Reason.INPUT_MISSING_PRE)
                        throw timeout
                    }
                    synchronized(gate){
                        check(allowed()&&!muted&&version==v&&record===r)
                        val routed=r.routedDevice
                        if(target==null)target=routedBuiltIn(routed) // never re-pin after the probe
                        if(!same(routed)){
                            phoneFailure?.report(if(routed==null)Reason.INPUT_MISSING_PRE else Reason.INPUT_DIFFERENT_PRE)
                            error("Headset input route not confirmed")
                        }
                        if(!probe)verified=true
                    }
                    if(probe)stop(generation) else microphone(true)
                }finally{if(!owned)releaseNative(r)}
            }
        }catch(error:Throwable){
            if(!closed&&!muted&&version==generation&&(error !is CancellationException||error is TimeoutCancellationException))
                phoneFailure?.report(when {
                    error is SecurityException||!permitted()->Reason.PERMISSION
                    !current()->Reason.SCOPE
                    else->Reason.INPUT_OPEN
                })
            stop(generation);throw error
        }
    }
    override fun fill(buffer:ByteBuffer,format:Int,channels:Int,rate:Int):Long {
        // External ADM input has no platform read to pace mute/preparation silence.
        val wait=nextFrameNs-System.nanoTime()
        if(wait>0)java.util.concurrent.locks.LockSupport.parkNanos(minOf(wait,10_000_000L))
        nextFrameNs=maxOf(nextFrameNs+10_000_000L,System.nanoTime())
        val zeros=ByteArray(buffer.capacity())
        fun silence():Long {buffer.clear();buffer.put(zeros);buffer.rewind();return System.nanoTime()}
        val v=version
        fun live()=!closed&&!muted&&version==v
        fun fail(reason:Reason,count:Int?=null):Long {
            if(live()){phoneFailure?.report(reason,count);stop(v);lost()}
            return silence()
        }
        fun different(reason:Reason):Long {
            if(!recoverRouteMismatch)return fail(reason)
            val now=SystemClock.uptimeMillis()
            val mismatch=routeMismatch?: (now to reason).also{routeMismatch=it}
            filled=0;incomplete=0
            return if(now-mismatch.first>=LiveRouteRecovery.RECOVERY_MS)fail(mismatch.second) else silence()
        }
        if(!live())return silence()
        if(format!=AudioFormat.ENCODING_PCM_16BIT||channels!=1||rate!=48000||buffer.capacity()!=960){
            phoneFailure?.format(format,channels,rate,buffer.capacity());lost();silence();return 0
        }
        fun denied()=when {
            !current()->Reason.SCOPE
            !permitted()->Reason.PERMISSION
            else->null
        }
        try {
            denied()?.let{return fail(it)}
            if(!verified){
                if(demandDriven)demand(v)
                return silence()
            }
            val r=record?:return silence()
            if(!live())return silence()
            if(frameVersion!=v){frameVersion=v;filled=0;incomplete=0;routeMismatch=null}
            if(!connected())return fail(Reason.INPUT_MISSING_PRE)
            val before=r.routedDevice?:return fail(Reason.INPUT_MISSING_PRE)
            if(!same(before))return different(Reason.INPUT_DIFFERENT_PRE)
            val mismatch=routeMismatch
            if(mismatch!=null&&SystemClock.uptimeMillis()-mismatch.first>=LiveRouteRecovery.RECOVERY_MS)return fail(mismatch.second)
            val phone=demandDriven
            // After readback returns, discard the recorder backlog before handing any PCM to the ADM.
            val captured=if(mismatch!=null)ByteArray(maxOf(frame.size,r.bufferSizeInFrames*2))else frame
            var n=filled
            while(n<captured.size){
                if(!live())return silence()
                denied()?.let{return fail(it)}
                val count=try { r.read(captured,n,captured.size-n,if(phone)AudioRecord.READ_NON_BLOCKING else AudioRecord.READ_BLOCKING) }
                    catch(_:SecurityException){return fail(Reason.PERMISSION)}
                    catch(_:Exception){return fail(Reason.READ_ERROR)}
                if(count<0)return fail(Reason.READ_ERROR,count)
                if(count>captured.size-n||(!phone&&count==0))return fail(Reason.READ_SHORT,count)
                n+=count
                if(phone)break // only one nonblocking read per demand
            }
            if(!live())return silence()
            denied()?.let{return fail(it)}
            val after=r.routedDevice?:return fail(Reason.INPUT_MISSING_POST)
            if(!same(after))return different(Reason.INPUT_DIFFERENT_POST)
            if(!connected())return fail(Reason.INPUT_MISSING_POST)
            if(mismatch!=null){
                if(n<captured.size)routeMismatch=null
                return silence()
            }
            // Nonblocking AudioRecord can legally return zero or a fragment during startup.
            if(n<captured.size){
                if(++incomplete>=MAX_INCOMPLETE_POLLS)return fail(Reason.READ_SHORT,n)
                filled=n
                return silence()
            }
            filled=0;incomplete=0
        }catch(_:SecurityException){return fail(Reason.PERMISSION)}
        catch(_:Exception){return fail(Reason.INPUT_CHECK)}
        synchronized(gate){
            if(!live())return silence()
            denied()?.let{return fail(it)}
            buffer.clear();buffer.put(frame);buffer.rewind()
            var energy=0L;for(i in 0 until frame.size-1 step 2)energy+=kotlin.math.abs(((frame[i].toInt()and 255)or(frame[i+1].toInt()shl 8)).toShort().toInt())
            val now=android.os.SystemClock.elapsedRealtime()
            if(energy/(frame.size/2)>=120&&now-lastActivity>=250){lastActivity=now;activity()}
        }
        return System.nanoTime()
    }
    override fun mute(muted:Boolean){
        val request=synchronized(gate){if(this.muted==muted)return;this.muted=muted;version++;++preparingToken}
        if(muted)stop()else if(!closed&&!demandDriven)preparing=app.mainScope.launch{try{prepare()}catch(c:CancellationException){throw c}catch(_:Exception){if(request==preparingToken&&!closed&&!this@LiveCaptureInput.muted)lost()}}
    }
    private fun releaseNative(r:AudioRecord){
        runCatching{if(r.recordingState==AudioRecord.RECORDSTATE_RECORDING)r.stop()}
        LiveStartTiming.after("capture_native_stopped")
        if(runCatching{r.release()}.isFailure)synchronized(gate){phoneFailure?.report(Reason.INPUT_RELEASE);clean=false;unreleased=r}
        LiveStartTiming.after("capture_native_released")
    }
    private fun stop(expected:Long?=null){
        val r=synchronized(gate){if(expected!=null&&version!=expected)return;version++;verified=false;record.also{record=null}}
        LiveStartTiming.after("capture_stop_gate_returned")
        if(r!=null)releaseNative(r)
        microphone(false)
        LiveStartTiming.after("capture_mic_callback_returned")
    }
    override fun close(){
        if(closed)return;closed=true;preparingToken++;preparing?.cancel()
        LiveStartTiming.after("capture_preparation_cancelled")
        stop()
        LiveStartTiming.after("capture_stopped")
        if(Build.VERSION.SDK_INT>=31&&chosen!=null)runCatching{audio.clearCommunicationDevice()} // clear OUR accepted request even if it never became active
        LiveStartTiming.after("capture_communication_device_cleared")
        chosen=null;oldMode?.let{runCatching{if(clean&&audio.mode==AudioManager.MODE_IN_COMMUNICATION)audio.mode=it}};oldMode=null
        LiveStartTiming.after("capture_audio_mode_restored")
    }
    companion object {
        private const val MAX_INCOMPLETE_POLLS=60 // 600 ms at the pinned 10 ms cadence
        fun headset(app:PhoneApp):AudioEndpoint? {
            val output=app.headset.output()?:return null
            if (app.headset.route().privateEndpoint?.sameDevice(output) != true) return null
            val audio=app.getSystemService(AudioManager::class.java)
            val inputs=audio.getDevices(AudioManager.GET_DEVICES_INPUTS).filter{it.isSource}.map{it.headsetEndpoint()}
            val outputs=audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter{it.isSink}.map{it.headsetEndpoint()}
            val excluded=app.headset.headsetExclusions(outputs+inputs)
            return LiveInputPolicy.headset(output,inputs.filterNot{it in excluded},outputs.filterNot{it in excluded})
        }
        /** Every built-in source Android currently exposes, none chosen here; null when there is none. */
        fun original(app:PhoneApp):List<AudioEndpoint>?=app.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter{it.isSource&&it.type==AudioDeviceInfo.TYPE_BUILTIN_MIC}.map{AudioEndpoint(it.id,it.type,it.address.orEmpty())}.takeIf{it.isNotEmpty()}
    }
}
