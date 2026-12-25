package com.rumi.hermesvoice.watch

import android.app.NotificationManager
import android.service.notification.StatusBarNotification
import com.rumi.hermesvoice.core.notify.ReplyAlertContent

internal val StatusBarNotification.replyIdentity: String?
    get() = notification.extras.getString(ReplyAlertContent.EXTRA_IDENTITY)

/** Simulate swiping away the specific answer currently shown. */
internal fun NotificationManager.dismissReply(identity: String) {
    val shown = activeNotifications.single { it.id == WatchReplyAlertNotifier.NOTIFICATION_ID && it.replyIdentity == identity }
    cancel(shown.tag, shown.id)
}
