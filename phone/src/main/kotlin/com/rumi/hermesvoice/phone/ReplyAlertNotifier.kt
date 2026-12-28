package com.rumi.hermesvoice.phone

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
import com.rumi.hermesvoice.core.notify.ReplyPreview
import com.rumi.hermesvoice.notify.AndroidReplyNotifications
import com.rumi.hermesvoice.l10n.tr

/**
 * The Phone's arrival alert for an unspoken final answer: its own channel (default importance, so the system's vibration or
 * sound applies; permission, channel and Do Not Disturb are the system's), a bounded plain-text preview of the delivered answer
 * (expandable with BigTextStyle) shown only where the system shows private content, a content-free public version for the
 * redacted lock screen, and a tap that opens exactly the conversation it names. Not local-only for a Phone-target reply: the paired-system bridge may
 * mirror it, and the app sends no separate Watch alert for that. A reply whose own Watch shows its alert itself is local-only here.
 */
class ReplyAlertNotifier(private val context: Context) : ReplyAlertPort {
    private val replies = AndroidReplyNotifications(context, ::openIntent)

    override fun show(alert: ReplyAlert): Boolean = show(alert, null, false)

    override fun show(alert: ReplyAlert, preview: ReplyPreview?): Boolean = show(alert, preview, false)

    /** [quiet]: the headset is the private output, so the alert makes no sound of its own (low-importance channel, silent): visual only. */
    override fun show(alert: ReplyAlert, preview: ReplyPreview?, quiet: Boolean): Boolean = show(alert, preview, quiet, false)

    /** [localOnly]: the Watch this answer belongs to shows its own alert for it, so the paired system must not mirror this one as a second. */
    override fun show(alert: ReplyAlert, preview: ReplyPreview?, quiet: Boolean, localOnly: Boolean): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            if (!allowed(manager, quiet)) return false
            replies.post(manager, alert, build(alert, preview, quiet, localOnly))
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "reply alert not shown: ${error.javaClass.simpleName}")
            false
        }
    }

    /** Only request submission notices use 49 now. Keep these separate from old playback failures. */
    internal fun showRequestNotice(tag: String, text: String, quiet: Boolean): Boolean =
        showNotice("request-$tag", text, quiet, proactive = false)

    internal fun canShowProactive(quiet: Boolean): Boolean =
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.let { allowed(it, quiet) } == true
        }.getOrDefault(false)

    internal fun showProactive(tag: String, text: String, quiet: Boolean, authorize: () -> Boolean = { true }): Boolean =
        showNotice(tag, text, quiet, proactive = true, authorize = authorize)

    private fun showNotice(tag: String, text: String, quiet: Boolean, proactive: Boolean, authorize: () -> Boolean = { true }): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            if (!allowed(manager, quiet)) return false
            val channelId = if (quiet) ReplyAlertContent.QUIET_CHANNEL_ID else ReplyAlertContent.CHANNEL_ID
            val id = if (proactive) PROACTIVE_NOTICE_ID else LIVE_NOTICE_ID
            val open = PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val publicVersion = NotificationCompat.Builder(context, channelId).setSmallIcon(R.drawable.ic_stat_voice).setContentTitle(ReplyAlertContent.PUBLIC_TITLE).setContentText(context.tr(ReplyAlertContent.PUBLIC_BODY)).build()
            // A proactive message is Hermes' own words; a request notice is the app's.
            val shown = if (proactive) text else context.tr(text)
            val builder = NotificationCompat.Builder(context, channelId).setSmallIcon(R.drawable.ic_stat_voice).setContentTitle(context.tr(if (proactive) "Hermes message" else "Live request")).setContentText(shown)
                .setStyle(NotificationCompat.BigTextStyle().bigText(shown)).setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(publicVersion).setContentIntent(open)
            if (quiet) builder.setSilent(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            if (proactive) builder.setLocalOnly(true).setOnlyAlertOnce(true)
            if (!authorize()) return false
            manager.notify(tag, id, builder.build())
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "live notice not shown: ${error.javaClass.simpleName}")
            false
        }
    }

    internal fun cancelProactive(tag: String?): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            if (tag != null) manager.cancel(tag, PROACTIVE_NOTICE_ID)
            else for (posted in manager.activeNotifications) {
                if (posted.packageName == context.packageName && (posted.id == PROACTIVE_NOTICE_ID ||
                    (posted.id == LIVE_NOTICE_ID && posted.tag?.endsWith("#proactive") == true)))
                    manager.cancel(posted.tag, posted.id)
            }
            true
        } catch (_: RuntimeException) {
            Log.w("HermesProactive", "proactive_failure reason=notification_cancel")
            false
        }
    }

    internal fun cancelLegacyUnspoken() = cancelLiveNotices(legacyOnly = true)

    internal fun cancelLiveNotices(legacyOnly: Boolean = false) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            for (posted in manager.activeNotifications) {
                if (posted.id != LIVE_NOTICE_ID || posted.packageName != context.packageName) continue
                val tag = posted.tag ?: continue
                val notice = posted.notification
                if (notice.channelId != ReplyAlertContent.CHANNEL_ID && notice.channelId != ReplyAlertContent.QUIET_CHANNEL_ID) continue
                // Old follow notices used live-<lease>, including per-item suffixes.
                // ID 49 alone does not identify a playback failure.
                if (tag.endsWith("#proactive")) continue
                if (tag.startsWith("request-")) {
                    if (legacyOnly) continue
                } else {
                    if (!tag.startsWith("live-")) continue
                    val text = notice.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                    if (legacyOnly && (text == NOT_SUBMITTED || text == ROUTING_UNKNOWN)) continue
                }
                manager.cancel(tag, posted.id)
            }
        } catch (error: RuntimeException) { Log.w(TAG, "live notice not cancelled: ${error.javaClass.simpleName}") }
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

    internal fun build(alert: ReplyAlert, preview: ReplyPreview?, quiet: Boolean = false, localOnly: Boolean = false): Notification {
        val channelId = if (quiet) ReplyAlertContent.QUIET_CHANNEL_ID else ReplyAlertContent.CHANNEL_ID
        val open = PendingIntent.getActivity(context, alert.identity.hashCode(), openIntent(context, alert),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val publicVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(ReplyAlertContent.PUBLIC_TITLE)
            .setContentText(context.tr(ReplyAlertContent.PUBLIC_BODY))
            .build()
        // An answer's preview is Hermes' own words; a notice (it has a title) is the app's text.
        val title = preview?.title
        val shown = if (preview == null || title == null) preview else ReplyPreview.notice(context.tr(title), context.tr(preview.expanded)) ?: preview
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(shown?.title ?: context.tr(ReplyAlertContent.TITLE))
            .setContentText(shown?.summary ?: context.tr(ReplyAlertContent.BODY))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setAutoCancel(false)
            .setContentIntent(open)
            .addExtras(android.os.Bundle().apply {
                putString(ReplyAlertContent.EXTRA_SESSION_ID, alert.storedSessionId)
                putString(ReplyAlertContent.EXTRA_IDENTITY, alert.identity)
            })
        if (quiet) builder.setSilent(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
        if (localOnly) builder.setLocalOnly(true)
        if (shown != null) builder.setStyle(NotificationCompat.BigTextStyle().bigText(shown.expanded))
        return builder.build()
    }

    companion object {
        private const val TAG = "HermesVoiceReply"
        const val NOTIFICATION_ID = AndroidReplyNotifications.ID
        internal const val NOT_SUBMITTED = "A request still being organized was not submitted"
        internal const val ROUTING_UNKNOWN = "An earlier request is not known to have been submitted"
        internal const val LIVE_NOTICE_ID = 49
        internal const val PROACTIVE_NOTICE_ID = 50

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

        /** Explicit and immutable: only this app's own entry opens it. The data URI keeps each conversation's and answer's intent distinct. */
        fun openIntent(context: Context, alert: ReplyAlert): Intent =
            Intent(context, MainActivity::class.java).setAction(ReplyAlertContent.ACTION_OPEN_REPLY)
                .setData(Uri.Builder().scheme("hermesvoice").authority("reply").appendPath(alert.storedSessionId)
                    .appendQueryParameter("r", alert.identity).build())
                .putExtra(ReplyAlertContent.EXTRA_SESSION_ID, alert.storedSessionId)
                .putExtra(ReplyAlertContent.EXTRA_IDENTITY, alert.identity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
