package com.rumi.hermesvoice.phone.live

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.live.StartupContextReason
import com.rumi.hermesvoice.core.watchlink.WatchReaderLimits
import com.rumi.hermesvoice.phone.MainActivity
import com.rumi.hermesvoice.phone.PhoneApp
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneSelectionMismatchLabTest {
    @Test fun watchSelectionDoesNotUseOrChangeThePhoneSelection() {
        val nonce = InstrumentationRegistry.getArguments().getString("lab_nonce")
        require(nonce != null && Regex("[0-9a-f]{32}").matches(nonce)) { "invalid_lab_nonce" }
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = PhoneApp.from(instrument.targetContext)
        val live = app.live
        val previous = app.selectedConversationId
        val rounds = JSONArray()
        val report = JSONObject().put("lab", "selection-mismatch").put("nonce", nonce).put("rows", 0).put("rounds", rounds)
        val dir = File(app.cacheDir, "selection-mismatch-lab/$nonce")
        check(dir.mkdirs() || dir.isDirectory) { "report_directory" }
        var activity: ActivityScenario<MainActivity>? = null
        try {
            check(!live.active) { "Phone Live must be idle before the lab" }
            check(app.bodyScope() != null) { "Sign in on the Phone before running the lab" }
            val listing = runBlocking {
                withTimeout(55_000) { app.wiring().core.sessions.listConversations(archived = false, adoptMarked = false) }
            }
            // Match the Watch reader's ordering and bounds.
            val rows = listing.filter { !it.owned.archived && !it.stored.archived }
                .sortedByDescending { it.stored.lastActive }.take(WatchReaderLimits.MAX_SESSIONS)
            report.put("rows", rows.size)
            Log.i(TAG, "phone step=list rows=${rows.size}")
            if (rows.size < 2) {
                report.put("status", "inconclusive")
                error("Selection mismatch lab needs at least two conversations")
            }
            check(listing.complete) { "Phone conversation list was incomplete" }
            val settings = app.settings.watchSettings()
            check(settings.phoneLiveEnabled && settings.watchLiveEnabled) { "Enable Phone and Watch Live before running the lab" }
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                instrument.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            }
            activity = ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java))
            val a = rows[1].owned.storedSessionId
            val row0 = rows[0].owned.storedSessionId
            runBlocking {
                withContext(Dispatchers.Main.immediate) {
                    val observer = live.diagnosticObserver
                    val chatReason = AtomicReference<StartupContextReason>()
                    live.diagnosticObserver = { record ->
                        observer?.invoke(record)
                        if (record.startsWith("startup_context ")) {
                            val code = record.substringAfter(" chat_reason=", "").substringBefore(' ')
                            chatReason.set(StartupContextReason.entries.firstOrNull { it.code == code })
                        }
                    }
                    try {
                        app.selectedConversationId = a
                        File(dir, "phone-ready").writeText("ready")
                        Log.i(TAG, "phone step=ready")

                        suspend fun recordCall(origin: VoiceOrigin) {
                            val call = live.callIdentity()
                            val round = rounds.length() + 1
                            val phoneAtStart = app.selectedConversationId
                            val deadline = SystemClock.elapsedRealtime() + 20_000
                            Log.i(TAG, "phone step=call round=$round origin=$origin")
                            val selection = withTimeoutOrNull(20_000) {
                                var admitted = live.selectionAtStart()
                                while (!admitted.first && live.active && live.callIdentity() == call) {
                                    delay(25)
                                    admitted = live.selectionAtStart()
                                }
                                admitted.takeIf { it.first }
                            }
                            val target = selection?.second
                            val reason = chatReason.get() ?: withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
                                while (chatReason.get() == null && live.active && live.callIdentity() == call) delay(25)
                                chatReason.get()
                            } ?: StartupContextReason.TIMEOUT
                            val during = phoneAtStart == a && app.selectedConversationId == a
                            if (live.active && live.callIdentity() == call) live.end(ending = ENDING)
                            val after = app.selectedConversationId == a
                            rounds.put(JSONObject().put("origin", origin.name)
                                .put("call_selected", target != null).put("call_is_phone_A", target == a)
                                .put("call_is_phone_row0", target == row0)
                                .put("phone_selected_is_A_during", during).put("phone_selected_is_A_after", after)
                                .put("chat_reason", reason.code))
                            Log.i(TAG, "phone step=ended round=$round selected=${target != null} chat_reason=${reason.code}")
                            check(selection != null) { "Live selection verification did not finish" }
                        }

                        withTimeout(240_000) {
                            repeat(2) {
                                chatReason.set(null)
                                live.state.first { it.active && it.origin == VoiceOrigin.WATCH }
                                recordCall(VoiceOrigin.WATCH)
                            }
                        }
                        chatReason.set(null)
                        check(live.start(VoiceOrigin.PHONE)) { "Phone Live could not start for round 3" }
                        recordCall(VoiceOrigin.PHONE)
                    } finally {
                        live.diagnosticObserver = observer
                    }
                }
            }
            check(!rounds.getJSONObject(0).getBoolean("call_selected")) { "Round 1 unexpectedly selected a conversation" }
            val second = rounds.getJSONObject(1)
            check(second.getBoolean("call_is_phone_row0") && !second.getBoolean("call_is_phone_A")) { "Round 2 did not select row 0 on Watch" }
            check(rounds.getJSONObject(2).getBoolean("call_is_phone_A")) { "Round 3 did not select row 1 on Phone" }
            check((0 until rounds.length()).all {
                rounds.getJSONObject(it).let { row ->
                    row.getBoolean("phone_selected_is_A_during") && row.getBoolean("phone_selected_is_A_after")
                }
            }) { "The Phone selection changed during the lab" }
        } finally {
            try {
                instrument.runOnMainSync {
                    if (live.active) live.end(ending = ENDING)
                    app.selectedConversationId = previous
                }
                activity?.close()
            } finally {
                File(dir, "phone-report.json").writeText(report.toString())
                Log.i(TAG, "phone step=restored")
            }
        }
    }

    private companion object {
        const val TAG = "HermesVoiceMismatchLab"
        const val ENDING = "Selection mismatch lab ended Live"
    }
}
