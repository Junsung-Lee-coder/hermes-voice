package com.rumi.hermesvoice.watch

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.rumi.hermesvoice.l10n.tr

/** A separate Watch microphone/media lease, restarted by Android only in its resident role; does not retype or stop legacy background voice. */
class WatchLiveVoiceService:Service(){
    private var token=-1L
    /** The Live-ON role: foreground between media, so a late reply's media needs no new service start. */
    @Volatile var resident=false;private set
    /** Entered the foreground with the microphone type, from the visible app. No capture exists because of it. */
    @Volatile var microphoneHeld=false;private set
    private fun residentNotification():Notification{
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("live_call",tr("Live voice call"),NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,49,Intent(this,WatchActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this,"live_call").setSmallIcon(R.drawable.ic_stat_voice).setContentTitle(tr("Hermes Voice · Live on")).setContentText(tr("Ready for replies · no call or microphone until one is needed"))
            .setOngoing(true).setLocalOnly(true).setOnlyAlertOnce(true).setContentIntent(open).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }
    /** What the foreground service last entered with. A resident refresh only adds to it, and keeps the words of a media that is up. */
    private var heldTypes=0
    private var lastNotification:Notification?=null
    private fun callUp()=running===this&&WatchApp.from(this).live.isCurrent(token)
    private fun enterResident(microphone:Boolean):Boolean=runCatching{
        val type=heldTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or (if(microphone)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        val notification=(if(callUp())lastNotification else null)?:residentNotification()
        ServiceCompat.startForeground(this,49,notification,type)
        heldTypes=type;lastNotification=notification;resident=true;microphoneHeld=microphoneHeld||microphone;running=this
        WatchApp.from(this).live.residentStarted()
        Log.i(TAG,"resident foreground microphone=$microphoneHeld")
    }.onFailure{Log.w(TAG,"resident foreground refused microphone=$microphone cause=${it.javaClass.simpleName}")}.isSuccess
    /** What the notification says and offers while [incoming]'s media is up. */
    private fun callNotification(incoming:Long):Notification{
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("live_call",tr("Live voice call"),NotificationManager.IMPORTANCE_LOW))
        val stop=PendingIntent.getService(this,incoming.hashCode(),Intent(this,WatchLiveVoiceService::class.java).setAction("end")
            .setData(android.net.Uri.parse("hermesvoice://watch-live/$incoming")).putExtra("generation",incoming),PendingIntent.FLAG_IMMUTABLE)
        val open=PendingIntent.getActivity(this,49,Intent(this,WatchActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this,"live_call").setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(tr("Hermes Voice · Watch Live")).setContentText(tr(WatchApp.from(this).live.mediaWords()))
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).addAction(0,tr("End Live"),stop).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }
    private fun show(notification:Notification){lastNotification=notification;runCatching{getSystemService(NotificationManager::class.java).notify(49,notification)}}
    /** Stops a start only if nothing here is still valid: a late or refused request says nothing about a resident or a newer media's owner. */
    private fun stopUnlessOwned(startId:Int){if(!(running===this&&(resident||callUp())))stopSelf(startId)}
    /** A media under what this resident service holds: no new service start and no new type. False: the ordinary admission path decides. */
    internal fun admitCall(incoming:Long):Boolean{
        val live=WatchApp.from(this).live
        if(!resident||running!==this||!live.isCurrent(incoming))return false
        if(!live.listenOnlyMedia()&&!microphoneHeld){
            Log.i(TAG,"media admission path=live-resident unavailable reason=microphone_type_missing")
            return false
        }
        Log.i(TAG,"media admission path=live-resident")
        token=incoming;show(callNotification(incoming));live.admitted(token);return true
    }
    internal fun callEnded(){
        if(!resident||!WatchApp.from(this).live.residentWanted()){finish();return}
        token=-1
        show(residentNotification())
    }
    /** The media under way went to output only: the notification says so. */
    internal fun wordsChanged(){if(callUp())show(callNotification(token))}
    internal fun residentReleased(){resident=false;if(!callUp())finish()}
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        // Android's restart of a resident it had killed carries no intent: the role comes back with no microphone type and no media, or the service ends.
        if(intent==null&&WatchApp.from(this).live.residentWanted()){if(!enterResident(false))stopUnlessOwned(startId)}
        else command(intent,startId)
        return if(resident&&running===this)START_STICKY else START_NOT_STICKY
    }
    private fun command(intent:Intent?,startId:Int):Int {
        val live=WatchApp.from(this).live
        if(intent?.action==ACTION_RESIDENT){
            val wanted=live.residentWanted()
            val microphone=wanted&&intent.getBooleanExtra("microphone",false)&&checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED
            if(!(enterResident(microphone)||(microphone&&enterResident(false)))){stopUnlessOwned(startId);return START_NOT_STICKY}
            if(!wanted&&!callUp())finish()
            return START_NOT_STICKY
        }
        val requested=intent?.getLongExtra("generation",-1)?:-1
        if(intent?.action=="end"){
            if(live.isCurrent(requested))live.hangup()
            stopUnlessOwned(startId)
            return START_NOT_STICKY
        }
        if(!live.isCurrent(requested)){Log.i(TAG,"media service ignored reason=stale_generation");stopUnlessOwned(startId);return START_NOT_STICKY}
        token=requested
        var foreground=false // R32: whether startForeground already succeeded when this step threw (the setup observation only)
        try{
            val notification=callNotification(token)
            val needsMicrophone=microphoneHeld||intent?.getBooleanExtra("listen_only",false)!=true
            val type=heldTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or (if(needsMicrophone)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            ServiceCompat.startForeground(this,49,notification,type)
            heldTypes=type;lastNotification=notification
            if(needsMicrophone)microphoneHeld=true
            foreground=true
            Log.i(TAG,"media foreground path=new-service microphone=$needsMicrophone")
            // Admitted by an ordinary media: it is the enabled resident from here, and that media's end leaves it.
            if(live.residentWanted())resident=true
            running=this;live.admitted(token)
        }catch(error:Exception){
            Log.w(TAG,"media service refused foreground=$foreground cause=${error.javaClass.simpleName}")
            // An opt-in microphone refused to an automatic late reply: the reply still plays, once, with no microphone.
            if(foreground||!live.downgradeLateMicrophone(requested))live.admissionRefused(requested,error,foreground)
            stopUnlessOwned(startId)
        }
        return START_NOT_STICKY
    }
    fun finish(){resident=false;microphoneHeld=false;heldTypes=0;lastNotification=null;token=-1;if(running===this)running=null;ServiceCompat.stopForeground(this,ServiceCompat.STOP_FOREGROUND_REMOVE);stopSelf()}
    override fun onDestroy(){if(running===this){running=null;val live=WatchApp.from(this).live;if(live.isCurrent(token))live.hangup()};super.onDestroy()}
    companion object{
        private const val TAG="HermesVoiceWatchLiveSvc"
        @Volatile var running:WatchLiveVoiceService?=null;private set
        private const val ACTION_RESIDENT="com.rumi.hermesvoice.watch.action.LIVE_RESIDENT"
        internal fun resident(context:android.content.Context,microphone:Boolean)=Intent(context,WatchLiveVoiceService::class.java).setAction(ACTION_RESIDENT).putExtra("microphone",microphone)
    }
}
