package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Endings and a replaced notice around a notice still kept for its transcript. Real controller and dialogue; the provider peer is simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveNoticeControlsR45RoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() { closed = true }
        fun at(input: Boolean, text: String, start: Long, end: Long) = event?.invoke(JSONObject().put("type", if (input) "session.input_transcript.delta" else "session.output_transcript.delta")
            .put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", end).toString())
        private fun next(input: Boolean, text: String) { val start = clock; clock += 100; at(input, text, start, start + 100) }
        fun user(text: String) = next(true, text)
        fun assistant(text: String) = next(false, text)
        fun delegateAt(id: String, offset: Long) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", offset)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun delegate(id: String) = delegateAt(id, clock + 1)
        fun instructions(id: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.instructions.append" && it.optString("delegation_id") == id }
        fun commentary(id: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" && it.optString("delegation_id") == id }
    }
    private val media = ArrayList<Media>()
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.transportFactory = { Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
    }
    @After fun tearDown() { fake.readFault = null; app.live.end(); settle(); baseTearDown() }
    private class Clock(var at: Long = 1000L)
    private fun kept(): Pair<Media, Clock> {
        conversation("alpha").also { id -> fake.scripts[id] = { listOf(FakeHermesDashboard.complete("alpha-done")) } }
        val now = Clock(); app.live.monotonicMs = { now.at }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
        assertTrue(app.live.start(VoiceOrigin.PHONE, null))
        assertTrue(await { app.live.state.value.ready })
        val m = media.last()
        m.delegateAt("d1", 1500); app.live.checkLifetime()
        return m to now
    }
    private fun nothingFollows(m: Media, now: Clock) {
        assertFalse(app.live.active)
        now.at += 6000; app.live.checkLifetime(); settle()
        assertTrue(m.instructions("d1").isEmpty()); assertEquals(0, fake.rawPrompts.size); assertEquals(1, media.size)
    }

    @Test fun aNoticeReplacedBeforeTheCallIsReadyIsToldOnceItIs() {
        conversation("alpha")
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val once = AtomicBoolean()
        fake.readFault = { kind, _ -> if (kind == "list" && once.compareAndSet(false, true)) { entered.countDown(); release.await(20, TimeUnit.SECONDS) }; null }
        assertTrue(app.live.start(VoiceOrigin.PHONE, null))
        assertTrue(await { entered.count == 0L && media.isNotEmpty() && media.last().event != null })
        val m = media.last()
        assertFalse(app.live.state.value.ready)
        m.delegateAt("d1", 1500); m.delegateAt("d2", 1600)
        release.countDown()
        assertTrue(await { app.live.state.value.ready })
        assertTrue("the replaced notice is told, not lost with the unready call", await { m.instructions("d1").isNotEmpty() })
        settle(); assertEquals("once", 1, m.instructions("d1").size)
    }
    @Test fun aPrivateOutputPolicyChangeLeavesAKeptNoticeWithoutInstructionSubmitOrReopen() {
        val (m, now) = kept()
        app.live.headsetPolicyChanging(); settle()
        nothingFollows(m, now)
    }
    @Test fun anAccountChangeLeavesAKeptNoticeWithoutInstructionSubmitOrReopen() {
        val (m, now) = kept()
        app.tokens.clear(); app.invalidateSessionTitles(); now.at += 6000; app.live.checkLifetime(); settle()
        assertTrue(m.instructions("d1").isEmpty()); assertEquals(0, fake.rawPrompts.size); assertEquals(1, media.size)
    }
}
