package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.EpisodeMicrophone
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The opt-in's automatic admission against the same microphone claim a hidden wake episode holds ([EpisodeMicrophone], as PhoneBackgroundRuntime uses it), and against the arbiter's
 * recognizer owner. Real controller, arbiter and audio ownership; the provider peer and OS admission are simulated. The opt-in's admission is forced true: the policy under test is the yield.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R22HeldMicrophoneClaimRoboTest : PhoneRoboBase() {
    @Before fun setup() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60, lateReplyLiveMic = true))
        val media = { object : LiveTransport {
            override suspend fun connect(history: JSONArray, event: (String) -> Unit) { event("{\"type\":\"session.started\",\"session\":{\"id\":\"r22\"}}") }
            override fun send(json: String) = true
            override fun mute(muted: Boolean) {}
            override fun output(enabled: Boolean) {}
            override fun silence() {}
            override fun close() {}
        } }
        app.live.transportFactory = { media() }
        app.live.watchTransportFactory = { _, _ -> media() }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.live.backgroundMicAdmitted = { true }
        conversation("alpha")
    }
    @After fun cleanup() { app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); baseTearDown() }
    private fun episode() = EpisodeMicrophone(app.audio, VoiceOrigin.PHONE).also { it.hold(true) }

    @Test fun R2201_aHiddenEpisodesClaimMakesTheOptInCallOutputOnly() {
        val held = episode()
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue("output only under the episode's claim", app.live.state.value.listenOnly)
        assertFalse("no Live microphone", app.phoneMic.occupied)
        assertTrue("the reply goes on", await(12_000) { app.live.state.value.ready })
        assertTrue("the claim is still the episode's", app.audio.microphoneClaimed(VoiceOrigin.PHONE))
        held.hold(false)
    }
    @Test fun R2201_itDoesNotPreemptTheRecognizerOfThatEpisode() {
        val held = episode()
        var released = false
        val recognizer = app.phoneMic.acquire(recognizer = true) { released = true; true }
        assertTrue(app.live.resumeFromIdle(null))
        assertFalse("the episode's recognizer keeps the arbiter", released)
        assertTrue(app.live.state.value.listenOnly)
        recognizer?.close(); held.hold(false)
    }
    @Test fun R2201_aWatchOriginAutomaticCallYieldsToThisPhonesEpisode() {
        val held = episode()
        assertTrue(app.live.resumeFromIdle(null, VoiceOrigin.WATCH, "watch-node"))
        assertTrue("the Phone's wake flow is not made busy by an opt-in call while its own episode is pending", app.live.state.value.listenOnly)
        held.hold(false)
    }
    @Test fun G_anIdleRecognizerWithNoEpisodeStillGivesWayToTheOptIn() {
        var released = false
        val recognizer = app.phoneMic.acquire(recognizer = true) { released = true; recognizer0?.close(); true }
        recognizer0 = recognizer
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue("an open window closes for it", released)
        assertFalse(app.live.state.value.listenOnly)
    }
    private var recognizer0: AutoCloseable? = null
    @Test fun G_aReleasedClaimIsNotHeldAgainstTheOptIn() {
        val held = episode(); held.hold(false)
        assertTrue(app.live.resumeFromIdle(null))
        assertFalse("a stale episode identity holds nothing", app.live.state.value.listenOnly)
        assertTrue(app.phoneMic.occupied)
    }
    @Test fun G_aDeliberateTalkIsNotMadeOutputOnlyByAClaim() {
        val held = episode()
        app.live.toggle()
        assertFalse(app.live.state.value.listenOnly)
        held.hold(false)
    }
    @Test fun G_aValidWakeCallKeepsItsMicrophoneWhileItsOwnEpisodeIsHandingOver() {
        val held = episode()
        assertTrue(app.live.start(wakeTurn = true, wakeSettingsRevision = app.settings.watchSettings().revision))
        assertFalse("the wake call's microphone is its own", app.live.state.value.listenOnly)
        held.hold(false)
    }
    @Test fun G_optInOffStaysOutputOnlyWithOrWithoutAClaim() {
        app.settings.saveWatchSettings(app.settings.watchSettings().copy(lateReplyLiveMic = false))
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue(app.live.state.value.listenOnly); assertFalse(app.phoneMic.occupied)
    }
}
