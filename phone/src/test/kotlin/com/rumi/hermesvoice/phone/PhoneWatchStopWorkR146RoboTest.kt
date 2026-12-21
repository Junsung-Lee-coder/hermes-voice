package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.every
import io.mockk.mockk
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
import java.util.Base64
import java.util.Collections

/**
 * R146 F4, consumer half of a cross-module pair. The Watch's ACTUAL v1 Start and End control bytes (WatchStopAndWakeR146RoboTest,
 * exported unchanged by the native runner into the consumer's TEMP parent) enter the real PhoneLiveWatchControl while a delegated
 * request of that Watch call is still being routed. The paired Phone consumer is unchanged v44 behaviour (R48 H1/H3): a Watch
 * notification Stop is a hang-up that keeps already accepted work and its owed delivery; a genuine Watch Live OFF takes it back.
 * Real controller, follow lease, dialogue, repository and gateway port over the dashboard double; synthetic provider/routing/media.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneWatchStopWorkR146RoboTest : PhoneRoboBase() {
    private class Setup(message: String) : IllegalStateException(message)
    /** R48's provider double: the call's own events and acknowledgements, no media. */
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
        fun user(text: String) { val start = clock; clock += 100
            event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
    }
    private val media = ArrayList<Media>()
    private var now = 1000L
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
    }
    @After fun tearDown() { fake.liveRouterBehavior = "start_first"; fake.turnBehavior = { "start_first" }; app.live.end(); settle(); baseTearDown() }

    /** Runner-only uploaded output of the real Watch producer, never part of production settings. R146 R2: consumed only with this run's
     *  exact Watch producer scope; absent, stale or foreign input is a Setup failure. */
    private fun watchControls(name: String): Pair<ByteArray, ByteArray> {
        val j = R146ProducerScope.fixture(name, "r146-watch-controls/1") { Setup(it) }
        val start = Base64.getDecoder().decode(j.getString("start")); val end = Base64.getDecoder().decode(j.getString("end"))
        val s = JSONObject(String(start, Charsets.UTF_8)); val e = JSONObject(String(end, Charsets.UTF_8))
        if (s.optString("op") != "start" || e.optString("op") != "end" || s.getString("id") != e.getString("id")) throw Setup("not one actual Watch control's Start and End")
        return start to end
    }
    /** The actual Watch Start opens a Watch call; a delegated request is held at its routing turn; the actual Watch End arrives. */
    private fun delegatedThenTheWatchEnds(name: String): String {
        val alpha = conversation("alpha").also { id -> fake.scripts[id] = { listOf(FakeHermesDashboard.complete("alpha-done")) } }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val (start, end) = watchControls(name)
        app.liveWatch.receive("watch-node", start)
        if (!await { app.live.state.value.ready && app.live.state.value.origin == VoiceOrigin.WATCH }) throw Setup("the actual Watch Start did not open a ready Watch call: ${app.live.state.value.status}")
        val m = media.last(); fake.liveRouterBehavior = "hold"
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        if (!await { fake.liveRouterPrompts.toList().lastOrNull()?.first?.let { fake.heldTurns.containsKey(it) } == true }) throw Setup("the routing turn is not pending")
        app.liveWatch.receive("watch-node", end)
        if (!await { m.closed && !app.live.active }) throw Setup("the actual Watch End did not end the media call")
        if (fake.rawPrompts.isNotEmpty()) throw Setup("nothing may be submitted before the routing turn answers")
        fake.liveRouterBehavior = "start_first"; fake.finishHeldTurn(fake.liveRouterPrompts.toList().last().first)
        return alpha
    }

    @Test fun F4_01_theActualWatchNotificationStopKeepsTheRoutedRequestAndItsOwedDeliveryAsInV44() {
        val alpha = delegatedThenTheWatchEnds("r146-watch-controls-stop.json")
        assertTrue("R146 F4: the Watch notification Stop is the v44 hang-up, so the authorised request continues", await { fake.rawPrompts.size == 1 })
        assertEquals(alpha, fake.rawPrompts.single().first); assertEquals("🎙 회의록을 요약해 줘", fake.rawPrompts.single().second)
        assertTrue("its owed handoff reopens Live for the same Watch", await { media.size == 2 && app.live.state.value.ready })
        assertEquals(VoiceOrigin.WATCH, app.live.state.value.origin)
        settle(); assertEquals("never resent", 1, fake.rawPrompts.size)
    }

    @Test fun F4_02_theActualWatchLiveOffTakesThatRequestBackAndReopensNothing() {
        delegatedThenTheWatchEnds("r146-watch-controls-off.json")
        settle(); idle(1000); settle()
        assertEquals("R146 F4 guard: a genuine Watch Live OFF revokes the request being routed", 0, fake.rawPrompts.size)
        assertEquals("no reopen for revoked work", 1, media.size)
    }
}
