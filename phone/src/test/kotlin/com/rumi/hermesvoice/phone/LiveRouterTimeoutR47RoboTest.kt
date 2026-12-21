package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.R8WireFaults
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import java.util.Collections
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A routing turn that never answers. Real controller, dialogue and repository; the provider peer and the routing agent are simulated. This uses a timeout seam new to the serial route, so it has no predecessor run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveRouterTimeoutR47RoboTest : PhoneRoboBase() {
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
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
    }
    @After fun tearDown() { app.live.end(); settle(); baseTearDown() }

    @Test fun aRouterThatDoesNotAnswerInTimeSubmitsNothingAndItsLateAnswerIsIgnored() {
        val alpha = conversation("alpha"); fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("alpha-done")) }
        assertEquals(300_000L, app.live.routerTimeoutMs)
        app.live.routerTimeoutMs = 500
        assertTrue(app.live.start(VoiceOrigin.PHONE, null))
        assertTrue(await { app.live.state.value.ready })
        val m = media.last()
        fake.liveRouterBehavior = "hold"
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue("Live is told through the same connection", await { m.instructions("d1").any { it.getString("content").contains("Nothing was submitted") } })
        settle()
        assertEquals(0, fake.rawPrompts.size)
        assertTrue(app.live.active && !m.closed && media.size == 1)
        fake.finishHeldTurn(fake.liveRouterPrompts.toList().last().first); settle()
        assertEquals("the late decision has no effect", 0, fake.rawPrompts.size)
    }
}
