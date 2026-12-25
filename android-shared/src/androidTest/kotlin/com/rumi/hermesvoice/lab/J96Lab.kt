package com.rumi.hermesvoice.lab

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.notify.*
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*

internal object J96Lab {
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    val context: Context get() = instrument.targetContext
    val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("lab_nonce"))
        .also { require(it.matches(Regex("[0-9a-f]{32}"))) }
    val prefix = "j96-$nonce"
    val manager: NotificationManager get() = checkNotNull(context.getSystemService(NotificationManager::class.java))

    // Report the target PID before the first assertion, including on a failed Watch run.
    init { record("start", JSONObject()) }

    fun record(step: String, data: JSONObject) {
        val pid = Process.myPid()
        Log.i("HermesVoiceJ96", "step=$step nonce=$nonce pid=$pid")
        instrument.sendStatus(2, Bundle().apply {
            putString("j96", data.put("step", step).put("pid", pid).put("nonce", nonce).toString())
        })
    }

    fun onMain(block: () -> Unit) {
        // Propagate assertion failures to JUnit instead of crashing the application's main looper.
        val task = FutureTask(block, Unit)
        instrument.runOnMainSync(task)
        task.get()
    }

    fun requireReplyChannels() {
        check(manager.areNotificationsEnabled()) { "App notifications disabled" }
        for (id in listOf(ReplyAlertContent.CHANNEL_ID, ReplyAlertContent.QUIET_CHANNEL_ID)) {
            val channel = checkNotNull(manager.getNotificationChannel(id)) { "Missing notification channel $id" }
            check(channel.importance != NotificationManager.IMPORTANCE_NONE) { "Blocked notification channel $id" }
        }
    }

    fun active() = manager.activeNotifications.filter { it.packageName == context.packageName }

    // notify/cancel go through system_server. Wait for the requested state, never assume synchronous delivery.
    fun await(label: String, ready: (List<StatusBarNotification>) -> Boolean): List<StatusBarNotification> {
        val until = SystemClock.elapsedRealtime() + 8000
        do {
            val rows = active()
            if (ready(rows)) return rows
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < until)
        error("Notification state timed out ($label)")
    }

    /** Sample while both replies are still posted. Never export system dumps, unrelated keys, or text. */
    fun notificationSummary(rows: List<StatusBarNotification>): JSONArray {
        val summary = JSONArray()
        val remaining = rows.associateBy { it.key }.toMutableMap()
        val fd = instrument.uiAutomation.executeShellCommand("dumpsys notification")
        ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().useLines { lines ->
            for (line in lines) {
                if (!line.contains("NotificationRecord(") || !line.contains("pkg=${context.packageName} ")) continue
                val key = remaining.keys.firstOrNull { line.contains("key=$it") } ?: continue
                val row = remaining.remove(key)!!
                summary.put(JSONObject().put("key", key).put("id", row.id).put("channel", row.notification.channelId))
            }
        }
        return summary
    }
}

/** A J95 installation is simulated by seeding its identity tags, session extras and immutable tap intents. */
internal fun exerciseReplyAlerts(
    notifier: ReplyAlertPort,
    revoke: (ReplyAlert) -> Int,
    open: (Context, ReplyAlert) -> Intent,
    icon: Int,
    watch: Boolean,
    proactive: (String) -> Boolean,
) = with(J96Lab) {
    val a = "$prefix-a"
    val b = "$prefix-b"
    val old = listOf(ReplyAlert("$prefix-old1#final", a), ReplyAlert("$prefix-old2#final", a),
        ReplyAlert("$prefix-old3#final", b))
    val first = ReplyAlert("$prefix-first#final", a)
    val second = ReplyAlert("$prefix-second#final", a)
    val other = ReplyAlert("$prefix-other#final", b)
    val normal = ReplyAlertContent.CHANNEL_ID
    val quiet = ReplyAlertContent.QUIET_CHANNEL_ID
    val proactiveTag = "$prefix#proactive"
    val controls = setOf("$prefix-live" to 48, "$prefix-resident" to 49, proactiveTag to if (watch) 7 else 50)
    val replies = old + listOf(first, second, other)
    val owned = controls + old.map { it.identity to 7 } + listOf("reply/$a" to 7, "reply/$b" to 7)
    fun key(row: StatusBarNotification) = row.tag to row.id
    fun mine(row: StatusBarNotification) = row.tag.orEmpty().contains(prefix) ||
        row.notification.extras.getString(ReplyAlertContent.EXTRA_SESSION_ID) in listOf(a, b)
    fun existing(alert: ReplyAlert) = PendingIntent.getActivity(context, alert.identity.hashCode(), open(context, alert),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
    fun show(alert: ReplyAlert, text: String, silent: Boolean, expected: Set<Pair<String, Int>>): StatusBarNotification {
        assertTrue(notifier.show(alert, ReplyPreview.of(text), silent))
        val rows = await("replace $text") { all ->
            val current = all.filter(::mine)
            current.size == expected.size && current.map(::key).toSet() == expected &&
                current.any { it.tag == "reply/${alert.storedSessionId}" &&
                    it.notification.extras.getString(ReplyAlertContent.EXTRA_IDENTITY) == alert.identity &&
                    it.notification.channelId == if (silent) quiet else normal }
        }
        return rows.single { it.tag == "reply/${alert.storedSessionId}" && it.id == 7 }.also {
            assertEquals(alert.storedSessionId, it.notification.extras.getString(ReplyAlertContent.EXTRA_SESSION_ID))
            assertEquals(existing(alert), checkNotNull(it.notification.contentIntent))
            assertEquals(if (watch) ReplyAlertContent.BODY else text,
                it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(watch, (it.notification.flags and Notification.FLAG_LOCAL_ONLY) != 0)
            assertTrue(it.notification.actions.isNullOrEmpty())
        }
    }
    try {
        requireReplyChannels()
        old.forEachIndexed { index, alert ->
            val tap = PendingIntent.getActivity(context, alert.identity.hashCode(), open(context, alert),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(alert.identity, 7, Notification.Builder(context, if (index == 1) quiet else normal)
                .setSmallIcon(icon).setContentTitle(ReplyAlertContent.TITLE).setContentText(ReplyAlertContent.BODY)
                .setLocalOnly(watch).setContentIntent(tap).addExtras(Bundle().apply {
                    putString(ReplyAlertContent.EXTRA_SESSION_ID, alert.storedSessionId)
                }).build())
        }
        // Simulation of already-running Live services. Use distinct tags to leave real residents alone.
        for ((tag, id) in controls) if (tag != proactiveTag) {
            manager.notify(tag, id, Notification.Builder(context, quiet).setSmallIcon(icon)
                .setContentText("Synthetic resident $id").setOngoing(true).build())
        }
        assertTrue(proactive(proactiveTag))
        val seeded = await("legacy stack") { all ->
            all.filter(::mine).map(::key).toSet() == controls + old.map { it.identity to 7 }
        }
        fun controlsIn(rows: List<StatusBarNotification>) = rows.filter { key(it) in controls }
            .associate { it.key to it.postTime }
        val before = controlsIn(seeded)
        val aOnly = controls + ("reply/$a" to 7) + (old.last().identity to 7)
        val both = controls + ("reply/$a" to 7) + ("reply/$b" to 7)
        val update1 = show(first, "Update 1", false, aOnly)
        val update2 = show(second, "Update 2", true, aOnly)
        assertEquals(update1.key, update2.key)
        assertNotEquals(update1.notification.contentIntent, update2.notification.contentIntent)
        assertEquals(0, revoke(first))
        // Wait for a later post to reach system_server without re-posting A.
        val bFinal = show(other, "Session B", false, both)
        val final = active().filter(::mine)
        assertEquals(both, final.map(::key).toSet())
        assertEquals(both.size, final.size)
        assertEquals(before, controlsIn(final))
        val aFinal = final.single { it.key == update2.key }
        assertEquals(update2.postTime, aFinal.postTime)
        assertEquals(second.identity, aFinal.notification.extras.getString(ReplyAlertContent.EXTRA_IDENTITY))
        val summary = notificationSummary(listOf(aFinal, bFinal))
        record("alerts", JSONObject().put("notifications", summary))
        assertEquals("missing reply keys in dumpsys notification", 2, summary.length())
    } finally {
        owned.forEach { (tag, id) -> manager.cancel(tag, id) }
        active().filter(::mine).forEach { manager.cancel(it.tag, it.id) }
        await("cleanup") { rows -> rows.none(::mine) }
        replies.forEach { existing(it)?.cancel() }
    }
    Unit
}
