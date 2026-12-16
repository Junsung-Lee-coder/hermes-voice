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
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.audio.JavaAudioDeviceModule
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * R146 T2 (test fidelity, not a new behaviour): the actual default direct WatchWebRtcMedia over R42's peer and R36's real native route,
 * as WatchDirectFocusR144RoboTest composes them. R42's PeerConnection double is relaxed, so it records every call: the input track is
 * the exact object the production adapter handed to addTrack, and the playout/recording gates are read from that same peer. Nothing
 * here rewrites production state. JNI/default-network/Android leaves are synthetic; never physical or provider acceptance.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchDirectGatesR146RoboTest {
    private lateinit var f: WatchDirectNetworkR42RoboTest
    private lateinit var r: WatchLiveRouteLossR36RoboTest
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private val live: WatchLiveVoiceRuntime get() = field(f, "live")
    private val app: WatchApp get() = field(f, "app")
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    private fun phone(op: String, body: String) { f.javaClass.getDeclaredMethod("phone", String::class.java, String::class.java).apply { isAccessible = true }.invoke(f, op, body); idle() }
    private fun focus(code: Int) { shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.listener.onAudioFocusChange(code); idle() }
    private lateinit var pc: PeerConnection
    private lateinit var input: org.webrtc.AudioTrack
    private lateinit var module: JavaAudioDeviceModule
    @Before fun setup() {
        f = WatchDirectNetworkR42RoboTest(); f.setup()
        r = WatchLiveRouteLossR36RoboTest(); r.setup()
        live.routeFactory = { WatchNativeLiveRoute(app, it) }
        // As WatchDirectFocusR144RoboTest: the ADM mute drives R42's record-state callback, the native capture start/stop the media reports.
        val adm: JavaAudioDeviceModule = field(f, "module")
        every { adm.setMicrophoneMute(any()) } answers {
            val muted = firstArg<Boolean>()
            field<JavaAudioDeviceModule.AudioRecordStateCallback?>(f, "recordState")?.let { if (muted) it.onWebRtcAudioRecordStop() else it.onWebRtcAudioRecordStart() }
        }
        f.javaClass.getDeclaredMethod("connected").apply { isAccessible = true }.invoke(f)
        phone("output", "true")
        check(live.state.value.active && live.state.value.inputActive) { "fixture: direct media never reached native input/start" }
        val peer = field<CopyOnWriteArrayList<Any>>(f, "peers").single()
        pc = field(peer, "pc"); module = field(f, "module")
        val track = slot<MediaStreamTrack>()
        verify(exactly = 1) { pc.addTrack(capture(track), any<List<String>>()) }
        input = track.captured as org.webrtc.AudioTrack
    }
    @After fun cleanup() { if (::f.isInitialized) f.cleanup() }
    private fun fresh() = clearMocks(pc, input, module, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)

    @Test fun T2_01_aTransientLossGatesTheActualInputTrackAdmAndPeerPlayoutThenTheGainReopensThem() {
        fresh(); focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(live.state.value.active)
        verify(atLeast = 1) { input.setEnabled(false) }; verify(exactly = 0) { input.setEnabled(true) }
        verify(atLeast = 1) { pc.setAudioPlayout(false) }; verify(exactly = 0) { pc.setAudioPlayout(true) }
        verify(atLeast = 1) { module.setMicrophoneMute(true) }; verify(atLeast = 1) { module.setSpeakerMute(true) }
        verify(exactly = 0) { pc.close() }
        fresh(); focus(AudioManager.AUDIOFOCUS_GAIN)
        verify(atLeast = 1) { input.setEnabled(true) }; verify(exactly = 0) { input.setEnabled(false) }
        verify(atLeast = 1) { pc.setAudioPlayout(true) }; verify(exactly = 0) { pc.setAudioPlayout(false) }
        verify(atLeast = 1) { module.setMicrophoneMute(false) }
        assertTrue(live.state.value.active && live.state.value.inputActive)
    }
    @Test fun T2_02_aUserMuteMadeDuringTheLossKeepsTheInputTrackOffAfterTheGainWhilePlayoutResumes() {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK); phone("mute", "true")
        fresh(); focus(AudioManager.AUDIOFOCUS_GAIN)
        verify(exactly = 0) { input.setEnabled(true) }; verify(exactly = 0) { module.setMicrophoneMute(false) }
        verify(atLeast = 1) { pc.setAudioPlayout(true) }
        assertTrue(live.state.value.active && live.state.value.muted && !live.state.value.inputActive)
    }
}
