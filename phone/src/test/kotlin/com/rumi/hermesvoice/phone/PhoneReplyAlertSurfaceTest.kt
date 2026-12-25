package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import com.rumi.hermesvoice.core.notify.PostedReplyAlert.Companion.sessionTag
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.notify.ReplyPreview
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * SCRATCH HARNESS (never packaged): the Phone's notifier and tap-intake seams that exist only with the feature (they need its new
 * types, so this file is not part of the baseline run). The platform notification service is Robolectric's, not a device's.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class PhoneReplyAlertSurfaceTest {
    private lateinit var app: PhoneApp
    private lateinit var manager: NotificationManager

    private val work = "20260101_130000_work0001"
    private val home = "20260101_130000_home0001"

    @Before
    fun setUp() {
        FakeAndroidKeyStore.install()
        app = RuntimeEnvironment.getApplication() as PhoneApp
        manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun shown() = manager.activeNotifications.filter { it.notification.channelId == ReplyAlertContent.CHANNEL_ID }

    @Test fun S01_latestAnswerReplacesOnlyItsConversationAndCanBeRevokedByIdentity() {
        val notifier = ReplyAlertNotifier(app)
        val first = ReplyAlert("turn-1#final", work)
        val next = ReplyAlert("turn-2#final", work)
        val other = ReplyAlert("turn-3#final", home)
        assertTrue(notifier.show(first, ReplyPreview.of("older")))
        val previous = shown().single()
        assertTrue(notifier.show(next, ReplyPreview.of("newer")))
        val latest = shown().single()
        assertEquals(sessionTag(work), latest.tag)
        assertEquals(7, latest.id)
        assertEquals(previous.key, latest.key)
        assertEquals(next.identity, latest.replyIdentity)
        val n = latest.notification
        assertEquals(work, n.extras.getString(ReplyAlertContent.EXTRA_SESSION_ID))
        assertEquals(ReplyAlertContent.TITLE, n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("newer", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("newer", n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertNotEquals(previous.notification.contentIntent, n.contentIntent)
        assertEquals(next.identity.hashCode(), shadowOf(n.contentIntent).requestCode)
        assertEquals(next.identity, shadowOf(n.contentIntent).savedIntent.data?.getQueryParameter("r"))
        assertEquals(0, n.flags and (Notification.FLAG_ONLY_ALERT_ONCE or Notification.FLAG_LOCAL_ONLY))
        assertTrue(notifier.show(other))
        assertEquals(setOf(sessionTag(work), sessionTag(home)), shown().map { it.tag }.toSet())

        val fresh = ReplyAlertNotifier(app)
        assertEquals(0, fresh.cancel(first))
        assertEquals(setOf(next.identity, other.identity), shown().map { it.replyIdentity }.toSet())
        assertEquals(1, fresh.cancel(next))
        assertEquals(other.identity, shown().single().replyIdentity)
        assertEquals(1, fresh.dismissConversation(home))
        assertTrue(shown().isEmpty())
    }

    @Test fun S02_theTapIntentIsExplicitAndBindsTheConversationAndAnswer() {
        val a = ReplyAlertNotifier.openIntent(app, ReplyAlert("turn-1#final", work))
        val b = ReplyAlertNotifier.openIntent(app, ReplyAlert("turn-1#final", home))
        val c = ReplyAlertNotifier.openIntent(app, ReplyAlert("turn-2#final", work))
        assertEquals(MainActivity::class.java.name, a.component?.className)
        assertEquals(ReplyAlertContent.ACTION_OPEN_REPLY, a.action)
        assertEquals(work, a.getStringExtra(ReplyAlertContent.EXTRA_SESSION_ID))
        assertEquals("turn-1#final", a.getStringExtra(ReplyAlertContent.EXTRA_IDENTITY))
        assertNotEquals("the conversation is part of the intent's identity", a.data, b.data)
        assertNotEquals("the answer is part of the intent's identity", a.data, c.data)
    }

    @Test fun S03_aMissingPermissionOrADisabledAppOrChannelShowsNothing() {
        val notifier = ReplyAlertNotifier(app)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(notifier.show(ReplyAlert("turn-1#final", work)))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(notifier.show(ReplyAlert("turn-1#final", work)))
        shadowOf(manager).setNotificationsEnabled(true)
        manager.deleteNotificationChannel(ReplyAlertContent.CHANNEL_ID)
        manager.createNotificationChannel(NotificationChannel(ReplyAlertContent.CHANNEL_ID, ReplyAlertContent.CHANNEL_NAME, NotificationManager.IMPORTANCE_NONE))
        assertFalse(notifier.show(ReplyAlert("turn-1#final", work)))
        assertTrue(shown().isEmpty())
    }

    @Test fun S04_thePermissionIsAskedOnceAndOnlyWhileMissing() {
        assertFalse("granted: never asked", app.askReplyAlertsOnce())
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(app.askReplyAlertsOnce())
        assertFalse("asked once only", app.askReplyAlertsOnce())
    }

    @Test fun S05_aTapBeforeSignInIsKeptForTheScreenAndNotLost() {
        val tap = Intent(app, MainActivity::class.java).setAction(ReplyAlertContent.ACTION_OPEN_REPLY)
            .putExtra(ReplyAlertContent.EXTRA_SESSION_ID, work)
        val controller = Robolectric.buildActivity(MainActivity::class.java, tap).create()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals("kept until a signed-in screen opens it", work, app.pendingOpen.value)
        controller.destroy()
    }
}
