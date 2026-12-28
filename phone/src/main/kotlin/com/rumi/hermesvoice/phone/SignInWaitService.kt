package com.rumi.hermesvoice.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import com.rumi.hermesvoice.l10n.tr

internal const val SIGN_IN_TAG = "HermesVoiceSignIn"

/** Keeps native sign-in runnable while the system browser is in front. */
class SignInWaitService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val started = try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, this.tr("Dashboard sign-in"), NotificationManager.IMPORTANCE_LOW),
            )
            val notification = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(this.tr("Finishing Hermes sign-in…"))
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setOngoing(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        } catch (_: RuntimeException) {
            Log.w(SIGN_IN_TAG, "sign-in wait service foreground promotion failed")
            false
        }
        if (started && foreground != null) {
            running = this
        } else if (started) {
            // The wait ended before delivery. Satisfy startForegroundService before stopping.
            finish()
        } else {
            stopSelf(startId)
        }
        foreground?.complete(started)
        return START_NOT_STICKY
    }

    private fun finish() {
        if (running === this) running = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running === this) {
            running = null
            foreground = null
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "dashboard_sign_in"
        private const val NOTIFICATION_ID = 46

        // The service and all wait owners use the main thread. Overlapping waits share the service.
        private var waits = 0
        private var foreground: CompletableDeferred<Boolean>? = null
        private var running: SignInWaitService? = null

        @MainThread
        internal fun begin(context: Context): Deferred<Boolean> {
            waits++
            foreground?.let { if (running != null || !it.isCompleted) return it }
            val result = CompletableDeferred<Boolean>()
            foreground = result
            try {
                if (context.startForegroundService(Intent(context, SignInWaitService::class.java)) == null) {
                    result.complete(false)
                }
            } catch (_: RuntimeException) {
                Log.w(SIGN_IN_TAG, "sign-in wait service start failed")
                result.complete(false)
            }
            return result
        }

        @MainThread
        internal fun end() {
            waits--
            if (waits == 0) {
                foreground = null
                running?.finish()
            }
        }
    }
}
