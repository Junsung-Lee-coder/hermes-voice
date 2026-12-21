package com.rumi.hermesvoice.watch

import android.os.Looper
import com.rumi.hermesvoice.core.wake.ContinuousWakePolicy
import com.rumi.hermesvoice.core.wake.WakeClaimMessage
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * R146 on R37's actual application owner, coordinator, notification Stop, armed wake session and claim admission (reflection reads
 * only that existing test fixture's leaves, as WatchLiveSuccessorR144RoboTest does; no production state is rewritten).
 *
 * S01/S02 are F4 producers: they print the Watch's ACTUAL v1 Start and End control bytes for the paired Phone consumer
 * (PhoneWatchStopWorkR146RoboTest) as R146_WATCH_CONTROLS_<CASE>_BASE64, exported unchanged by the native runner. S01 asserts only
 * that Stop ends the Watch media; the serialization itself is the restored v44 T40/W02 contract and the Phone consumer's.
 * F7 is the missing stable-OFF ingress: a later wake phrase after OFF revoked an accepted Live handoff must reach ordinary legacy
 * capture through the real window/claim/handoff, not only a manual PTT. Synthetic recognizer, Phone and media leaves.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchStopAndWakeR146RoboTest {
    private class Setup(message: String) : IllegalStateException(message)
    private lateinit var f: WatchLiveTransitionWakeR37RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(name: String): T = f.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(f) as T
    private fun call(name: String) { f.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(f) }
    private val app: WatchApp get() = field("app")
    private val sent: ConcurrentLinkedQueue<Pair<String, ByteArray>> get() = field("sent")
    @Before fun setup() { f = WatchLiveTransitionWakeR37RoboTest(); f.setup() }
    @After fun cleanup() { f.cleanup() }
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun await(done: () -> Boolean): Boolean {
        val end = System.nanoTime() + 8_000_000_000L
        while (!done() && System.nanoTime() < end) { idle(20); Thread.sleep(10) }
        return done()
    }
    /** The Watch's actual v1 control packets of [op], as sent to the Data Layer, in send order. */
    private fun controls(op: String): List<ByteArray> = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }.map { it.second }.filter { bytes ->
        runCatching { JSONObject(String(bytes, Charsets.UTF_8)).let { it.optInt("v") == 1 && it.optString("op") == op } }.getOrDefault(false)
    }
    private fun json(bytes: ByteArray) = JSONObject(String(bytes, Charsets.UTF_8))
    private fun emit(case: String, start: ByteArray, end: ByteArray) {
        val (scope, files) = R146ProducerScope.digest() // R146 R2: the exact byte scope this capture came from, checked by its consumer
        val j = JSONObject().put("schema", "r146-watch-controls/1").put("case", case)
            .put("start", Base64.getEncoder().encodeToString(start)).put("end", Base64.getEncoder().encodeToString(end))
            .put("producer", JSONObject().put("scope_sha256", scope).put("scope_files", files).put("class", javaClass.name))
        println("R146_WATCH_CONTROLS_" + case.uppercase() + "_BASE64=" + Base64.getEncoder().encodeToString(j.toString().toByteArray(Charsets.UTF_8)))
    }
    private fun activeCall(): ByteArray {
        call("show"); call("hold"); call("openMedia")
        return controls("start").singleOrNull() ?: throw Setup("one actual Start expected")
    }

    @Test fun S01_notificationStopOfAnActiveCallRecordsItsActualControlBytes() {
        val start = activeCall()
        call("notificationStop"); idle()
        if (!await { controls("end").isNotEmpty() }) throw Setup("notification Stop sent no End")
        val end = controls("end").single()
        if (json(end).getString("id") != json(start).getString("id")) throw Setup("End is not this control's")
        emit("stop", start, end)
        assertFalse("the Stop ends this Watch's media", app.live.state.value.active || app.live.state.value.inputActive)
        assertFalse(app.voice.wake.wake.listening)
    }

    @Test fun S02_watchLiveOffOfAnActiveCallRecordsItsActualControlBytesAndRevokes() {
        val start = activeCall()
        val settings = app.settings.value
        app.applySettings(settings.copy(watchLiveEnabled = false, revision = settings.revision + 1).toJson()); idle()
        if (!await { controls("end").isNotEmpty() }) throw Setup("Live OFF sent no End")
        val end = controls("end").single()
        if (json(end).getString("id") != json(start).getString("id")) throw Setup("End is not this control's")
        emit("off", start, end)
        assertFalse("Live OFF serializes the revoking End, never a work-preserving hang-up", json(end).optBoolean("hangup"))
        assertFalse(app.live.state.value.active)
    }

    @Test fun S03_watchLiveOffAddsTheOffMarkerWithoutAHangupFlag() {
        activeCall()
        val settings = app.settings.value
        app.applySettings(settings.copy(watchLiveEnabled = false, revision = settings.revision + 1).toJson())
        assertTrue(await { controls("end").isNotEmpty() })
        val end = json(controls("end").single())
        assertEquals(true, end.opt("off"))
        assertFalse(end.has("hangup"))
    }

    @Test fun S04_notificationStopKeepsTheJ88HangupWithoutAnOffMarker() {
        activeCall()
        call("notificationStop")
        assertTrue(await { controls("end").isNotEmpty() })
        val end = json(controls("end").single())
        assertEquals(true, end.opt("hangup"))
        assertFalse(end.has("off"))
    }

    /** R37's own counters: every recognizer the wake flow started ("wake window opened") and the Both-mode RELEASEs of [claim]. */
    private fun windows(): Int = f.javaClass.getDeclaredMethod("windows").apply { isAccessible = true }.invoke(f) as Int
    private fun releases(claim: String): Int = f.javaClass.getDeclaredMethod("releases", String::class.java).apply { isAccessible = true }.invoke(f, claim) as Int
    private fun claims(): List<String> = sent.filter { it.first == WatchLinkPaths.WAKE_CLAIM }.mapNotNull { WakeClaimMessage.decode(it.second) }
        .filter { it.op == WakeClaimMessage.Op.CLAIM }.map { it.claimId }

    @Test fun F7_stableOffAfterRevokingAnAcceptedLiveHandoffStillOpensALaterWakeIntoLegacyCapture() {
        call("startNoisePcm")
        app.voice.wake.qaHeard("루미", true); idle(50)
        if (!(app.voice.wakeEpisodePending && controls("start").isEmpty())) throw Setup("not inside an accepted pre-Live handoff")
        val claim = claims().lastOrNull() ?: throw Setup("Both mode: the accepted phrase holds no claim")
        val mark = windows()
        val settings = app.settings.value
        app.applySettings(settings.copy(watchLiveEnabled = false, revision = settings.revision + 1).toJson())
        idle(ContinuousWakePolicy.REARM_MS + 200)
        // W03's boundary: the accepted Live episode neither starts Live nor silently becomes legacy capture.
        if (app.voice.capturing || controls("start").isNotEmpty() || app.voice.wakeEpisodePending) throw Setup("OFF did not settle the accepted Live episode")
        assertTrue("R146 F7: the armed stable-OFF wake session opens its next window within REARM_MS plus margin",
            app.voice.wake.wake.listening && windows() > mark)
        assertEquals("the revoked episode's Both claim is given back exactly once", 1, releases(claim))
        app.voice.wake.qaHeard("루미", true)
        assertTrue("R146 F7: a later stable-OFF wake phrase reaches the ordinary legacy capture", await { app.voice.capturing })
        assertTrue("no Live Start in stable OFF", controls("start").isEmpty())
        assertEquals("the old claim is not given back again", 1, releases(claim))
    }
}
