package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.voice.OutputOwner
import com.rumi.hermesvoice.core.voice.ProactiveDeliveryMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProactiveDeliveryRoboTest {
    @Test fun typedAlertIsSilentWithActualTextAndLocalOnly() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ReplyAlertNotifier.createChannel(context)
        val notifier = ReplyAlertNotifier(context)
        assertTrue(notifier.showProactive("proactive-1", "Actual message", quiet = true))
        val notification = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        assertEquals("Actual message", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertNull(notification.sound)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, notification.groupAlertBehavior)
        assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
    }

    @Test fun watchModeDependsOnWatchSettingsAndNeverFallsBackToPhone() {
        val watch = OutputOwner(VoiceOrigin.WATCH, "fingerprint")
        val phone = OutputOwner(VoiceOrigin.PHONE)
        assertEquals(ProactiveDeliveryMode.LIVE, proactiveMode(watch, false, false, true, false, false))
        assertEquals(ProactiveDeliveryMode.TTS, proactiveMode(watch, false, true, false, true, false))
        assertEquals(ProactiveDeliveryMode.NOTIFICATION, proactiveMode(watch, false, true, false, true, true))
        assertEquals(ProactiveDeliveryMode.SILENT, proactiveMode(watch, true, true, true, true, false))
        assertEquals(ProactiveDeliveryMode.TTS, proactiveMode(phone, false, false, true, false, true))
    }
}
