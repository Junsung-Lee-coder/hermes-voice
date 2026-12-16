package com.rumi.hermesvoice.watch

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Looper
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.core.app.ActivityScenario
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.tasks.Tasks
import com.rumi.hermesvoice.core.live.WatchLiveWire
import io.mockk.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/** R37's application/coordinator/claim/admission, R34's real default Channel media and PCM leaves,
 * R36's actual native route. UI case launches the actual WatchActivity and ReaderRoot hold.
 * Only test-fixture leaves are reflected. No production state is rewritten, no provider is called.
 * The paired Phone/OS/audio leaves remain synthetic: this is not physical audibility/FGS proof. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchLivePublicMediaR144RoboTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var r34: WatchLiveRuntimeEndR34RoboTest
    private lateinit var r37: WatchLiveTransitionWakeR37RoboTest
    private lateinit var r36: WatchLiveRouteLossR36RoboTest
    private var scenario: ActivityScenario<WatchActivity>? = null
    @Suppress("UNCHECKED_CAST") private fun <T> field(f: Any, name: String): T = f.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(f) as T
    private fun call(f: Any, name: String) { f.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(f) }
    private val app: WatchApp get() = field(r37, "app")
    private val sent: ConcurrentLinkedQueue<Pair<String, ByteArray>> get() = field(r37, "sent")
    private val played: ConcurrentLinkedQueue<ByteArray> get() = field(r34, "played")
    private val uplink: ByteArrayOutputStream get() = field(r34, "uplink")
    private val permits: Semaphore get() = field(r34, "permits")
    private var id = ""; private var seq = 0L
    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun await(done: () -> Boolean): Boolean {
        val until = System.nanoTime() + 8_000_000_000L
        while (!done() && System.nanoTime() < until) { idle(20); Thread.sleep(10) }
        return done()
    }
    private fun controls() = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }.mapNotNull { runCatching { JSONObject(String(it.second)) }.getOrNull() }.filter { it.optInt("v") == 1 && it.optString("op") == "start" }
    private fun packets(op: String) = sent.filter { it.first == WatchLiveVoiceRuntime.COMMAND }.mapNotNull { WatchLiveWire.parse(it.second) }.filter { it.op == op }
    private fun packet(op: String, body: String = "") = app.live.onStatus("phone37", WatchLiveWire.packet(id, "public144", "boot37", ++seq, op, body))
    @Before fun setup() {
        r34 = WatchLiveRuntimeEndR34RoboTest(); r34.setup()
        val application: WatchApp = field(r34, "app")
        val originalFactory = application.live.mediaFactory
        val channels = Wearable.getChannelClient(application)
        r37 = WatchLiveTransitionWakeR37RoboTest(); r37.setup()
        every { Wearable.getChannelClient(any<android.content.Context>()) } returns channels
        // The original R34 peer is named "phone"; this application/claim fixture's peer is
        // "phone37". Bind the returned channel to the actual requested node/path, not a bypass
        // of the production CHANNEL_IDENTITY guard. Keep R34's real streams and open counter.
        every { channels.openChannel(any(), any()) } answers {
            val target = firstArg<String>(); val path = secondArg<String>()
            val channel = mockk<ChannelClient.Channel>()
            every { channel.nodeId } returns target; every { channel.path } returns path
            field<AtomicInteger>(r34, "opens").incrementAndGet(); Tasks.forResult(channel)
        }
        app.live.mediaFactory = originalFactory // restore the actual owner-bound production default, not R37's fake peer
        r36 = WatchLiveRouteLossR36RoboTest(); r36.setup()
        val audio = app.getSystemService(AudioManager::class.java)
        val input = mockk<AudioDeviceInfo>(relaxed = true)
        every { input.id } returns 7001; every { input.type } returns AudioDeviceInfo.TYPE_BUILTIN_MIC
        every { input.address } returns "synthetic-watch-input"; every { input.isSource } returns true
        every { audio.getDevices(AudioManager.GET_DEVICES_INPUTS) } returns arrayOf(input)
        // Unlike the older one-shot R34 leaf, a pause creates a fresh recorder. Each owns its
        // stopped flag, so the old coroutine's finally cannot stop the successor's fake device.
        every { anyConstructed<AudioRecord.Builder>().build() } answers {
            val record = mockk<AudioRecord>(relaxed = true)
            val running = java.util.concurrent.atomic.AtomicBoolean(false)
            every { record.state } returns AudioRecord.STATE_INITIALIZED
            every { record.recordingState } answers { if (running.get()) AudioRecord.RECORDSTATE_RECORDING else AudioRecord.RECORDSTATE_STOPPED }
            every { record.routedDevice } returns input; every { record.audioSessionId } returns 17
            every { record.setPreferredDevice(any()) } answers { firstArg<AudioDeviceInfo?>()?.id == input.id }
            every { record.startRecording() } answers { running.set(true) }
            every { record.stop() } answers { running.set(false); permits.release() }
            every { record.read(any<ByteArray>(), any(), any(), any()) } answers {
                permits.tryAcquire(2, java.util.concurrent.TimeUnit.SECONDS)
                if (!running.get() || field<Boolean>(r34, "stopped")) -3 else {
                    val bytes: ByteArray = field(r34, "microphone")
                    bytes.copyInto(firstArg<ByteArray>(), secondArg<Int>(), 0, thirdArg<Int>()); thirdArg<Int>()
                }
            }
            record
        }
        app.live.routeFactory = { WatchNativeLiveRoute(app, it) }
    }
    @After fun cleanup() {
        scenario?.close()
        if (::r37.isInitialized) app.live.end(revoke = true)
        if (::r34.isInitialized) r34.cleanup()
        if (::r37.isInitialized) r37.cleanup()
    }
    private fun hold() { call(r37, "show"); check(app.voice.onTalkPressed()); idle() }
    private fun openedMedia() {
        check(await { controls().size == 1 }) { "fixture: public ingress did not emit one Start" }
        id = controls().single().getString("id")
        packet("open", JSONObject().put("stream", "public-stream").put("relay", true).put("muted", false).put("private", false).toString())
        check(await { packets("offer").isNotEmpty() }) { "fixture: default Channel media offer missing; state=${app.live.state.value}; steps=${app.diag.snapshot()}" }
        packet("answer", "phone-relay-ready")
        check(await { packets("connected").isNotEmpty() && app.live.state.value.inputActive }) { "fixture: real Channel capture not active" }
        packet("output", "true"); packet("event", "{\"type\":\"session.started\",\"session\":{\"id\":\"synthetic\"}}")
        // The Phone controller's separate started + input verified listening projection, not an ACK.
        app.live.onStatus("phone37", JSONObject().put("v", 1).put("id", id).put("epoch", "boot37").put("seq", 1)
            .put("media", "public144").put("watch_audio", true).put("phone_audio", false).put("active", true)
            .put("muted", false).put("listening", true).put("status", "Watch Live listening · hold 1 s to end").toString().toByteArray())
        permits.release(2)
        check(await { uplink.size() > 0 }) { "fixture: no positive PCM through actual uplink writer" }
        call(r34, "frame"); check(await { played.isNotEmpty() && played.last().any { it.toInt() != 0 } }) { "fixture: no actual downlink playback" }
        check(app.live.state.value.listening && !app.live.state.value.pending)
        assertFalse(app.voice.capturing); assertEquals(1, field<AtomicInteger>(r34, "opens").get())
    }
    private fun focus(change: Int) { shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.listener.onAudioFocusChange(change); idle() }
    private fun holdLabel() = compose.onNodeWithTag("reader_root").fetchSemanticsNode().config[SemanticsActions.CustomActions].single().label
    @Test fun U01_realReaderHoldReachesApplicationMediaAndShowsItsListeningAndEndState() {
        scenario = ActivityScenario.launch(WatchActivity::class.java); idle(300)
        assertEquals("Start Watch Live", holdLabel())
        compose.onNodeWithTag("reader_root").performTouchInput { longClick(durationMillis = 1_300) }; idle(300)
        openedMedia()
        assertEquals("End Watch Live · ${app.live.state.value.status}", holdLabel())
        assertTrue("R144 U01: actual ReaderRoot must consume Live listening, not remain legacy-idle", compose.onAllNodesWithText(app.live.state.value.status).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithTag("reader_root").performTouchInput { longClick(durationMillis = 1_300) }; idle(300)
        assertFalse(app.live.state.value.inputActive); assertEquals(1, controls().size)
        assertEquals("Start Watch Live", holdLabel())
        assertTrue(compose.onAllNodesWithText(app.live.state.value.status).fetchSemanticsNodes().isNotEmpty())
    }
    @Test fun U02_backgroundPhraseOnlyWakeReachesTheApplicationOwnedRealChannelMedia() {
        app.voice.wake.qaHeard("루미", true); idle(400); openedMedia()
        assertTrue(controls().single().optBoolean("wake")); assertFalse(controls().single().has("recognized"))
        assertFalse(app.voice.wake.wake.listening)
    }
    @Test fun U03_sameBreathWakeReachesTheSameMediaWithExactlyOneWholeRecognizedRequest() {
        val request = "실제 요청 전체"; val words = "루미 $request"
        app.voice.wake.qaHeard(words, true); idle(400); openedMedia()
        // WakePhrasePatterns.leadingRequest removes only the matched leading wake phrase.
        assertEquals(request, controls().single().getString("recognized")); assertTrue(controls().single().optBoolean("wake"))
        assertFalse(app.voice.capturing)
    }
    private fun interrupted(change: Int) {
        hold(); openedMedia(); focus(change)
        assertTrue("R144 W05: temporary Watch focus must pause the existing real media, not terminate it", app.live.state.value.active)
        assertFalse(app.live.state.value.inputActive); assertFalse(app.live.state.value.listening)
        packet("output", "true")
        assertTrue("current output intent during focus pause must not end or unpause this Channel", app.live.state.value.active)
        Thread.sleep(80); val before = played.size; call(r34, "frame"); idle(100); Thread.sleep(80)
        assertEquals("no output while interrupted", before, played.size)
        focus(AudioManager.AUDIOFOCUS_GAIN); permits.release(2)
        assertTrue("same media resumes its actual input", await { app.live.state.value.inputActive })
        call(r34, "frame"); assertTrue(await { played.size == before + 1 })
        assertEquals(1, controls().size); assertEquals(1, field<AtomicInteger>(r34, "opens").get()); assertTrue(packets("refused").isEmpty())
    }
    @Test fun W05_transientMinus2PausesAndResumesRealWatchChannelMediaWithoutAnotherCall() = interrupted(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
    @Test fun W06_canDuckMinus3PausesAndResumesRealWatchChannelMediaWithoutAnotherCall() = interrupted(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
    @Test fun C03_permanentFocusStillTerminatesTheActualWatchMediaAndLateGainDoesNotResumeIt() {
        hold(); openedMedia(); focus(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(await { !app.live.state.value.active && !app.live.state.value.inputActive })
        focus(AudioManager.AUDIOFOCUS_GAIN); idle(200)
        assertFalse(app.live.state.value.active); assertEquals(1, controls().size); assertEquals(1, packets("refused").size)
    }
}
