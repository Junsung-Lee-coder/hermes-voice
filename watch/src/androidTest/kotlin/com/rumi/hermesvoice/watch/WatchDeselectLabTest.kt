package com.rumi.hermesvoice.watch

import android.content.Intent
import android.util.Log
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderSessionsState
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WatchDeselectLabTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun fixedEntriesClearTheWatchSelection() {
        val nonce = InstrumentationRegistry.getArguments().getString("lab_nonce")
        require(nonce != null && Regex("[0-9a-f]{32}").matches(nonce)) { "invalid_lab_nonce" }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = WatchApp.from(instrumentation.targetContext)
        val steps = JSONArray()
        var rows = 0
        val liveBefore = app.live.state.value.active
        var priorFixture = false
        instrumentation.runOnMainSync {
            // Even with Watch wake enabled, resuming the activity must not open a platform recognizer.
            priorFixture = app.voice.wake.qaFixtureRecognizer
            app.voice.wake.qaFixtureRecognizer = true
            app.openSelector()
        }

        var scenario: ActivityScenario<WatchActivity>? = null
        try {
            // A plain launch grants no launcher authority to start a background voice session.
            val activity = ActivityScenario.launch<WatchActivity>(Intent(app, WatchActivity::class.java))
            scenario = activity
            val list = waitForRows(app)
            rows = list.rows.size
            val first = list.rows.first()
            val firstTag = "session_${first.alias}"

            fun selectFirst() {
                tapChip(firstTag)
                compose.waitUntil(timeoutMillis = 10_000) { app.reader.value.surface == ReaderSurface.CHAT }
                check(app.reader.value.selectedSessionId == first.id)
            }

            fun backToList() {
                activity.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                check(app.reader.value.surface == ReaderSurface.SESSIONS)
            }

            fun openFixed(kind: FixedReader) {
                tapChip("session_fixed_${kind.wire}")
                val state = app.reader.value
                check(state.surface == ReaderSurface.FIXED && state.fixed?.kind == kind)
                check(state.selectedSessionId == null)
            }

            step(steps, "select_and_back") {
                selectFirst()
                backToList()
                check(app.reader.value.selectedSessionId == first.id)
            }
            step(steps, "routing_clears") {
                openFixed(FixedReader.ROUTING)
                var settled: LoadStatus? = null
                compose.waitUntil(timeoutMillis = 20_000) {
                    val status = app.reader.value.fixed?.history?.status
                    settled = status?.takeIf { it == LoadStatus.READY || it == LoadStatus.ERROR }
                    settled != null
                }
                put("fixed_status", checkNotNull(settled).name)
                backToList()
                check(app.reader.value.selectedSessionId == null)
            }
            step(steps, "left_swipe") {
                compose.onNodeWithTag("reader_root").performTouchInput { swipeLeft(durationMillis = 300) }
                compose.waitForIdle()
                val state = app.reader.value
                check(state.surface == ReaderSurface.SESSIONS && state.selectedSessionId == null)
            }
            step(steps, "reselect_and_back") {
                selectFirst()
                backToList()
                check(app.reader.value.selectedSessionId == first.id)
            }
            step(steps, "live_clears") {
                openFixed(FixedReader.LIVE)
                backToList()
                check(app.reader.value.selectedSessionId == null)
            }
            step(steps, "reselect") {
                selectFirst()
            }
            step(steps, "finish_unselected") {
                backToList()
                openFixed(FixedReader.ROUTING)
                backToList()
                check(app.reader.value.selectedSessionId == null)
            }
        } finally {
            val liveAfter = app.live.state.value.active
            try {
                scenario?.close()
            } finally {
                instrumentation.runOnMainSync { app.voice.wake.qaFixtureRecognizer = priorFixture }
                val dir = File(app.cacheDir, "watch-deselect-lab/$nonce")
                check(dir.mkdirs() || dir.isDirectory) { "report_directory" }
                File(dir, "report.json").writeText(JSONObject()
                    .put("lab", "watch-deselect")
                    .put("nonce", nonce)
                    .put("rows", rows)
                    .put("steps", steps)
                    .put("live_active_before", liveBefore)
                    .put("live_active_after", liveAfter)
                    .toString())
            }
        }
    }

    private fun waitForRows(app: WatchApp): ReaderSessionsState {
        var ready: ReaderSessionsState? = null
        try {
            compose.waitUntil(timeoutMillis = 45_000) {
                val state = app.reader.value
                ready = state.sessions.takeIf {
                    state.surface == ReaderSurface.SESSIONS && it.status == LoadStatus.READY && it.rows.isNotEmpty()
                }
                ready != null
            }
        } catch (_: ComposeTimeoutException) {
            throw AssertionError("no_rows")
        }
        return checkNotNull(ready)
    }

    private fun tapChip(tag: String) {
        compose.onNodeWithTag("session_list").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
    }

    private fun step(steps: JSONArray, name: String, action: JSONObject.() -> Unit) {
        val entry = JSONObject().put("step", name).put("fixed_status", JSONObject.NULL)
        val ok = runCatching { entry.action() }.isSuccess
        steps.put(entry.put("ok", ok))
        Log.i("HermesVoiceDeselectLab", "deselect lab step=$name ok=$ok")
        if (!ok) throw AssertionError(name)
    }
}
