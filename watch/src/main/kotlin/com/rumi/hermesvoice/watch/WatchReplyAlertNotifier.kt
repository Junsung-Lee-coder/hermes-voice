package com.rumi.hermesvoice.watch

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import com.rumi.hermesvoice.core.notify.ReplyAlertPort
import com.rumi.hermesvoice.l10n.tr
import com.rumi.hermesvoice.notify.AndroidReplyNotifications

/**
 * The Watch's arrival alert for an unspoken final answer the Phone told it about ([com.rumi.hermesvoice.core.watchlink.ReplyAlertMessage]).
 * Local-only: it is owned by this Watch alone and never bridged to the Phone, which showed none for it. Its own channel (default
 * importance, the system's vibration/sound, permission, channel and Do Not Disturb are the system's), generic text, a private
 * lock screen, and a tap that opens exactly the conversation it names.
 */
class WatchReplyAlertNotifier(private val context: Context) : ReplyAlertPort {
    private val replies = AndroidReplyNotifications(context, ::openIntent)

    override fun show(alert: ReplyAlert): Boolean = show(alert, null, false)

    /** [quiet]: the headset is the private output, so this alert makes no sound (its low-importance channel, silent): visual only. */
    override fun show(alert: ReplyAlert, preview: com.rumi.hermesvoice.core.notify.ReplyPreview?, quiet: Boolean): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            if (!allowed(manager, quiet)) return false
            replies.post(manager, alert, build(alert, quiet))
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "reply alert not shown: ${error.javaClass.simpleName}")
            false
        }
    }

    override fun dismissConversation(storedSessionId: String): Int = replies.dismissConversation(storedSessionId)

    override fun cancel(alert: ReplyAlert): Int = replies.cancel(alert)

    override fun isShowing(alert: ReplyAlert): Boolean = replies.isShowing(alert)

    private fun allowed(manager: NotificationManager, quiet: Boolean): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(if (quiet) ReplyAlertContent.QUIET_CHANNEL_ID else ReplyAlertContent.CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    internal fun dismissProactive(): Boolean =
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            for (posted in manager.activeNotifications)
                if (posted.id == NOTIFICATION_ID && posted.tag?.endsWith("#proactive") == true)
                    manager.cancel(posted.tag, posted.id)
            true
        }.getOrDefault(false)

    internal fun canShowProactive(quiet: Boolean): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)?.let { allowed(it, quiet) } == true
    }.getOrDefault(false)

    internal fun hasProactive(identity: String): Boolean? = runCatching {
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any {
            it.id == NOTIFICATION_ID && it.tag == identity
        }
    }.getOrNull()

    internal enum class ProactiveResult { POSTED, REFUSED, UNKNOWN }

    internal fun showProactive(identity: String, text: String, quiet: Boolean): Boolean =
        postProactive(identity, text, quiet) == ProactiveResult.POSTED

    internal fun postProactive(identity: String, text: String, quiet: Boolean): ProactiveResult {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return ProactiveResult.REFUSED
        var attempted = false
        return try {
            val channel = if (quiet) ReplyAlertContent.QUIET_CHANNEL_ID else ReplyAlertContent.CHANNEL_ID
            val publicVersion = NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle(ReplyAlertContent.PUBLIC_TITLE).setContentText(context.tr(ReplyAlertContent.PUBLIC_BODY)).build()
            val builder = NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_stat_voice)
                .setContentTitle(context.tr("Hermes message")).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setLocalOnly(true).setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            if (quiet) builder.setSilent(true)
            val notification = builder.build()
            if (!allowed(manager, quiet)) return ProactiveResult.REFUSED
            attempted = true
            manager.notify(identity, NOTIFICATION_ID, notification)
            ProactiveResult.POSTED
        } catch (_: RuntimeException) { if (attempted) ProactiveResult.UNKNOWN else ProactiveResult.REFUSED }
    }

    private fun build(alert: ReplyAlert, quiet: Boolean): Notification {
        val channelId = if (quiet) ReplyAlertContent.QUIET_CHANNEL_ID else ReplyAlertContent.CHANNEL_ID
        val open = PendingIntent.getActivity(context, alert.identity.hashCode(), openIntent(context, alert),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val publicVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(ReplyAlertContent.PUBLIC_TITLE)
            .setContentText(context.tr(ReplyAlertContent.PUBLIC_BODY))
            .build()
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(context.tr(ReplyAlertContent.TITLE))
            .setContentText(context.tr(ReplyAlertContent.BODY))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setLocalOnly(true)
            .setAutoCancel(false)
            .setContentIntent(open)
            .addExtras(android.os.Bundle().apply {
                putString(ReplyAlertContent.EXTRA_SESSION_ID, alert.storedSessionId)
                putString(ReplyAlertContent.EXTRA_IDENTITY, alert.identity)
            })
        if (quiet) builder.setSilent(true)
        return builder.build()
    }

    companion object {
        private const val TAG = "HermesVoiceReply"
        const val NOTIFICATION_ID = AndroidReplyNotifications.ID

        fun createChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(ReplyAlertContent.CHANNEL_ID, context.tr(ReplyAlertContent.CHANNEL_NAME), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = context.tr("Tells you a reply arrived when it was not spoken")
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                })
            manager.createNotificationChannel(
                NotificationChannel(ReplyAlertContent.QUIET_CHANNEL_ID, context.tr(ReplyAlertContent.QUIET_CHANNEL_NAME), NotificationManager.IMPORTANCE_LOW).apply {
                    description = context.tr("Tells you a reply arrived while the headset is the only output; makes no sound")
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    setSound(null, null)
                    enableVibration(false)
                })
        }

        /** Explicit and immutable; the data URI keeps each conversation's and answer's intent distinct. */
        fun openIntent(context: Context, alert: ReplyAlert): Intent =
            Intent(context, WatchActivity::class.java).setAction(ReplyAlertContent.ACTION_OPEN_REPLY)
                .setData(Uri.Builder().scheme("hermesvoice").authority("reply").appendPath(alert.storedSessionId)
                    .appendQueryParameter("r", alert.identity).build())
                .putExtra(ReplyAlertContent.EXTRA_SESSION_ID, alert.storedSessionId)
                .putExtra(ReplyAlertContent.EXTRA_IDENTITY, alert.identity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
