package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.WakeAdmission
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * An automatic late-reply call with the opt-in ON meeting a wake episode that already holds this Phone's microphone. Real: the resumed MainActivity's
 * wake port, the shared wake flow, the view model's handoff, the Live controller, the arbiter and the audio ownership. Simulated: the recognizer's results,
 * the provider peer and OS admission. The fixture recognizer bypasses the arbiter's recognizer acquisition (R22HeldMicrophoneClaimRoboTest has that seam) and this episode is the
 * foreground one: the hidden background episode is not executed here. Nothing here shows a device, a provider or a real microphone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class R22PendingWakeRoboTest : PhoneRoboBase() {
    private class Setup(message: String) : IllegalStateException(message)
    private var service: org.robolectric.android.controller.ServiceController<PhoneWakeService>? = null
    private lateinit var foreground: PhoneWakeController
    private var connects = 0
    /** The exact standby start, from the whole queue: another service, such as the Live resident, may have asked first. */
    private fun wakeStart(): Intent? {
        var found: Intent? = null
        var next = shadowOf(app).nextStartedService
        while (next != null) {
            if (next.component?.className == PhoneWakeService::class.java.name && next.action?.endsWith("WAKE_START") == true) found = next
            next = shadowOf(app).nextStartedService
        }
        return found
    }
    private val admission get() = app.wiring().core.wakeAdmission
    private fun battery(on: Boolean) = Intent(Intent.ACTION_BATTERY_CHANGED)
        .putExtra(BatteryManager.EXTRA_PLUGGED, if (on) BatteryManager.BATTERY_PLUGGED_USB else 0)
        .putExtra(BatteryManager.EXTRA_STATUS, if (on) BatteryManager.BATTERY_STATUS_CHARGING else BatteryManager.BATTERY_STATUS_DISCHARGING)

    @Before fun setup() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        org.robolectric.shadows.ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        app.settings.saveWatchSettings(WatchSettings(wakeLocation = WakeLocation.BOTH, wakePatterns = "루미", phoneLiveEnabled = true,
            phoneBackgroundWakeEnabled = true, phoneWakeWhileCharging = true, liveIdleSeconds = 60, lateReplyLiveMic = true))
        WakeAdmission::class.java.getDeclaredField("clock").apply { isAccessible = true }.set(admission, { SystemClock.elapsedRealtime() })
        app.live.monotonicMs = { SystemClock.elapsedRealtime() }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.transportFactory = { object : LiveTransport {
            override suspend fun connect(history: JSONArray, event: (String) -> Unit) { connects++; event("{\"type\":\"session.started\",\"session\":{\"id\":\"r22\"}}") }
            override fun send(json: String) = true
            override fun mute(muted: Boolean) {}
            override fun output(enabled: Boolean) {}
            override fun silence() {}
            override fun close() {}
        } }
        app.live.admission = { app.live.admitted(it) }
        @Suppress("DEPRECATION") app.sendStickyBroadcast(battery(true))
        controller = Robolectric.buildActivity(MainActivity::class.java).create().start()
        foreground = ReflectionHelpers.getField(controller!!.get(), "phoneWake")
        foreground.qaFixtureRecognizer = true
        controller!!.resume().visible(); idle(100)
        val intent = wakeStart() ?: throw Setup("standby service request missing")
        service = Robolectric.buildService(PhoneWakeService::class.java, intent).create().startCommand(0, 1)
        if (!await { foreground.wake.listening && PhoneWakeService.foregroundActive }) throw Setup("the foreground wake window did not open")
        conversation("alpha")
    }
    @After fun cleanup() {
        app.live.end()
        runCatching { service?.destroy() }; service = null
        runCatching { app.phoneWake.stop() }
        @Suppress("DEPRECATION") app.removeStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED))
        baseTearDown()
    }
    /** The phrase was heard: the episode holds this Phone's microphone and its handoff has not run yet. No looper time passes between this and the reply. */
    private fun phraseHeard() {
        foreground.qaHeard("루미", true)
        if (!foreground.wake.episodePending) throw Setup("the heard phrase left no pending episode")
        if (!app.audio.microphoneClaimed(VoiceOrigin.PHONE)) throw Setup("the episode holds no microphone claim")
    }

    @Test fun R2201_onAYieldedAutomaticCallPlaysAndTheHeardPhraseTakesOverOnce() {
        val before = admission.epoch
        phraseHeard()
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue("the episode owns the microphone, so the opt-in's call is output only", app.live.state.value.listenOnly)
        assertFalse("no Live microphone was taken from the episode", app.phoneMic.recordingOwned)
        assertTrue("the reply's media connected", await { connects >= 1 })
        assertTrue("the retained handoff becomes the one deliberate wake call", await { admission.epoch == before + 1 })
        assertTrue("that call has its own microphone", await { app.live.state.value.ready && !app.live.state.value.listenOnly && app.phoneMic.recordingOwned })
        assertEquals("the reply's media and the deliberate call", 2, connects)
        assertTrue(fake.rawPrompts.isEmpty())
    }
    @Test fun R2201_theYieldedCallDoesNotReleaseTheEpisodesClaim() {
        val before = admission.epoch
        phraseHeard()
        assertTrue(app.live.resumeFromIdle(null))
        settle()
        assertTrue("a phrase already heard is not dropped: pending=${foreground.wake.episodePending}, live=${app.live.state.value.status}, epoch=${admission.epoch}",
            foreground.wake.episodePending || admission.epoch == before + 1)
    }
    @Test fun G_withNoYieldedCallTheHeardPhraseBecomesTheOneDeliberateCall() {
        val before = admission.epoch
        phraseHeard()
        assertTrue("the retained episode hands over", await { admission.epoch == before + 1 })
        assertTrue("that call has its own microphone", await { app.live.state.value.ready && !app.live.state.value.listenOnly && app.phoneMic.recordingOwned })
        assertEquals(1, connects)
    }
    @Test fun G_withNoEpisodeTheOptInStillOpensItsMicrophone() {
        assertTrue(app.live.resumeFromIdle(null))
        assertFalse("the explicit ON path is unchanged", app.live.state.value.listenOnly)
        assertTrue(await { app.live.state.value.ready }); assertTrue(app.phoneMic.recordingOwned)
    }
    @Test fun G_aDeliberateTalkDuringAnEpisodeIsNotMadeOutputOnly() {
        phraseHeard()
        app.live.toggle()
        assertFalse("this opt-in never changes a call the user starts", app.live.state.value.listenOnly)
    }
}
