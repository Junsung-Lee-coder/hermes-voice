package com.rumi.hermesvoice.phone

import android.service.notification.StatusBarNotification
import com.rumi.hermesvoice.core.notify.ReplyAlertContent

internal val StatusBarNotification.replyIdentity: String?
    get() = notification.extras.getString(ReplyAlertContent.EXTRA_IDENTITY)
