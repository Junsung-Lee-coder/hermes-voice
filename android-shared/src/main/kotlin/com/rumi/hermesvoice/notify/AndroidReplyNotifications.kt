package com.rumi.hermesvoice.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.service.notification.StatusBarNotification
import android.util.Log
import com.rumi.hermesvoice.core.notify.PostedReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyAlertContent

/** Phone and Watch each use their own activity intent and the same rules for the local notification shade. */
internal class AndroidReplyNotifications(
    private val context: Context,
    private val openIntent: (Context, ReplyAlert) -> Intent,
) {
    fun post(manager: NotificationManager, alert: ReplyAlert, notification: Notification) {
        synchronized(lock) {
            manager.notify(PostedReplyAlert.sessionTag(alert.storedSessionId), ID, notification)
            // Cleanup follows a successful notify. Its failure must never turn a post into a failed delivery.
            remove(manager) { posted, shown ->
                posted.isLegacy && belongsTo(posted, shown, alert.storedSessionId)
            }
        }
    }

    fun dismissConversation(storedSessionId: String): Int = synchronized(lock) {
        remove(context.getSystemService(NotificationManager::class.java)) { posted, shown ->
            belongsTo(posted, shown, storedSessionId)
        }
    }

    fun cancel(alert: ReplyAlert): Int = synchronized(lock) {
        remove(context.getSystemService(NotificationManager::class.java)) { posted, _ -> posted.shows(alert) }
    }

    /** Whether exactly [alert] is on screen now; false when the system cannot say. */
    fun isShowing(alert: ReplyAlert): Boolean = synchronized(lock) {
        try {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty()
                .any { posted -> read(posted)?.shows(alert) == true }
        } catch (error: RuntimeException) {
            Log.w("HermesVoiceReply", "reply alerts not read: ${error.javaClass.simpleName}")
            false
        }
    }

    /** This app's reply alert in [posted], or null for any other notification. */
    private fun read(posted: StatusBarNotification): PostedReplyAlert? {
        if (posted.id != ID || posted.packageName != context.packageName) return null
        val shown = posted.notification
        if (shown.channelId != ReplyAlertContent.CHANNEL_ID && shown.channelId != ReplyAlertContent.QUIET_CHANNEL_ID) return null
        val extras = shown.extras
        return PostedReplyAlert(
            posted.tag, extras?.getString(ReplyAlertContent.EXTRA_SESSION_ID),
            extras?.getString(ReplyAlertContent.EXTRA_IDENTITY), extras?.containsKey(ReplyAlertContent.EXTRA_SESSION_ID) == true,
        )
    }

    private fun remove(manager: NotificationManager?, matches: (PostedReplyAlert, Notification) -> Boolean): Int {
        if (manager == null) return 0
        var removed = 0
        try {
            for (posted in manager.activeNotifications) {
                val reply = read(posted) ?: continue
                if (!matches(reply, posted.notification)) continue
                manager.cancel(posted.tag, posted.id)
                removed++
            }
        } catch (error: RuntimeException) {
            Log.w("HermesVoiceReply", "reply alerts not dismissed: ${error.javaClass.simpleName}")
        }
        return removed
    }

    private fun belongsTo(posted: PostedReplyAlert, shown: Notification, storedSessionId: String): Boolean =
        posted.belongsTo(storedSessionId) { legacy ->
            // Match the original request code AND conversation/identity URI without creating, updating or sending a token.
            val existing = PendingIntent.getActivity(context, legacy.identity.hashCode(), openIntent(context, legacy),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            existing != null && existing == shown.contentIntent
        }

    companion object {
        const val ID = 7
        // Recovery and direct delivery use separate notifier instances. Keep a replacement out of a check-and-cancel.
        private val lock = Any()
    }
}
