package com.rumi.hermesvoice.watch

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.diag.DiagCause
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnStage
import com.rumi.hermesvoice.core.watchlink.TurnStateMessage
import com.rumi.hermesvoice.core.watchlink.VoiceOutcomeText
import com.rumi.hermesvoice.core.watchlink.WatchPhase
import com.rumi.hermesvoice.lab.J96Lab
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the Phone says of a request refused while Hermes restarts, and of one Hermes may already have, as the installed Watch app draws it:
 * the wording the Phone makes, its wire form, the real [WatchApp] and [WatchActivity] on this screen. Every character must be laid out and
 * inside the round screen, while the state is owed and after it was shown. No Phone is needed and nothing is recorded or sent.
 */
@RunWith(AndroidJUnit4::class)
class J97WatchNoticeLabTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val app = J96Lab.context.applicationContext as WatchApp
    /** `-e notice_shots true` (own emulators only): also in a synthetic conversation, and a picture of each screen in the app's cache. */
    private val shots = arguments.getString("notice_shots") == "true"

    private val restarting = VoiceOutcomeText.describe(VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, "refused")
        .apply { diagCause = DiagCause.GATEWAY_UNAVAILABLE })
    private val uncertain = VoiceOutcomeText.describe(VoiceTurnOutcome.NotDelivered(VoiceTurnStage.DELIVERING, "lost", possiblySent = true))

    @Test fun phoneRefusalIsShown() {
        assertEquals("Not sent: Hermes is restarting or updating. Say it again in a few minutes", restarting)
        assertEquals("Acceptance uncertain: check the conversation. Do not retry this request", uncertain)
        for (permission in listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
            instrument.uiAutomation.grantRuntimePermission(app.packageName, permission)
        instrument.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        // The offline lab's runner holds the application's start back; the activity needs it.
        if (arguments.getString("hv_offline_lab") == "true") J96Lab.onMain { app.onCreate() }
        val activity = instrument.startActivitySync(Intent(app, WatchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as WatchActivity
        val seen = JSONArray()
        try {
            J96Lab.onMain { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            for ((name, text) in listOf("restarting" to restarting, "uncertain" to uncertain)) {
                val sent = TurnStateMessage("lab-$name-${J96Lab.nonce.take(8)}", "failed", text, true)
                val got = checkNotNull(TurnStateMessage.decode(sent.encode()))
                assertEquals(sent, got)
                J96Lab.onMain { app.onPhoneState(got, "lab-phone") }
                until("$name is drawn") { drawn(activity)?.optString("text") == text }
                until("$name counts as shown") { app.owedFailure.value == null }
                seen.put(look(activity, name, "list"))
            }
            if (shots) {
                J96Lab.onMain { app.seedReaderForQa(6, 6); app.selectSession("qa-fixture-1") }
                until("the conversation is open") { app.reader.value.selectedHistory != null }
                seen.put(look(activity, "uncertain", "conversation"))
            }
            assertEquals("nothing is recorded or sent", WatchPhase.IDLE, app.talk.value.phase)
            assertNull(app.talk.value.turnId)
        } finally {
            val metrics = app.resources.displayMetrics
            J96Lab.record("notice", JSONObject().put("notices", seen).put("screen_px", metrics.widthPixels).put("density", metrics.density.toDouble())
                .put("font_scale", app.resources.configuration.fontScale.toDouble()).put("round", app.resources.configuration.isScreenRound))
            J96Lab.onMain { activity.finish() }
        }
        assertEquals(if (shots) 3 else 2, seen.length())
        for (i in 0 until seen.length()) seen.getJSONObject(i).let {
            assertEquals("cut: $it", it.getString("text"), it.getString("shown"))
            assertFalse("a line is dropped: $it", it.getBoolean("overflow"))
            assertEquals("past the edge of the screen: $it", "", it.getString("outside"))
        }
    }

    private fun until(what: String, ready: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 20_000
        while (!ready()) { check(SystemClock.elapsedRealtime() < end) { "timed out: $what" }; SystemClock.sleep(50) }
    }

    private fun look(activity: WatchActivity, name: String, screen: String): JSONObject {
        SystemClock.sleep(700)
        if (shots) File(app.cacheDir, "notice-$name-$screen.png").outputStream().use { instrument.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
        return checkNotNull(drawn(activity)).put("notice", name).put("screen", screen)
    }

    /** The status line as it is on screen now: its text, what of it is laid out, and the characters that are not wholly inside the screen. */
    private fun drawn(activity: WatchActivity): JSONObject? {
        var found: JSONObject? = null
        J96Lab.onMain {
            val root = composeRoot(activity.window.decorView) ?: return@onMain
            val node = find((root as RootForTest).semanticsOwner.unmergedRootSemanticsNode) ?: return@onMain
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val layout = layouts.single()
            val text = layout.layoutInput.text.text
            val at = IntArray(2).also(root::getLocationOnScreen).let { Offset(it[0].toFloat(), it[1].toFloat()) } + node.positionInRoot
            val metrics = app.resources.displayMetrics
            val center = Offset(metrics.widthPixels / 2f, metrics.heightPixels / 2f)
            val radius = metrics.widthPixels / 2f
            val shown = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true).coerceAtMost(text.length)
            var clearance = Float.MAX_VALUE
            val outside = StringBuilder()
            for (i in 0 until shown) {
                if (text[i].isWhitespace()) continue
                val box = layout.getBoundingBox(i).translate(at)
                val left = listOf(box.topLeft, box.topRight, box.bottomLeft, box.bottomRight).minOf { radius - (it - center).getDistance() }
                clearance = minOf(clearance, left)
                if (left < 0) outside.append(text[i])
            }
            found = JSONObject().put("text", text).put("shown", text.take(shown)).put("overflow", layout.hasVisualOverflow)
                .put("lines", JSONArray((0 until layout.lineCount).map { text.substring(layout.getLineStart(it), layout.getLineEnd(it, visibleEnd = true)) }))
                .put("outside", outside.toString()).put("edge_clearance_px", clearance.toDouble())
                .put("top_px", at.y.toDouble()).put("bottom_px", (at.y + layout.size.height).toDouble()).put("width_px", layout.size.width)
        }
        return found
    }

    private fun composeRoot(view: View): View? = if (view is RootForTest) view else (view as? ViewGroup)?.let { group ->
        (0 until group.childCount).firstNotNullOfOrNull { composeRoot(group.getChildAt(it)) }
    }

    private fun find(node: SemanticsNode): SemanticsNode? =
        if (node.config.getOrNull(SemanticsProperties.TestTag) == "talk_status") node else node.children.firstNotNullOfOrNull(::find)
}
