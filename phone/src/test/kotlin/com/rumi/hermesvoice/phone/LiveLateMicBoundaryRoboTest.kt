package com.rumi.hermesvoice.phone

import android.Manifest
import android.media.AudioRecord
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PhoneDeviceLiveTransport
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import com.rumi.hermesvoice.phone.live.SilentLiveInput
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.verify
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real media boundary and the real settings and service callers, for what needs this repair's own symbols, so it could not run on the predecessor. The WebRTC peer is a stand-in; no recorder, provider or device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveLateMicBoundaryRoboTest : PhoneRoboBase() {
    private class Peer : LiveTransport {
        var muted = false; var connected = false
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { connected = true; event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String) = true
        override fun mute(muted: Boolean) { this.muted = muted }
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
    }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, liveIdleSeconds = 10))
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
    }
    @After fun tearDown() { app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); baseTearDown() }

    private fun automaticCall(): Pair<Peer, List<Any>> {
        val peer = Peer(); val inputs = ArrayList<Any>()
        app.live.transportFactory = { w -> PhoneDeviceLiveTransport(app, w.dashboard).also { t -> t.nativeFactory = { input, _ -> inputs += input; peer } } }
        Class.forName("android.media.AudioRecord"); mockkStatic(AudioRecord::class)
        mockkConstructor(AudioRecord.Builder::class)
        every { anyConstructed<AudioRecord.Builder>().build() } throws IllegalStateException("no recorder may be made")
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue("the native peer connected", await { peer.connected })
        return peer to inputs
    }
    @Test fun anOutputOnlyCallMakesNoRecorderAndFeedsSilence() {
        val (peer, inputs) = automaticCall()
        assertTrue(app.live.state.value.listenOnly)
        assertTrue("its input is silence, not a capture source", inputs.single() is SilentLiveInput)
        assertTrue(peer.muted)
        verify(exactly = 0) { anyConstructed<AudioRecord.Builder>().build() }
        assertFalse(app.phoneMic.occupied)
        val buffer = ByteBuffer.allocateDirect(960); buffer.put(0, 7)
        (inputs.single() as SilentLiveInput).fill(buffer, 2, 1, 48000)
        assertEquals("zero PCM", 0, buffer.get(0).toInt())
    }
    @Test fun itCannotBeUnmutedIntoAMicrophone() {
        val (peer, _) = automaticCall()
        app.live.setMuted(false)
        assertTrue(peer.muted); assertFalse(app.live.state.value.listening)
    }
    @Test fun theSwitchSavesAndStartsNothing() {
        val model = PhoneViewModel(app)
        model.setLateReplyLiveMic(true); settle()
        assertTrue(app.settings.watchSettings().lateReplyLiveMic); assertFalse(app.live.active); assertFalse(app.phoneMic.occupied)
        model.setLateReplyLiveMic(false); settle()
        assertFalse(app.settings.watchSettings().lateReplyLiveMic); assertFalse(app.live.active)
    }
    @Test fun aHiddenAppWithoutAMicrophoneServiceStaysOutputOnlyEvenOptedIn() {
        PhoneViewModel(app).setLateReplyLiveMic(true); settle()
        val (_, inputs) = automaticCall()
        assertTrue(app.live.state.value.listenOnly); assertTrue(inputs.single() is SilentLiveInput)
    }
    private fun resident(microphone: Boolean) = Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, microphone)).create().startCommand(0, 1).get()
    @Test fun theResidentHoldsTheMicrophoneTypeOnlyAsAskedAndAdmitsACallItCovers() {
        val service = resident(true)
        assertTrue(service.resident); assertTrue(service.microphoneHeld)
        PhoneViewModel(app).setLateReplyLiveMic(true); settle()
        assertTrue("under a held type a hidden app may use the opted-in microphone", app.live.backgroundMicAdmitted())
        assertFalse(app.phoneMic.occupied)
        var admitted = false
        app.live.admission = { admitted = service.admitCall(it) }
        app.live.toggle(); settle()
        assertTrue("no new service start", admitted)
        app.live.end(kind = "hangup"); settle()
        assertSame(service, PhoneLiveVoiceService.running)
    }
    @Test fun aResidentWithoutTheTypeDoesNotAdmitAMicrophoneCall() {
        val service = resident(false)
        assertFalse(service.microphoneHeld); assertFalse(app.live.backgroundMicAdmitted())
        var admitted = true
        app.live.admission = { admitted = service.admitCall(it) }
        app.live.toggle(); settle()
        assertFalse(admitted)
    }
    @Test fun signOutEndsTheResidentService() {
        resident(true)
        PhoneViewModel(app).signOut(); settle()
        assertNull(PhoneLiveVoiceService.running)
    }
    @Suppress("unused") private val keep = CoroutineScope(Dispatchers.Default).launch { }
}
