package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.every
import io.mockk.mockk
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
import java.util.Collections

/**
 * R146 F10/F11 on R48's composition: the real controller, follow lease, dialogue, repository, gateway port and canonical recovery over a
 * socket to the dashboard double (its HTTP client, refresh and 401s included). Simulated: the provider peer (its acknowledgements
 * included), the routing agent's decisions and the Data Layer. [FocusRoute] is a synthetic route whose focus edges the test drives, so
 * the controller's own pause/resume and loss handling run; it is not LiveAudioRoute (R56/R144 cover that one). An acknowledgement here
 * means provider context acceptance only, never physical hearing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneLiveCustodyR146RoboTest : PhoneRoboBase() {
    private class Setup(message: String) : IllegalStateException(message)
    /** R48's provider double: every append is acknowledged, and late report projections emit synthetic output. */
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
            speakTestReport(j, event)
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
        fun comments() = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }
    }
    /** A route whose focus edges and permanent loss the test delivers to the controller's own observer and loss callback. */
    private class FocusRoute(val lost: () -> Unit) : LiveRoute {
        @Volatile var focus: ((Boolean) -> Unit)? = null
        override fun open() = true
        override fun valid() = true
        override fun close() { focus = null }
        override fun observeFocus(listener: (Boolean) -> Unit) { focus = listener }
    }
    private val media = ArrayList<Media>()
    private val routes = ArrayList<FocusRoute>()
    private var now = 1000L
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { lost -> FocusRoute(lost).also { routes += it } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
    }
    @After fun tearDown() { fake.rejectAccessTokens = emptySet(); fake.turnBehavior = { "start_first" }; app.live.end(); settle(); baseTearDown() }

    private fun holding(alias: String): String = conversation(alias).also { id ->
        // The completion names its canonical message, as the gateway's does (R54 X1/G01 shape); finish() commits that same uid.
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete("$alias-done").let { (kind, payload) -> kind to payload.apply { put("message_uid", "u1") } }) }
        fake.turnBehavior = { if (it == id) "hold" else "start_first" }
    }
    private fun finish(id: String, uid: String) { if (!await { fake.heldTurns.containsKey(id) }) throw Setup("the work turn is not held"); fake.finishHeldTurn(id, uid, finalTimestamp = 1_800_000_000.0) }
    private fun ready(): Media { app.live.toggle(); if (!await { app.live.active && app.live.state.value.ready }) throw Setup("the Phone call did not become ready: ${app.live.state.value.status}"); return media.last() }
    private fun hangUp() { val call = app.live.callIdentity(); app.live.toggle(); if (!await { !app.live.active || app.live.callIdentity() != call }) throw Setup("the hang-up did not end the call") }
    private fun told(m: Media, words: String) = m.comments().count { it.getString("content").contains(words) }
    private fun said(m: Media, words: String, id: String? = null) = await { m.comments().any { c -> c.getString("content").contains(words) && (id == null || c.optString("delegation_id") == id) } }
    /** A routed request on the current call, accepted by its worker, whose turn is still held. */
    private fun acceptedWork(): Pair<String, Media> {
        val alpha = holding("alpha"); val m = ready()
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        if (!said(m, "accepted", "d1")) throw Setup("the handoff was not told")
        return alpha to m
    }
    private fun pause(r: FocusRoute) { (r.focus ?: throw Setup("the route has no focus observer"))(false); settle(); if (!app.live.state.value.focusPaused) throw Setup("the transient loss did not pause the call") }
    private fun resume(r: FocusRoute) { (r.focus ?: throw Setup("the route has no focus observer"))(true); settle(); if (!app.live.active || app.live.state.value.focusPaused) throw Setup("the gain did not resume the same call") }
    /** Longer than the follow's 2 s poll and the 500 ms lifetime loop that flushes owed notices. */
    private fun polls() { settle(); idle(3_000); settle(); idle(3_000); settle() }

    // ── F10: what becomes due during a transient pause is not appended (and so not acknowledged) until the call resumes ──

    @Test fun F10_01_anAnswerArrivingDuringAPhoneTransientPauseIsHeldThenToldOnceAfterTheGain() {
        val (alpha, m) = acceptedWork(); val r = routes.last()
        pause(r)
        finish(alpha, "u1"); polls()
        assertEquals("R146 F10: nothing owed is appended to the paused call's provider", 0, told(m, "alpha-done"))
        resume(r)
        assertTrue("R146 F10: after the revalidated gain the answer is told", said(m, "alpha-done"))
        polls()
        assertEquals("told exactly once", 1, told(m, "alpha-done")); assertEquals("never resent", 1, fake.rawPrompts.size)
    }
    @Test fun F10_02_aPermanentLossDuringThePauseLeavesTheAnswerOwedForTheNextCall() {
        val (alpha, m) = acceptedWork(); val r = routes.last()
        pause(r)
        finish(alpha, "u1"); polls()
        assertEquals("R146 F10: nothing owed is appended to the paused call's provider", 0, told(m, "alpha-done"))
        r.lost()
        if (!await { !app.live.active || media.size > 1 }) throw Setup("the permanent loss did not end the call")
        assertEquals("never settled on the lost call", 0, told(m, "alpha-done"))
        assertTrue("R146 F10: still owed, it reopens Live and is told there", await { media.size == 2 && app.live.state.value.ready } && said(media.last(), "alpha-done"))
        polls(); assertEquals("told once", 1, media.sumOf { told(it, "alpha-done") }); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun F10_03_liveOffDuringThePauseRevokesWithoutTellingTheHeldAnswerOrReopening() {
        val (alpha, m) = acceptedWork(); val r = routes.last()
        pause(r)
        finish(alpha, "u1"); polls()
        assertEquals("R146 F10: nothing owed is appended to the paused call's provider", 0, told(m, "alpha-done"))
        app.settings.saveWatchSettings(app.settings.watchSettings().copy(phoneLiveEnabled = false)); app.live.settingsChanged(); polls()
        assertFalse(app.live.active); assertEquals("no reopen after a revocation", 1, media.size)
        assertEquals("the revoked call never told it", 0, told(m, "alpha-done"))
    }

    // ── F11: an auth-terminal catalogue end with the account still present fences new work but keeps custody ───────────

    @Test fun F11_01_refreshAcceptedThenRetry401EndsTerminallyButKeepsTheDebtAndTextUntilRevalidated() {
        val (alpha, _) = acceptedWork(); hangUp()
        val scope = app.bodyScope() ?: throw Setup("no account scope")
        val seeded = app.liveTextHistory.begin(scope, "") ?: throw Setup("no Live text context lease")
        if (!app.liveTextHistory.save(seeded, listOf(LiveTextMessage("user", "R146 F11 saved words")))) throw Setup("context not saved")
        val refreshes = fake.refreshes
        // Every refresh is accepted and committed (same provider/user: the same display generation and scope), and every token it can
        // issue in this case is still rejected, so no later coalesced refresh of another reader silently recovers.
        fake.refreshAccepted = true; fake.rejectAccessTokens = setOf(fake.accessToken) + (2..12).map { "AT-" + (refreshes + it) }
        app.live.toggle()
        if (!await { fake.refreshes > refreshes && !app.live.active }) throw Setup("the catalogue refresh-then-401 did not end the call: ${app.live.state.value.status}")
        if (app.tokens.load() == null || app.bodyScope() != scope) throw Setup("the account must still be present for this case")
        assertTrue("R146 F11: the same-account auth end never purges the device-only Live text context",
            app.liveTextHistory.begin(scope, "")?.previous?.any { it.text == "R146 F11 saved words" } == true)
        fake.rejectAccessTokens = emptySet()
        val before = media.size
        finish(alpha, "u1"); polls()
        assertEquals("R146 F11: no automatic Live reopen before authority is genuinely revalidated", before, media.size)
        // The user's own next call reads a complete fresh catalogue: authority is revalidated, and the kept debt can then reopen.
        ready(); hangUp()
        assertTrue("R146 F11: the kept answer reopens Live after revalidation and is told", await { media.size == before + 2 && app.live.state.value.ready } && said(media.last(), "alpha-done"))
        assertEquals("never resent", 1, fake.rawPrompts.size)
    }
    @Test fun F11_02_aRejectedRefreshThatClearsTheTokensStillFollowsTheExistingSignOutPath() {
        val (alpha, _) = acceptedWork(); hangUp()
        fake.refreshAccepted = false; fake.rejectAccessTokens = setOf(fake.accessToken)
        app.live.toggle()
        if (!await { !app.live.active }) throw Setup("the rejected refresh did not end the call")
        if (app.tokens.load() != null) throw Setup("a rejected refresh must clear the tokens for this case")
        assertEquals("the existing account-gone end", "scope", app.live.state.value.endReason)
        val before = media.size
        fake.rejectAccessTokens = emptySet(); fake.refreshAccepted = true
        runCatching { finish(alpha, "u1") }; polls()
        assertEquals("nothing reopens for a signed-out account", before, media.size)
    }

    // ── F10 guards: a user Mute is not a delivery hold ──────────────────────────────────────────────────────────────

    @Test fun G10_01_aUserMuteIsNotADeliveryHoldAndTheAnswerIsToldAtOnce() {
        val (alpha, m) = acceptedWork()
        app.live.setMuted(true); settle()
        finish(alpha, "u1")
        assertTrue("a muted microphone still hears its answers", said(m, "alpha-done"))
        polls()
        // Failure-only metadata (C145 whole wp2 R54 X3 triage): which appends carried it, in send order, with their delegation binding.
        val carriers = m.comments().withIndex().filter { it.value.getString("content").contains("alpha-done") }
            .map { "#${it.index}:" + (if (it.value.isNull("delegation_id")) "null" else it.value.optString("delegation_id")) + ":" + it.value.getString("content").take(40) }
        assertEquals("told exactly once on the current call; carriers=$carriers", 1, told(m, "alpha-done"))
    }
}
