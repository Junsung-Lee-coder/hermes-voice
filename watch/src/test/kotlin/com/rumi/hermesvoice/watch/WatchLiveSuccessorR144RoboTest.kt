package com.rumi.hermesvoice.watch

import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.wearable.MessageEvent
import com.rumi.hermesvoice.core.diag.*
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import io.mockk.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Actual application owner/coordinator/public notification and listener seams of R37.
 * Synthetic recognizer, paired Phone and media leaves. Not physical Watch/provider success.
 * Reflection, as in R85, reads only existing test fixtures; no production state is rewritten.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchLiveSuccessorR144RoboTest {
    private lateinit var f: WatchLiveTransitionWakeR37RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(name: String): T = f.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(f) as T
    private fun call(name: String) { f.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(f) }
    private val app: WatchApp get() = field("app")
    private val sent: ConcurrentLinkedQueue<Pair<String, ByteArray>> get() = field("sent")
    private var id = ""; private var sequence = 0L
    private val mediaId = "r144-media"
    @Before fun setup() { f = WatchLiveTransitionWakeR37RoboTest(); f.setup() }
    @After fun cleanup() { f.cleanup() }
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun await(done: () -> Boolean): Boolean {
        val end = System.nanoTime() + 8_000_000_000L
        while (!done() && System.nanoTime() < end) { idle(20); Thread.sleep(10) }
        return done()
    }
    private fun controls(op: String) = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }
        .mapNotNull { runCatching { JSONObject(String(it.second)) }.getOrNull() }
        .filter { it.optInt("v") == 1 && it.optString("op") == op }
    private fun packets(op: String) = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }.mapNotNull { WatchLiveWire.parse(it.second) }.filter { it.op == op }
    private fun packet(op: String, body: String = "") = app.live.onStatus("phone37", WatchLiveWire.packet(id, mediaId, "boot37", ++sequence, op, body))
    private class WaitingMedia : WatchLiveMedia {
        val closes = AtomicInteger(); val silences = AtomicInteger()
        override suspend fun connect(signal: suspend (String) -> String, event: (String) -> Unit) { signal("r144-held-offer") }
        override fun send(json: String) = true
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() { silences.incrementAndGet() }
        override fun close() { closes.incrementAndGet() }
    }
    private fun waitingWake(): WaitingMedia {
        val media = WaitingMedia()
        app.live.mediaFactory = { media }
        app.live.now = { SystemClock.elapsedRealtime() }
        app.voice.wake.qaHeard("루미", true)
        check(await { controls("start").size == 1 }) { "fixture: accepted phrase did not reach application Live" }
        id = controls("start").single().getString("id")
        packet("open"); idle()
        check(await { packets("offer").isNotEmpty() }) { "fixture: actual owner did not reach media/answer wait" }
        check(app.live.state.value.pending) { "fixture: missing current setup" }
        return media
    }
    @Test fun W01_currentSetupTimeoutClosesItsMediaAndSettlesWakeEvenWhilePhonePingsContinue() {
        val media = waitingWake()
        repeat(149) { packet("ping"); idle(1000) }
        assertTrue(app.live.state.value.pending)
        packet("ping"); idle(1000)
        assertFalse("R144 W01: current setup timeout must terminate its own media, not wait for a later Phone teardown", app.live.state.value.active || app.live.state.value.pending)
        assertEquals("close exactly the current media", 1, media.closes.get())
        assertEquals("silence exactly the current media", 1, media.silences.get())
        assertFalse("matching accepted capture custody settled", app.voice.wakeEpisodePending)
        assertEquals("one precise paired refusal", 1, packets("refused").size)
        val event = app.diag.snapshot().single { it.code == DiagCode.LIVE_SETUP_FAILED }
        assertEquals(DiagFail.TIMEOUT, event.fail)
        assertTrue(app.live.state.value.status, app.live.state.value.status.contains("tim", ignoreCase = true))
        packet("answer", "late-answer"); idle()
        assertEquals(1, media.closes.get()); assertFalse(app.live.state.value.inputActive)
    }
    @Test fun W02_notificationStopEndsMediaAndKeepsTheV44WorkPreservingHangup() {
        call("show"); call("hold"); call("openMedia")
        call("notificationStop"); idle()
        check(await { controls("end").isNotEmpty() }) { "fixture: notification end was not sent" }
        // R146 F4 (parent disposition): the shipped v44 service/notification Stop stops its media and wake but keeps accepted work
        // and owed delivery, as the Phone's own service Stop does. Live OFF, sign-out and permission remain the revocations.
        assertTrue("R146 W02: the notification Stop serializes the v44 work-preserving hang-up", controls("end").single().optBoolean("hangup"))
        assertFalse(app.live.state.value.active); assertFalse(app.live.state.value.inputActive)
        assertFalse(app.voice.wake.wake.listening)
    }
    @Test fun W03_liveOffDuringAcceptedPhraseHandoffCannotSwitchThatEpisodeToLegacy() {
        call("startNoisePcm")
        app.voice.wake.qaHeard("루미", true); idle(50)
        check(app.voice.wakeEpisodePending && controls("start").isEmpty()) { "fixture: not inside accepted pre-Live handoff" }
        val settings = app.settings.value
        app.applySettings(settings.copy(watchLiveEnabled = false, revision = settings.revision + 1).toJson())
        idle(400)
        assertFalse("R144 W03: a phrase accepted as Live cannot silently become legacy capture after OFF", app.voice.capturing)
        assertTrue("no Live Start after OFF", controls("start").isEmpty())
        assertFalse("old episode released", app.voice.wakeEpisodePending)
        // A truly new OFF-mode manual request is still the existing legacy operation, not disabled.
        assertTrue(app.voice.onTalkPressed()); idle(400)
        assertTrue("new OFF-mode request retains normal legacy capture", await { app.voice.capturing })
        assertTrue(controls("start").isEmpty())
    }
    @Test fun W04_schema3RequestActuallyCrossesListenerAndSchemaGuardAndRetainsLiveEvents() {
        val salt = DiagPseudonyms.newSalt()
        app.diag.record(DiagCode.LIVE_SETUP_FAILED, DiagOrigin.WATCH, n = 17, stage = DiagStage.LIVE_ROUTE, fail = DiagFail.REFUSED)
        val service = Robolectric.buildService(WatchListenerService::class.java).create().get()
        val event = mockk<MessageEvent>()
        every { event.path } returns "/hv/v1/diag/request3" // old observable wire, no missing successor symbol
        every { event.sourceNodeId } returns "phone37"
        every { event.data } returns DiagWire.encodeRequestV3(salt)
        service.onMessageReceived(event); idle()
        val replies = sent.filter { it.first == WatchLinkPaths.DIAG_RESPONSE }
        assertEquals("R144 W04: schema3 must reach the actual Watch listener/responder", 1, replies.size)
        val result = DiagWireV2.decodeResponse(replies.single().second, salt, DiagWireV2.SCHEMA_3)
        assertEquals(WatchDiagStatus.REACHABLE, result.status)
        assertEquals(DiagWireV2.SCHEMA_3, result.v2!!.schema)
        assertTrue(result.events.any { it.code == DiagCode.LIVE_SETUP_FAILED })
        assertTrue(replies.single().second.size <= DiagWire.MAX_BYTES)
        service.onDestroy()
    }
    @Test fun C01_explicitStopCancellationAndLateAnswerDoNotBecomeASetupTimeout() {
        val media = waitingWake(); app.live.end(revoke = true); idle()
        repeat(151) { packet("ping"); idle(1000) }
        packet("answer", "late-answer"); idle()
        assertFalse(app.live.state.value.active || app.live.state.value.pending)
        assertEquals(1, media.closes.get()); assertEquals(1, media.silences.get())
        assertTrue(app.diag.snapshot().none { it.code == DiagCode.LIVE_SETUP_FAILED })
        assertTrue(packets("refused").isEmpty()); assertFalse(app.voice.wakeEpisodePending)
    }
    @Test fun C02_ordinaryHangupStillSerializesWorkPreservingIntent() {
        call("show"); call("hold"); call("openMedia")
        app.live.hangup(); idle()
        check(await { controls("end").isNotEmpty() }) { "fixture: ordinary hangup was not sent" }
        assertTrue(controls("end").single().optBoolean("hangup"))
        assertFalse(app.live.state.value.inputActive)
    }
}
