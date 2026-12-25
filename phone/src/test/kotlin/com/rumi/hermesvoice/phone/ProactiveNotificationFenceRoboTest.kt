package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.NotificationManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProactiveNotificationFenceRoboTest {
    @Test fun dedicatedIdentityPurgesIndependentlyAndRefusesRevokedOffer() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ReplyAlertNotifier.createChannel(context)
        val notifier = ReplyAlertNotifier(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(notifier.showRequestNotice("live", ReplyAlertNotifier.NOT_SUBMITTED, true))
        repeat(2) {
            assertTrue(notifier.showProactive("proactive", "actual", true))
            assertEquals(2, manager.activeNotifications.size)
            assertTrue(notifier.cancelProactive(null))
            assertEquals(listOf("request-live"), manager.activeNotifications.map { it.tag })
            assertFalse(notifier.showProactive("proactive", "stale", true) { false })
        }
        notifier.cancelLiveNotices()
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun startupCancelsOldFailuresOnlyAndIsIdempotent() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ReplyAlertNotifier.createChannel(context)
        val notifier = ReplyAlertNotifier(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        fun post(tag: String, id: Int, body: String) {
            manager.notify(tag, id, android.app.Notification.Builder(context,
                com.rumi.hermesvoice.core.notify.ReplyAlertContent.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_voice).setContentText(body).build())
        }
        post("live-a", 49, "Live update saved here, not spoken")
        post("live-b-unplayed-12", 49, "A reply is saved in its conversation")
        post("live-unsent", 49, ReplyAlertNotifier.NOT_SUBMITTED)
        post("old#proactive", 49, "proactive")
        post("arrival", 7, "New reply")
        assertTrue(notifier.showProactive("new", "proactive", true))
        repeat(2) {
            notifier.cancelLegacyUnspoken()
            assertEquals(setOf("arrival", "old#proactive", "new", "live-unsent"), manager.activeNotifications.map { it.tag }.toSet())
        }
        notifier.cancelLiveNotices()
        assertEquals(setOf("arrival", "old#proactive", "new"), manager.activeNotifications.map { it.tag }.toSet())
    }
}
