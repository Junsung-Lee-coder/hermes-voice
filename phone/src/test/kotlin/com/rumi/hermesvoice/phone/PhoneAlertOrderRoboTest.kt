package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.notify.FinalReply
import com.rumi.hermesvoice.core.notify.FinalReplySource
import com.rumi.hermesvoice.core.notify.ReplyAlertContent
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * The Phone's one alert slot per conversation, filled by finals known by their history row and by direct alerts, through the real
 * application, recovery, store and NotificationManager. Synthetic data only; not installed-device or Wear bridging proof.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1280dp")
class PhoneAlertOrderRoboTest : PhoneNavRoboBase() {
    private val node = "watch-node"
    private val account get() = app.bodyScope()!!
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun allow() = shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    /** An empty conversation this Phone already follows: what a first look finds is history and is never announced. */
    private fun conversationWithoutRows(alias: String): String = titled(alias.replaceFirstChar { it.uppercase() }, alias).also { id ->
        val rows = fake.rows.getValue(id).messages
        synchronized(rows) { rows.clear() }
        assertTrue(runBlocking { app.finalRecovery.observedNewest(app.wiring().core.sessions.history(id), account) })
    }
    private fun identity(id: String, row: Int) = ReceivedConversations.identity(account, id, row.toLong(), "$id-$row")
    private fun shown(id: String) = manager.activeNotifications.filter { it.notification.extras.getString(ReplyAlertContent.EXTRA_SESSION_ID) == id }
    private fun localOnly(id: String) = shown(id).single().notification.flags and Notification.FLAG_LOCAL_ONLY != 0

    /** The conversation's next final arrives as history row [row], for the Watch when [watch]. */
    private fun arrives(id: String, row: Int, watch: Boolean = false, text: String = "answer $row") {
        if (watch) assertTrue(app.received.scoped(account) { expect(id, row.toLong(), node, quiet = false) } == true)
        fake.injectFinalRow(id, text, 100.0 + row, "$id-$row")
        assertTrue(runBlocking { app.finalRecovery.observedNewest(app.wiring().core.sessions.history(id), account) })
        // Intake only records the row. The recovery run is what announces it.
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }
        assertTrue("the recovery run finished", await { done.get() })
        settle()
    }
    private fun watchSays(json: JSONObject) {
        app.finalRecovery.onReceipt(node, json.put("v", 1).put("scope", account).toString().toByteArray())
        settle()
    }
    private fun reply(identity: String, id: String, text: String = "direct answer", uid: String = "") =
        FinalReply(identity, id, VoiceOrigin.PHONE, false, false, FinalReplySource.OWN, text = text, namespace = account, messageUid = uid)
    private fun direct(reply: FinalReply) = runBlocking { app.replyAlerts.deliver(reply) }.also { settle() }

    @Test fun aFinalTheWatchAnnouncesIsNotAlsoBridgedToIt() {
        val id = conversationWithoutRows("bridged")
        arrives(id, 1, watch = true)
        assertFalse("until that Watch has shown one itself, the Phone alert may reach it", localOnly(id))
        watchSays(JSONObject().put("posted", JSONArray().put(identity(id, 1))))
        arrives(id, 2, watch = true)
        assertEquals(identity(id, 2), shown(id).single().replyIdentity)
        assertTrue("the Watch shows its own alert for this answer", localOnly(id))
        val own = conversationWithoutRows("phone-only")
        arrives(own, 1)
        assertFalse("a Phone answer has no Watch alert of its own", localOnly(own))
        watchSays(JSONObject().put("refused", true))
        arrives(id, 3, watch = true)
        assertFalse("that Watch may not show alerts now, so the Phone's reaches it again", localOnly(id))
    }

    @Test fun aRefusedDirectAlertNeverReplacesANewerFinal() {
        val id = conversationWithoutRows("order"); val other = conversationWithoutRows("other")
        arrives(id, 1)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val late = reply("turn-1#final", id); val elsewhere = reply("turn-2#final", other)
        assertFalse(direct(late)); assertFalse(direct(elsewhere))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        arrives(id, 2)
        assertTrue("taken care of: a newer answer is shown", direct(late))
        assertEquals(identity(id, 2), shown(id).single().replyIdentity)
        assertTrue(direct(elsewhere))
        assertEquals("another conversation keeps its own alert", "turn-2#final", shown(other).single().replyIdentity)
    }

    @Test fun oneAnswerAnnouncedDirectlyDoesNotRingAgainAsItsHistoryRow() {
        val id = conversationWithoutRows("once")
        arrives(id, 1)
        assertTrue(direct(reply("turn-1#final", id, "answer 2")))
        assertEquals("turn-1#final", shown(id).single().replyIdentity)
        arrives(id, 2)
        assertEquals("the same alert stays", "turn-1#final", shown(id).single().replyIdentity)
        arrives(id, 3)
        assertEquals("the next answer replaces it", identity(id, 3), shown(id).single().replyIdentity)
    }

    @Test fun oneAnswerAnnouncedByItsHistoryRowDoesNotRingAgainDirectly() {
        val id = conversationWithoutRows("row-first")
        arrives(id, 1); arrives(id, 2)
        assertTrue("the late completion of that answer is taken care of", direct(reply("turn-1#final", id, "answer 2", "$id-2")))
        assertEquals("the same alert stays", identity(id, 2), shown(id).single().replyIdentity)
        assertTrue(direct(reply("turn-2#final", id, "answer 2", "$id-later")))
        assertEquals("another answer with the same words still alerts", "turn-2#final", shown(id).single().replyIdentity)
    }
}
