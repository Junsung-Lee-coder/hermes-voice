package com.rumi.hermesvoice.phone

import android.Manifest
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import android.content.Context
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.wake.ClaimVerdict
import com.rumi.hermesvoice.core.wake.WakeClaim
import com.rumi.hermesvoice.core.wake.WakeDevicePort
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.every
import io.mockk.mockk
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

/** The three real entries of a recognized wake request, with real wake admission: each answered wake stays context and each unanswered one still works. The provider peer is simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveWakeCallersR45RoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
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
        override fun close() {}
        private fun next(input: Boolean, text: String) { val start = clock; clock += 100
            event?.invoke(JSONObject().put("type", if (input) "session.input_transcript.delta" else "session.output_transcript.delta").put("event_id", "t$start").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun user(text: String) = next(true, text)
        fun assistant(text: String) = next(false, text)
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("offset_ms", clock + 1).put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun instructions(id: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.instructions.append" && it.optString("delegation_id") == id }
    }
    private val media = ArrayList<Media>()
    private val admission get() = app.wiring().core.wakeAdmission
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.settings.saveWatchSettings(WatchSettings(wakeLocation = WakeLocation.BOTH, phoneLiveEnabled = true, watchLiveEnabled = true))
        val route = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.routeFactory = { route() }; app.live.watchRouteFactory = route
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.admission = { app.live.admitted(it) }
        val node = mockk<Node>(); every { node.id } returns "watch-r45"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
    }
    @After fun tearDown() { app.live.end(); settle(); baseTearDown() }
    private fun claim(id: String, origin: VoiceOrigin, node: String = ""): String {
        assertEquals(ClaimVerdict.GRANTED, admission.claim(WakeClaim(id, origin, node, app.settings.watchSettings().revision, 1, admission.epoch)))
        return id
    }
    private fun foreground(text: String) = PhoneViewModel(app).sendRecognizedRequest(text, claim("r45-foreground", VoiceOrigin.PHONE))
    private fun background(text: String) = (PhoneBackgroundRuntime::class.java.getDeclaredField("devicePort").apply { isAccessible = true }.get(app.phoneWake) as WakeDevicePort).sendRecognized(text, claim("r45-background", VoiceOrigin.PHONE))
    private fun watch(text: String) = app.liveWatch.receive("watch-r45", JSONObject().put("v", 1).put("id", "r45-watch").put("op", "start").put("wake", true)
        .put("wake_claim_id", claim("r45-watch-claim", VoiceOrigin.WATCH, "watch-r45")).put("wake_revision", app.settings.watchSettings().revision).put("recognized", text).toString().toByteArray())
    private fun answered(start: (String) -> Unit) {
        conversation("alpha").also { id -> fake.scripts[id] = { listOf(FakeHermesDashboard.complete("alpha-done")) } }
        start("alpha 지금 몇 시야?")
        assertTrue(await(20_000) { app.live.state.value.ready })
        val m = media.last()
        m.assistant("3시예요. 더 필요해요?"); m.user("응"); m.delegate("d1")
        assertTrue("a voice clarification through the same Live connection", await { m.instructions("d1").isNotEmpty() })
        settle(); assertEquals("nothing is submitted", 0, fake.rawPrompts.size); assertTrue(app.live.active); assertEquals(1, media.size)
    }
    private fun unanswered(start: (String) -> Unit) {
        val alpha = conversation("alpha").also { id -> fake.scripts[id] = { listOf(FakeHermesDashboard.complete("alpha-done")) } }
        start("alpha 에 회의록 요약 부탁해")
        assertTrue(await(20_000) { app.live.state.value.ready })
        media.last().delegate("d1")
        assertTrue(await { fake.rawPrompts.size == 1 })
        assertEquals(alpha, fake.rawPrompts.single().first)
        assertEquals("🎙 alpha 에 회의록 요약 부탁해", fake.rawPrompts.single().second)
    }
    @Test fun anAnsweredForegroundWakeIsContext() = answered(::foreground)
    @Test fun anAnsweredBackgroundWakeIsContext() = answered(::background)
    @Test fun anAnsweredWatchWakeIsContext() = answered(::watch)
    @Test fun anUnansweredForegroundWakeSubmits() = unanswered(::foreground)
    @Test fun anUnansweredBackgroundWakeSubmits() = unanswered(::background)
    @Test fun anUnansweredWatchWakeSubmits() = unanswered(::watch)
}
