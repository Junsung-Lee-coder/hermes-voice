package com.rumi.hermesvoice.watch

import android.content.Intent
import android.util.Log
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.live.FixedReader
import com.rumi.hermesvoice.core.watchlink.LoadStatus
import com.rumi.hermesvoice.core.watchlink.ReaderSurface
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WatchSelectionMismatchLabTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun startsLiveWithTheWatchSelectionAfterUsingTheRoutingReader() {
        val nonce = InstrumentationRegistry.getArguments().getString("lab_nonce")
        require(nonce != null && Regex("[0-9a-f]{32}").matches(nonce)) { "invalid_lab_nonce" }
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = WatchApp.from(instrument.targetContext)
        val rounds = JSONArray()
        val report = JSONObject().put("lab", "selection-mismatch").put("nonce", nonce).put("rounds", rounds)
        val priorReader = app.reader.value
        var priorFixture = false
        var activity: ActivityScenario<WatchActivity>? = null
        instrument.runOnMainSync {
            priorFixture = app.voice.wake.qaFixtureRecognizer
            app.voice.wake.qaFixtureRecognizer = true
        }
        try {
            check(!app.live.state.value.active && !app.live.state.value.pending) { "Watch Live must be idle before the lab" }
            instrument.runOnMainSync { app.openSelector() }
            val scenario = ActivityScenario.launch<WatchActivity>(Intent(app, WatchActivity::class.java))
            activity = scenario
            scenario.onActivity { app.refreshSessionTitlesOnResume() }
            compose.waitUntil(timeoutMillis = 45_000) {
                val reader = app.reader.value
                reader.surface == ReaderSurface.SESSIONS && reader.sessions.status == LoadStatus.READY &&
                    reader.sessions.pendingReqId == null && reader.sessions.rows.isNotEmpty()
            }
            val first = app.reader.value.sessions.rows.first()
            check(app.settings.value.watchLiveEnabled) { "Enable Watch Live before running the lab" }
            Log.i(TAG, "watch step=list_ready")

            fun tap(tag: String) {
                compose.onNodeWithTag("session_list").performScrollToNode(hasTestTag(tag))
                compose.onNodeWithTag(tag).performClick()
            }
            fun selectFirst() {
                tap("session_${first.alias}")
                compose.waitUntil(timeoutMillis = 10_000) {
                    app.reader.value.surface == ReaderSurface.CHAT && app.reader.value.selectedSessionId == first.id
                }
            }
            fun backToList() {
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                check(app.reader.value.surface == ReaderSurface.SESSIONS) { "Watch did not return to the list" }
            }
            fun runRound() {
                val round = rounds.length() + 1
                val selected = app.reader.value.selectedSessionId != null
                var started = false
                var endedByPhone = false
                try {
                    Log.i(TAG, "watch step=start round=$round selected=$selected")
                    scenario.onActivity {
                        check(app.voice.onTalkPressed()) { "Watch Talk needs microphone permission" }
                    }
                    try {
                        compose.waitUntil(timeoutMillis = 60_000) {
                            val live = app.live.state.value
                            started = started || live.active
                            endedByPhone = !live.active && !live.pending && live.status.startsWith(PHONE_ENDING)
                            endedByPhone
                        }
                    } catch (_: ComposeTimeoutException) {
                        scenario.onActivity { app.live.hangup() }
                    }
                } finally {
                    rounds.put(JSONObject().put("selected_before_start", selected).put("live_started", started)
                        .put("ended_by_phone", endedByPhone))
                    Log.i(TAG, "watch step=ended round=$round active_observed=$started ended_by_phone=$endedByPhone")
                }
            }

            selectFirst()
            backToList()
            tap("session_fixed_routing")
            check(app.reader.value.fixed?.kind == FixedReader.ROUTING) { "Routing record did not open" }
            backToList()
            runRound()
            selectFirst()
            runRound()

            check(!rounds.getJSONObject(0).getBoolean("selected_before_start")) { "Round 1 did not clear the Watch selection" }
            check(rounds.getJSONObject(1).getBoolean("selected_before_start")) { "Round 2 did not select row 0 on Watch" }
            check((0 until rounds.length()).all {
                rounds.getJSONObject(it).let { row -> row.getBoolean("live_started") && row.getBoolean("ended_by_phone") }
            }) { "A Watch call did not start and end from the Phone within 60 seconds" }
        } finally {
            try {
                instrument.runOnMainSync {
                    try {
                        if (app.live.state.value.active || app.live.state.value.pending) app.live.end()
                        app.openSelector()
                        val previous = priorReader.selectedSessionId
                        if (previous != null) {
                            app.selectSession(previous)
                            if (priorReader.surface == ReaderSurface.SESSIONS) app.openSelector()
                        } else if (app.reader.value.selectedSessionId != null || priorReader.fixed != null) {
                            app.openFixedReader(priorReader.fixed?.kind ?: FixedReader.ROUTING)
                            if (priorReader.fixed == null) app.closeFixedReader()
                        }
                    } finally {
                        app.voice.wake.qaFixtureRecognizer = priorFixture
                    }
                }
                activity?.close()
            } finally {
                val dir = File(app.cacheDir, "selection-mismatch-lab/$nonce")
                check(dir.mkdirs() || dir.isDirectory) { "report_directory" }
                File(dir, "watch-report.json").writeText(report.toString())
                Log.i(TAG, "watch step=restored")
            }
        }
    }

    private companion object {
        const val TAG = "HermesVoiceMismatchLab"
        const val PHONE_ENDING = "Selection mismatch lab ended Live"
    }
}
