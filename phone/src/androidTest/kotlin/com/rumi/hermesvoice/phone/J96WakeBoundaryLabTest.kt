package com.rumi.hermesvoice.phone

import android.os.Build
import android.os.Bundle
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.InMemoryKeyValueStore
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.background.*
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WakePhrasePatterns
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.*
import com.rumi.hermesvoice.lab.J96Lab
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class J96WakeBoundaryLabTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext

    @Test fun onDeviceCapabilities() {
        // The support query never opens audio. Acceptance of the intent does not prove that
        // the service implements segmentation. startListening could silently use a real mic.
        var available: Boolean? = null
        var local: Boolean? = null
        J96Lab.onMain {
            available = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrNull()
            if (Build.VERSION.SDK_INT >= 31) {
                local = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrNull()
            }
        }
        val support = when {
            Build.VERSION.SDK_INT < 33 -> "api_below_33"
            local != true -> "unavailable"
            else -> querySegmentedSupport()
        }
        J96Lab.record("recognizer", JSONObject().put("api", Build.VERSION.SDK_INT)
            .put("recognition_available", available ?: JSONObject.NULL)
            .put("on_device_available", local ?: JSONObject.NULL)
            .put("segmented_intent_support", support).put("segmentation_honoured", "unknown"))
    }

    @android.annotation.TargetApi(33)
    private fun querySegmentedSupport(): String {
        var recognizer: SpeechRecognizer? = null
        val done = CountDownLatch(1)
        var result = "timeout"
        try {
            J96Lab.onMain {
                try {
                    val local = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    recognizer = local
                    val intent = backgroundWakeIntent(WakeContract.BACKGROUND_WINDOW_MS, WakePhrasePatterns.DEFAULT_PATTERNS)
                    local.checkRecognitionSupport(intent, context.mainExecutor, object : RecognitionSupportCallback {
                        override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                            result = "accepted"
                            done.countDown()
                        }
                        override fun onError(error: Int) {
                            result = "error_$error"
                            done.countDown()
                        }
                    })
                } catch (_: RuntimeException) {
                    result = "unavailable"
                    done.countDown()
                }
            }
            return if (done.await(5, TimeUnit.SECONDS)) result else "timeout"
        } finally {
            J96Lab.onMain { runCatching { recognizer?.destroy() } }
        }
    }

    @Test fun segmentedAndIgnoredCutoffs() {
        val observations = JSONArray()
        J96Lab.onMain {
            for (cut in listOf(5070L, 5401L)) {
                for (offset in listOf(-400L, -100L, 0L, 100L, 650L)) {
                    for (honoured in listOf(true, false)) {
                        observations.put(SodaSimulation(cut, offset, honoured).run())
                    }
                }
            }
        }
        J96Lab.record("wake", JSONObject().put("simulation", "SODA_ko-KR").put("cases", observations))
    }

    private class Event(val time: Long, val action: () -> Unit)

    // Simulation of the recognizer, platform time, service eligibility and power events.
    // Android intent, listener, token guard, hidden-session ownership, timers' decisions,
    // phrase matching, rearm policy and handoff are the production implementations.
    private class SodaSimulation(
        val silence: Long, val offset: Long, val honoured: Boolean,
    ) : WakeRecognizerPort, WakeTimerPort, WakeDevicePort, PhoneBackgroundHost, BackgroundPort, WakeLockPort {
        private var now = 0L
        private val events = PriorityQueue<Event>(compareBy { it.time })
        private var deadline: Event? = null
        private var rearm: Event? = null
        private val guard = RecognizerGuard()
        private val settings = WatchSettings(WakeLocation.PHONE, revision = 1,
            phoneBackgroundWakeEnabled = true, phoneBackgroundWakeScreenOffEnabled = true)
        private val phrase = settings.wakePatterns.substringBefore(' ')
        private val cutoff = 282L + silence
        private val onset = cutoff + offset
        private val readyTimes = mutableListOf<Long>()
        private val errors = mutableListOf<Int>()
        private val requests = mutableListOf<String>()
        private var accepted = 0
        private val background = PhoneBackgroundWake(InMemoryKeyValueStore(), "lab", this, this, WakeHolds(this) { now }) { now }
        private val wake = WakeDeviceController(VoiceOrigin.PHONE, this, this, background.devicePort(this), { now }, settings)

        fun run(): JSONObject {
            background.attach(wake)
            try {
                background.onAppShown()
                check(background.start().microphone)
                background.onAppHidden()
                // Keep draining after the first handoff, including stale and duplicate callbacks.
                while (events.isNotEmpty() && events.peek().time <= onset + 3000) {
                    val event = events.remove()
                    now = event.time
                    event.action()
                }
                val missed = !honoured && offset in -299L..599L
                assertEquals(if (missed) 0 else 1, accepted)
                assertEquals(if (missed) emptyList() else listOf("일정 확인"), requests)
                assertEquals(282L, readyTimes.first())
                if (!honoured && offset >= -299L) {
                    assertEquals(listOf(SpeechRecognizer.ERROR_NO_MATCH), errors)
                    assertEquals(cutoff + 600, readyTimes[1])
                } else assertTrue(errors.isEmpty())
                return JSONObject().put("silence_ms", silence).put("offset_ms", offset)
                    .put("honoured", honoured).put("ready_ms", JSONArray(readyTimes))
                    .put("accepted", accepted).put("sent", requests.size)
            } finally {
                background.stop()
                events.clear()
            }
        }

        private fun at(time: Long, action: () -> Unit) = Event(time, action).also { events.add(it) }
        private fun words(text: String) = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
        }

        override val segmented get() = Build.VERSION.SDK_INT >= 33
        override fun available() = true
        override fun start(generation: Long) = start(generation, wake.windowMs)
        override fun start(generation: Long, windowMs: Long): Boolean {
            val intent = backgroundWakeIntent(windowMs, settings.wakePatterns)
            assertEquals("ko-KR", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
            assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
            val length = RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS
            if (segmented) {
                assertEquals(length, intent.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
                assertEquals(30_000, intent.getIntExtra(length, -1))
            } else {
                // The callback matrix is synthetic. The real pre-33 intent cannot request segmentation.
                assertFalse(intent.hasExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
                assertFalse(intent.hasExtra(length))
            }
            val listener = BackgroundWakeListener(background, guard, generation, guard.open(), { now }) { errors += it }
            val first = now == 0L
            val ready = now + if (first) 282 else 300
            at(ready) { readyTimes += now; listener.onReadyForSpeech(Bundle()) }
            // Model a 300 ms speech establishment threshold. An ignored extra leaves the
            // leading token unheard during MIC_END_OF_DATA -> NO_SPEECH_DETECTED -> error 7.
            if (first && !honoured && onset + 300 > cutoff) {
                at(cutoff) { listener.onEndOfSpeech(); listener.onError(SpeechRecognizer.ERROR_NO_MATCH) }
                at(cutoff + 620) { listener.onResults(words("$phrase 늦은 결과")) }
            } else if (onset >= ready) {
                if (honoured && onset >= cutoff) at(cutoff - 1) { listener.onSegmentResults(words("ambient")) }
                at(onset) { listener.onBeginningOfSpeech() }
                at(onset + 350) {
                    listener.onPartialResults(words("$phrase 일정"))
                    assertTrue(requests.isEmpty() && accepted == 0)
                }
                at(onset + 1000) {
                    val final = words("$phrase 일정 확인")
                    if (honoured) listener.onSegmentResults(final) else listener.onResults(final)
                    assertEquals(listOf("일정 확인"), requests)
                    listener.onSegmentResults(final)
                    listener.onResults(final)
                    listener.onEndOfSegmentedSession()
                }
            } else if (ready == cutoff + 600) {
                // The second recognizer hears only a suffix, with no leading wake token.
                at(ready + 150) { listener.onResults(words("확인")) }
            }
            return true
        }
        override fun release() = guard.close()
        override fun schedule(delayMs: Long) { cancel(); deadline = at(now + delayMs) { wake.onTimer() } }
        override fun cancel() { deadline?.let(events::remove); deadline = null }
        override fun scheduleRearm(delayMs: Long) {
            cancelRearm()
            rearm = at(now + delayMs) { background.onRearmDue() }
        }
        override fun cancelRearm() { rearm?.let(events::remove); rearm = null }
        override fun post(block: () -> Unit) { at(now, block) }
        override fun wakeAccepted() { accepted++ }
        override fun sendRecognized(request: String) { requests += request }
        override fun armInputs() = WakeArmInputs(true, false, true, false, true, false, true, true, now, 0, 0, null)
        override fun settings() = settings
        override fun microphonePermission() = true
        override fun onDeviceRecognizer() = true
        override fun notifications() = NotificationCapability.SHOWN
        override fun startService(microphone: Boolean) = true
        override fun retypeService(microphone: Boolean) = true
        override fun stopService() {}
        override fun acquire(reason: HoldReason, timeoutMs: Long) {}
        override fun release(reason: HoldReason) {}
        override fun windowChanged(open: Boolean) {}
        override fun closed(reason: String) {}
        override fun statusChanged(status: PhoneWakeStatus) {}
        override fun scheduleHandoff(delayMs: Long) = error("unexpected second utterance")
        override fun cancelHandoff() {}
        override fun startRequestCapture(silenceMs: Long) = error("unexpected microphone")
        override fun cancelRequestCapture(reason: String) {}
        override fun cancelCapture(reason: String) {}
    }
}
