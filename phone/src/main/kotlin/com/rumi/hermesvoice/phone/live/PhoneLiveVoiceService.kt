package com.rumi.hermesvoice.phone.live

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.phone.MainActivity
import com.rumi.hermesvoice.phone.PhoneApp
import com.rumi.hermesvoice.phone.R
import com.rumi.hermesvoice.l10n.tr

/** Execution lease, restarted by Android only in its resident role. Ordinary Watch relay uses connectedDevice, not Phone microphone.
 * API 29+ type; API 34+ declared CONNECTED_DEVICE plus existing CHANGE_NETWORK_STATE prerequisite.
 * Private Phone playback adds mediaPlayback at output admission; exact headset capture requests add microphone.
 * No policy bypass or process-death call restore.
 */
class PhoneLiveVoiceService:Service(){
    private var token=-1L
    private var relayOwned=false
    private var captureOwned=false
    private var outputOwned=false
    private var inputMedia:String?=null
    private var inputRequest:String?=null
    private var lastNotification:Notification?=null
    /** The Live-ON role: foreground between calls, so session replies are received and a call needs no new service start. A call uses it; a call's end does not end it. */
    @Volatile var resident=false;private set
    /** This service entered the foreground with the microphone type, from the visible app: capture needs nothing new from Android while it runs. No capture exists because of it. */
    @Volatile var microphoneHeld=false;private set
    private fun residentType()=if(!resident)0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or (if(microphoneHeld)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
    private fun residentNotification():Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("live_call",this.tr("Live voice call"),NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,48,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this,"live_call").setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(this.tr("Hermes Voice · Live on")).setContentText(this.tr("Ready for replies from your conversations · no call or microphone until one is needed"))
            .setOngoing(true).setLocalOnly(true).setOnlyAlertOnce(true).setContentIntent(open).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }
    /** What the foreground service last entered with. A resident refresh only adds to it, and keeps the words of a call that is up. */
    private var heldTypes=0
    private fun callUp()=running===this&&PhoneApp.from(this).live.isCurrent(token)
    private fun enterResident(microphone:Boolean):Boolean=runCatching{
        val type=heldTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or (if(microphone)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        val notification=(if(callUp())lastNotification else null)?:residentNotification()
        ServiceCompat.startForeground(this,48,notification,type)
        heldTypes=type;lastNotification=notification;resident=true;microphoneHeld=microphoneHeld||microphone;running=this
        // Only Live's resident may be keeping this process: its bounded look at the session history runs too.
        PhoneApp.from(this).finalRecovery.start()
        PhoneApp.from(this).live.residentRefusalOver()
        Log.i(TAG,"resident foreground microphone=$microphoneHeld")
    }.onFailure{Log.w(TAG,"resident foreground refused microphone=$microphone cause=${it.javaClass.simpleName}")}.isSuccess
    /** What the notification says and offers while [incoming]'s call is up. */
    private fun callNotification(incoming:Long,relay:Boolean,inputOnly:Boolean,capture:Boolean,outputOnly:Boolean):Notification {
        val live=PhoneApp.from(this).live
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("live_call",this.tr("Live voice call"),NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,48,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val end=PendingIntent.getService(this,incoming.hashCode(),Intent(this,PhoneLiveVoiceService::class.java).setAction("end")
            .setData(android.net.Uri.parse("hermesvoice://live/$incoming")).putExtra("generation",incoming),PendingIntent.FLAG_IMMUTABLE)
        val words=when{
            relay&&live.listenOnly->if(outputOnly)"Late reply playback · Phone private Live output · microphone off" else "Late reply playback on Watch · microphone off"
            relay&&(inputOnly||capture)->"Watch-origin Live · Phone headset capture requested; verified input only"
            relay&&outputOnly->"Watch microphone · Phone private Live output; no Phone capture"
            relay&&PhoneApp.from(this).liveWatch.directPlanned()->"Watch microphone/speaker · Watch network (direct); no Phone capture"
            relay->"Watch microphone/speaker · Phone network relay; no Phone capture"
            live.listenOnly->"Late reply playback · microphone off · End stops Live, not Hermes work"
            else->"Phone Live microphone and audio · End stops Live, not Hermes work"
        }
        return NotificationCompat.Builder(this,"live_call").setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(this.tr("Hermes Voice · Live")).setContentText(this.tr(words))
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).addAction(0,this.tr("End Live"),end).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }
    private fun show(notification:Notification){lastNotification=notification;runCatching{getSystemService(NotificationManager::class.java).notify(48,notification)}}
    /** Stops a start only if nothing here is still valid: a late or refused request says nothing about a resident or a newer call's owner. */
    private fun stopUnlessOwned(startId:Int){if(!(running===this&&(resident||callUp())))stopSelf(startId)}
    /** A call under what this resident service holds: no new service start and no new type. False: the ordinary admission path decides. */
    internal fun admitCall(incoming:Long):Boolean{
        val live=PhoneApp.from(this).live
        if(!resident||running!==this||!live.isCurrent(incoming))return false
        val relay=live.state.value.origin==VoiceOrigin.WATCH
        if(!relay&&!live.listenOnly&&!microphoneHeld)return false
        Log.i(TAG,"media admission path=live-resident watch=$relay")
        token=incoming;relayOwned=relay;captureOwned=false;outputOwned=false;inputMedia=null;inputRequest=null
        show(callNotification(incoming,relay,false,false,false))
        live.admitted(token)
        return true
    }
    /** Private output for a Watch-origin call under what this resident service holds: playback is among its types. */
    internal fun admitOutput(incoming:Long):Boolean{
        val live=PhoneApp.from(this).live
        if(!resident||running!==this||!live.isCurrent(incoming))return false
        token=incoming;relayOwned=true;outputOwned=true
        show(callNotification(incoming,true,false,captureOwned,true))
        live.watchOutputAdmitted(incoming,true)
        return true
    }
    /** Headset input for a Watch-origin call, only if this resident already holds the microphone type. */
    internal fun admitInput(incoming:Long,request:String):Boolean{
        val live=PhoneApp.from(this).live
        if(!resident||!microphoneHeld||running!==this||!live.watchInputRequested(incoming,request)||checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return false
        token=incoming;relayOwned=true;captureOwned=true;inputMedia=live.callIdentity();inputRequest=request
        show(callNotification(incoming,true,true,true,outputOwned))
        live.watchInputAdmitted(incoming,request,true)
        return true
    }
    /** The call under way went to output only: the notification says so. */
    internal fun wordsChanged(){if(callUp())show(callNotification(token,relayOwned,false,captureOwned,outputOwned))}
    /** The call's media ended: the resident role, if any, goes on. */
    internal fun callEnded(){
        if(!resident||!PhoneApp.from(this).live.residentWanted()){finish();return}
        token=-1;relayOwned=false;captureOwned=false;outputOwned=false;inputMedia=null;inputRequest=null
        show(residentNotification())
    }
    /** Live is off for both devices: only Live's own responsibility ends. A call still up ends this service itself. */
    internal fun residentReleased(){resident=false;if(!PhoneApp.from(this).live.active)finish()}
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        // Android's restart of a resident it had killed carries no intent: the role comes back with no microphone type and no call, or the service ends.
        if(intent==null&&PhoneApp.from(this).live.residentWanted()){if(!enterResident(false))stopUnlessOwned(startId)}
        else command(intent,startId)
        return if(resident&&running===this)START_STICKY else START_NOT_STICKY
    }
    private fun command(intent:Intent?,startId:Int):Int {
        val live=PhoneApp.from(this).live
        if(intent?.action==ACTION_RESIDENT){
            val wanted=live.residentWanted()
            val microphone=wanted&&intent.getBooleanExtra("microphone",false)&&checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED
            if(!(enterResident(microphone)||(microphone&&enterResident(false)))){stopUnlessOwned(startId);return START_NOT_STICKY}
            if(!wanted&&!live.active)finish()
            return START_NOT_STICKY
        }
        if(intent?.action==ACTION_RESIDENT_OFF){live.residentOff();stopUnlessOwned(startId);return START_NOT_STICKY}
        if(intent?.action=="end"){
            if(live.isCurrent(intent.getLongExtra("generation",-1)))live.end(kind="hangup")
            stopUnlessOwned(startId)
            return START_NOT_STICKY
        }
        val incomingToken=intent?.getLongExtra("generation",-1)?:-1
        val outputOnly=intent?.getBooleanExtra("output_only",false)==true
        val inputOnly=intent?.getBooleanExtra("input_only",false)==true
        val request=intent?.getStringExtra("input").orEmpty()
        val relay=live.state.value.origin==VoiceOrigin.WATCH
        val ownsCurrent=callUp()
        // A late startId is not authority to stop or retoken an already admitted owner.
        if(!live.isCurrent(incomingToken)||(outputOnly&&!relay)){
            Log.i(TAG,"media service ignored reason=stale_or_wrong_origin")
            stopUnlessOwned(startId)
            return START_NOT_STICKY
        }
        if(inputOnly&&ownsCurrent&&incomingToken==token&&captureOwned&&inputMedia==live.callIdentity()&&inputRequest==request)
            return START_NOT_STICKY // duplicate of an already admitted exact input lease
        if(inputOnly&&!live.watchInputRequested(incomingToken,request)){
            stopUnlessOwned(startId)
            return START_NOT_STICKY
        }
        val sameOwner=running===this&&token==incomingToken
        val previousCapture=sameOwner&&captureOwned
        val previousOutput=sameOwner&&outputOwned
        try{
            if(inputOnly&&checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw SecurityException("Phone headset microphone permission unavailable")
            val notification=callNotification(incomingToken,relay,inputOnly,previousCapture,outputOnly)
            // Adopt the enabled resident's non-microphone types in the actual
            // foreground request, not merely in the role flag after admission.
            val residentTypes=if(live.residentWanted())ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            val type=residentType() or residentTypes or if(relay)ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or (if(outputOnly||previousOutput)ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0) or (if(inputOnly||previousCapture)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
                else if(live.listenOnly)ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            ServiceCompat.startForeground(this,48,notification,type)
            Log.i(TAG,"media foreground path=new-service watch=$relay input_only=$inputOnly output_only=$outputOnly")
            heldTypes=type
            // A capture lease for a Watch-origin call is that call's and is given back; a Phone call's type stays with the resident.
            if(!relay&&type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE!=0)microphoneHeld=true
            token=incomingToken
            // Admitted by an ordinary call: it is the enabled resident from here, and that call's end leaves it.
            if(live.residentWanted()){resident=true;PhoneApp.from(this).finalRecovery.start()}
            if(!sameOwner){inputMedia=null;inputRequest=null}
            running=this;relayOwned=relay;captureOwned=previousCapture||inputOnly;outputOwned=previousOutput||outputOnly;lastNotification=notification
            if(inputOnly){inputMedia=live.callIdentity();inputRequest=request}
            if(inputOnly)live.watchInputAdmitted(token,request,true)else if(outputOnly)live.watchOutputAdmitted(token,true)else live.admitted(token)
        }catch(error:Exception){
            Log.w(TAG,"media service refused watch=$relay input_only=$inputOnly output_only=$outputOnly cause=${error.javaClass.simpleName}")
            if(inputOnly)live.watchInputAdmitted(incomingToken,request,false)
            else if(outputOnly)live.watchOutputAdmitted(incomingToken,false)
            // An opt-in microphone refused to an automatic late reply: the reply still plays, once, with no microphone.
            else if(!live.downgradeLateMicrophone(incomingToken)){
                live.observeAdmissionFailure(incomingToken,error)
                live.end(if(relay)"Android refused the Phone paired Live relay; open Phone and check foreground access" else if(live.listenOnly)"Android refused Live playback" else "Android refused the Live foreground microphone",kind="failure")
            }
            stopUnlessOwned(startId)
        }
        return START_NOT_STICKY
    }
    internal fun inputFinished(media:String,request:String){
        if(!captureOwned||!relayOwned||running!==this||inputMedia!=media||inputRequest!=request)return
        captureOwned=false;inputMedia=null;inputRequest=null
        lastNotification?.let{n->runCatching{
            val updated=Notification.Builder.recoverBuilder(this,n).setContentText(this.tr("Watch microphone · Phone relay/private output; no Phone capture")).build()
            lastNotification=updated
            val type=residentType() or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or (if(outputOwned)ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            ServiceCompat.startForeground(this,48,updated,type);heldTypes=type
        }}
    }
    fun finish(){resident=false;microphoneHeld=false;heldTypes=0;if(running===this)running=null;ServiceCompat.stopForeground(this,ServiceCompat.STOP_FOREGROUND_REMOVE);stopSelf()}
    override fun onDestroy(){
        if(running===this){running=null;val live=PhoneApp.from(this).live;if(live.isCurrent(token))live.endFailure(if(relayOwned)"Phone Live relay service ended; accepted Hermes work continues" else "Live service ended",LiveFailureStage.PHONE_MEDIA_SERVICE)}
        super.onDestroy()
    }
    companion object{
        private const val TAG="HermesVoicePhoneLiveSvc"
        @Volatile var running:PhoneLiveVoiceService?=null;private set
        private const val ACTION_RESIDENT="com.rumi.hermesvoice.phone.action.LIVE_RESIDENT"
        private const val ACTION_RESIDENT_OFF="com.rumi.hermesvoice.phone.action.LIVE_RESIDENT_OFF"
        internal fun resident(context:android.content.Context,microphone:Boolean)=Intent(context,PhoneLiveVoiceService::class.java).setAction(ACTION_RESIDENT).putExtra("microphone",microphone)
    }
}
