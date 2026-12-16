package com.rumi.hermesvoice.watch

import android.media.AudioManager
import android.os.Looper
import io.mockk.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Actual default direct WebRTC adapter and real native route, reusing R42 and R36.
 * JNI/default-network/Android leaves are synthetic; never physical or provider acceptance. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchDirectFocusR144RoboTest {
    private lateinit var f: WatchDirectNetworkR42RoboTest
    private lateinit var r: WatchLiveRouteLossR36RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private val live: WatchLiveVoiceRuntime get() = field(f, "live")
    private val app: WatchApp get() = field(f, "app")
    private val order: CopyOnWriteArrayList<String> get() = field(f, "order")
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    private fun phone(op: String, body: String) { f.javaClass.getDeclaredMethod("phone", String::class.java, String::class.java).apply { isAccessible = true }.invoke(f, op, body); idle() }
    private fun focus(code: Int) { shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.listener.onAudioFocusChange(code); idle() }
    @Before fun setup() {
        f = WatchDirectNetworkR42RoboTest(); f.setup()
        r = WatchLiveRouteLossR36RoboTest(); r.setup()
        live.routeFactory = { WatchNativeLiveRoute(app, it) }
        val module: JavaAudioDeviceModule = field(f, "module")
        every { module.setMicrophoneMute(any()) } answers {
            val muted = firstArg<Boolean>(); order += "mic:$muted"
            field<JavaAudioDeviceModule.AudioRecordStateCallback?>(f, "recordState")?.let { if (muted) it.onWebRtcAudioRecordStop() else it.onWebRtcAudioRecordStart() }
        }
        f.javaClass.getDeclaredMethod("connected").apply { isAccessible = true }.invoke(f)
        phone("output", "true")
        check(live.state.value.active && live.state.value.inputActive) { "fixture: direct media never reached native input/start" }
    }
    @After fun cleanup() { if (::f.isInitialized) f.cleanup() }
    private fun samePeer() {
        assertEquals(1, field<AtomicInteger>(f, "factories").get())
        assertEquals(1, field<AtomicInteger>(f, "admBuilds").get())
        assertEquals(0, field<AtomicInteger>(f, "opens").get())
        assertEquals(0, field<AtomicInteger>(f, "recorders").get())
    }
    @Test fun D02_temporaryLossGatesActualDirectInputAndOutputThenResumesOnlyThatPeer() {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue("R144 direct: a temporary loss must not replace or close the existing direct peer", live.state.value.active)
        assertEquals("mic:true", order.last { it.startsWith("mic:") }); assertEquals("speaker:true", order.last { it.startsWith("speaker:") })
        assertFalse(live.state.value.inputActive); assertFalse(live.state.value.listening)
        phone("output", "true")
        assertTrue("a current output command while paused is retained, never played or treated as route loss", live.state.value.active)
        assertEquals("speaker:true", order.last { it.startsWith("speaker:") })
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals("mic:false", order.last { it.startsWith("mic:") }); assertEquals("speaker:false", order.last { it.startsWith("speaker:") })
        assertTrue(live.state.value.inputActive); assertFalse(order.contains("peer-close")); samePeer()
    }
    @Test fun C04_userMuteDuringCanDuckIsNotUndoneByGainAndStopStillFencesLateGain() {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); phone("mute", "true")
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(live.state.value.active); assertTrue(live.state.value.muted)
        assertEquals("mic:true", order.last { it.startsWith("mic:") }); assertFalse(live.state.value.inputActive)
        live.end(revoke = true); idle(); val mark = order.size
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(live.state.value.active); assertFalse(live.state.value.inputActive)
        assertEquals(mark, order.size); assertEquals(1, order.count { it == "peer-close" }); samePeer()
    }
}
