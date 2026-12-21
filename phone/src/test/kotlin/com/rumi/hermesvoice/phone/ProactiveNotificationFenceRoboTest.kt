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
        assertTrue(notifier.showLiveNotice("live", "ordinary", true))
        repeat(2) {
            assertTrue(notifier.showProactive("proactive", "actual", true))
            assertEquals(2, manager.activeNotifications.size)
            assertTrue(notifier.cancelProactive(null))
            assertEquals(listOf("live"), manager.activeNotifications.map { it.tag })
            assertFalse(notifier.showProactive("proactive", "stale", true) { false })
        }
        notifier.cancelLiveNotice(null)
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
