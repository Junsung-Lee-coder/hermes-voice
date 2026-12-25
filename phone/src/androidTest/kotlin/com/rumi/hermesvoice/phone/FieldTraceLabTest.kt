package com.rumi.hermesvoice.phone

import android.content.Context
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.HermesPlaybackException
import com.rumi.hermesvoice.core.SpokenAudio
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.diag.DiagPseudonyms
import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.watchlink.PrivateWatchStatus
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchPlaybackSink
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/** Two ordinary reply frames, with no voice turn, microphone, dashboard request or Live session. */
@RunWith(AndroidJUnit4::class)
class FieldTraceLabTest {
    @Test fun playedThenPrivate() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = PhoneApp.from(instrumentation.targetContext)
        val nonce = InstrumentationRegistry.getArguments().getString("lab_nonce")
        require(nonce != null && nonce.matches(Regex("[0-9a-f]{32}"))) { "invalid lab nonce" }
        val first = cue()
        val second = cue()
        val report = JSONObject().put("nonce", nonce).put("start_ms", System.currentTimeMillis())
            .put("turn1", DiagPseudonyms.stable(first.turnId)).put("turn2", DiagPseudonyms.stable(second.turnId))
        try {
            val trace = checkNotNull(FieldTrace.current) { "Debug field trace unavailable" }
            // A dev build can start profile prefetch when wiring a signed-in Phone. Do not initiate it.
            check(!BuildConfig.LIVE_PROFILE_DEV || app.bodyScope() == null) { "Build with --no-live-profile" }
            val prefs = app.getSharedPreferences(AppSettings.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val previous = prefs.getString(AppSettings.KEY_DASHBOARD_URL, null)
            val blank = previous.isNullOrBlank()
            try {
                // wiring() and the PLAYED listener both parse the URL even for an offline, unconfigured install.
                if (blank) app.settings.dashboardUrl = "https://field-trace.invalid"
                runBlocking {
                    val node = reachableWatch(app)
                    val sink = WatchPlaybackSink(DataLayerWatchTransport(app, node), app.wiring().core.watchAcks,
                        ackTimeoutMs = { 60_000L }, diag = app.diagnostics.log)
                    val tone = tone()
                    try {
                        // No Watch UI or ready message is required. The channel can cold-start the listener.
                        var played = false
                        withTimeout(90_000) { sink.playConfirmed(tone, first) { played = true } }
                        check(played) { "Missing successful playback callback" }
                        report.put("on_revision", publishAndConfirm(app, true))
                        try {
                            withTimeout(90_000) { sink.play(tone, second) }
                            error("Private clip succeeded")
                        } catch (failure: HermesPlaybackException) {
                            check(failure.message == "watch playback failed: private_headset") { "Wrong refusal" }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            report.put("off_revision", publishAndConfirm(app, false))
                        }
                        app.diagnostics.journal.flushNow()
                        // Queue a barrier behind all observations and the normal background sync.
                        val drained = CompletableDeferred<Unit>()
                        trace.background()
                        trace.submit { drained.complete(Unit) }
                        withTimeout(10_000) { drained.await() }
                    }
                }
            } finally {
                if (blank) check(prefs.edit().putString(AppSettings.KEY_DASHBOARD_URL, previous).commit())
            }
        } finally {
            report.put("end_ms", System.currentTimeMillis())
            instrumentation.sendStatus(2, Bundle().apply { putString("fieldtrace", report.toString()) })
        }
    }

    private suspend fun reachableWatch(app: PhoneApp): String {
        val client = Wearable.getCapabilityClient(app)
        return withTimeout(60_000) {
            var node: String? = null
            while (node == null) {
                val nodes = try {
                    client.getCapability(WatchLinkPaths.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE).await().nodes
                } catch (_: ApiException) {
                    delay(500)
                    continue
                }
                check(nodes.size <= 1) { "Ambiguous Watch target" }
                node = nodes.singleOrNull()?.id
                if (node == null) delay(500)
            }
            node
        }
    }

    private suspend fun publishAndConfirm(app: PhoneApp, active: Boolean): Long {
        // Same snapshot, ledger and publisher as PrivateAudioHub.report(), without changing headset policy.
        val snapshot = app.settings.savePrivateAudio(active)
        val ledger = app.privateAudio.ledger
        ledger.published(snapshot.revision, active)
        flushPhoneLabSettings(app, if (active) "on" else "off")
        val segment = File(app.noBackupFilesDir, "field-trace/trace-0.jsonl")
        // The ledger deliberately never confirms OFF. Observe the production listener's revisioned receipt
        // for both states, without registering a competing Wear listener. Reoffer on a lost receipt.
        repeat(3) {
            val received = withTimeoutOrNull(15_000) {
                try {
                    WatchSettingsSync.publish(app, snapshot)
                } catch (_: ApiException) {
                    delay(1_000)
                    return@withTimeoutOrNull false
                }
                while (!hasReceipt(segment, snapshot.revision, active)) delay(250)
                true
            }
            if (received == true) {
                check(ledger.status() == if (active) PrivateWatchStatus.CONFIRMED else PrivateWatchStatus.NOT_ACTIVE)
                return snapshot.revision
            }
        }
        error("Watch settings receipt timed out (private=$active)")
    }

    private fun hasReceipt(segment: File, revision: Long, active: Boolean): Boolean =
        segment.isFile && segment.useLines { lines ->
            lines.any { line ->
                if (!line.contains("private_receipt")) return@any false
                // An append in progress may leave an incomplete last line until our next poll.
                val row = runCatching { JSONObject(line) }.getOrNull() ?: return@any false
                row.optString("ev") == "private_receipt" && row.optLong("revision") == revision &&
                    row.opt("value") == active && row.opt("confirmed") == active
            }
        }

    private fun cue() = PlaybackCue(UUID.randomUUID().toString(), VoiceOrigin.PHONE, SpokenRole.FINAL,
        sequence = 1, text = "", device = VoiceOrigin.WATCH)

    private fun tone(): SpokenAudio {
        val rate = 16_000
        val frames = rate * 2 / 5
        val data = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { i ->
            val envelope = minOf(i, frames - 1 - i, 160) / 160.0
            data.putShort((3_000 * envelope * sin(2 * PI * 440 * i / rate)).toInt().toShort())
        }
        return SpokenAudio(data.array(), "audio/wav")
    }
}
