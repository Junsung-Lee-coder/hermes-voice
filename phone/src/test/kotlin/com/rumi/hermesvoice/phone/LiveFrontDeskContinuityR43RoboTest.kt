package com.rumi.hermesvoice.phone

import android.Manifest
import androidx.lifecycle.ViewModelProvider
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import java.util.Collections
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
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

/**
 * Live as the conversational front desk: direct conversation needs no destination or submit; routing keeps the same connected call while delegated work is pending
 * and returns; the routed conversation's progress and final enter that same Live through supported appends. Real PhoneLiveVoiceController, PhoneLiveFollow, PhoneViewModel
 * and AppSessionRepository. Simulated: the provider peer and the dashboard. This proves the app's instructions and wiring; what the provider's model says or hears is not run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveFrontDeskContinuityR43RoboTest : PhoneRoboBase() {
    private var now = 1000L
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        var history: JSONArray = JSONArray()
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.history = history; this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).put("start_ms", 0).put("end_ms", 1).toString())
            speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() { closed = true }
        private fun transcript(type: String, text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", type).put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun user(text: String) = transcript("session.input_transcript.delta", text)
        fun assistant(text: String) = transcript("session.output_transcript.delta", text)
        fun delegate(id: String) { event?.invoke(JSONObject().put("type", "session.delegation.created").put("offset_ms", clock + 1).put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString()) }
        fun appended(type: String, text: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == type && it.optString("content").contains(text) }
        fun instructions() = (0 until history.length()).map { history.getJSONObject(it) }.filter { it.getString("role") == "developer" }.joinToString("\n") { it.getJSONArray("content").getJSONObject(0).getString("text") }
    }
    private val media = ArrayList<Media>()
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
    }
    @After fun tearDown() { app.live.end(); settle(); baseTearDown() }
    private fun ready(origin: VoiceOrigin = VoiceOrigin.PHONE): Media {
        if (origin == VoiceOrigin.WATCH) assertTrue(startWatchLive("watch-node"))
        else assertTrue(app.live.start(origin))
        assertTrue(await { app.live.state.value.ready })
        return media.last()
    }
    private fun viewModel(): PhoneViewModel {
        controller = Robolectric.buildActivity(MainActivity::class.java).create()
        idle(300); settle()
        return ViewModelProvider(controller!!.get())[PhoneViewModel::class.java]
    }
    private fun reconcile() {
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }
        assertTrue("actual canonical reconciliation returned", await { done.get() })
    }
    private fun idleOut() { now += app.settings.watchSettings().liveIdleSeconds * 1000L; app.live.checkLifetime() }

    @Test fun C01_theFrontDeskLetsLiveAnswerDirectlyWithoutChoosingADestination() {
        conversation("alpha")
        val text = ready().instructions()
        assertTrue(text.startsWith("You are the conversational session front desk"))
        for (word in listOf("small talk", "brainstorm", "arithmetic")) assertTrue("direct conversation: $word", text.contains(word))
        assertTrue("delegation is for actual backend work", text.contains("Delegate to client only"))
        assertTrue("new conversational input is answered while work runs", text.contains("Listen while waiting; answer new conversational input normally."))
        assertFalse("a destination is no longer the first thing every conversation needs", text.contains("Find out which listed Hermes conversation the request belongs to"))
        assertTrue("the routing agent writes the request and chooses", text.contains("routing agent") && text.contains("You never choose a conversation"))
        assertFalse("the user is not made to repeat a sentence or a title", text.contains("repeat the whole request") || text.contains("must say the listed conversation"))
    }

    @Test fun C02_ordinaryConversationSubmitsNothingAndKeepsTheCall() {
        conversation("alpha")
        val m = ready()
        m.user("2 더하기 2는?"); m.assistant("4예요"); m.user("좋아, 아이디어 좀 내 줘"); m.assistant("이런 건 어때요")
        settle()
        assertTrue("no Hermes submit for direct conversation", fake.prompts.isEmpty())
        assertEquals(null, app.live.state.value.boundSessionId)
        assertTrue(app.live.active && !m.closed && media.size == 1)
    }

    @Test fun C03_aDelegationOfPlainConversationIsSteeredBackToADirectAnswerNotADestination() {
        conversation("alpha")
        val m = ready()
        m.user("오늘 기분 어때"); m.delegate("d1")
        assertTrue(await { m.appended("session.instructions.append", "answer it directly").isNotEmpty() })
        settle()
        assertTrue("nothing is submitted", fake.prompts.isEmpty())
        assertTrue("the call stays", app.live.active && media.size == 1)
    }

    @Test fun C04_oneConnectedCallSurvivesRoutingWhileWorkIsPendingAndTheReplyEntersThatSameLive() {
        val alpha = conversation("alpha")
        val model = viewModel()
        val m = ready()
        val identity = app.live.callIdentity()
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue("the routed request is submitted once", await { fake.prompts.size == 1 && app.live.state.value.boundSessionId == alpha })
        m.user("그동안 다른 얘기 하자"); m.assistant("네, 좋아요")
        now += 1000; settle()
        fake.injectFinalRow(alpha, "routed-final-answer", 1_800_000_000.0, "final-r43")
        assertTrue("the routed answer enters the same Live as commentary", await { m.appended("session.commentary.append", "routed-final-answer").size == 1 })
        assertEquals("one provider connection", 1, media.size)
        assertFalse(m.closed)
        assertEquals("one connected call", identity, app.live.callIdentity())
        assertTrue(app.live.active && app.live.state.value.ready)
        assertEquals("Live speaks through Live media only", 0, fake.speakRequests.get())
        assertEquals(1, fake.prompts.size)
        assertEquals("work and transport do not navigate", null, model.state.value.selected?.storedSessionId)
    }

    @Test fun C05_theRoutedConversationsProgressEntersAsThinkingAndItsFinalAsCommentary() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("direct-final")) }
        val m = ready()
        m.user("alpha 에 요약 부탁해"); m.delegate("d1")
        assertTrue(await { m.appended("session.commentary.append", "direct-final").size == 1 })
        fake.injectRow(alpha, "assistant", "progress-words")
        assertTrue("non-final progress stays context, not spoken as a final", await { m.appended("session.thinking.append", "progress-words").isNotEmpty() })
        assertTrue(m.appended("session.commentary.append", "progress-words").isEmpty())
        assertEquals(1, media.size); assertFalse(m.closed)
    }

    @Test fun C06_aWatchOriginCallIsAlsoKeptThroughRouting() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("watch-routed-final")) }
        val m = ready(VoiceOrigin.WATCH)
        m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await { m.appended("session.commentary.append", "watch-routed-final").size == 1 })
        assertEquals(1, media.size); assertFalse(m.closed); assertTrue(app.live.active)
    }

    @Test fun C07_autoOpeningTheRoutedConversationDoesNotRevokeTheCallsLateAnswerFollow() {
        val alpha = conversation("alpha"); conversation("beta")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("first-reply")) }
        val model = viewModel()
        val m = ready()
        m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await { app.live.state.value.boundSessionId == alpha && !app.live.state.value.working })
        assertTrue(app.routedOpen.tryEmit(alpha))
        assertTrue("the routed conversation opened", await { model.state.value.selected?.storedSessionId == alpha && !model.state.value.opening })
        assertTrue("the auto-open is not a user navigation of the call", app.live.active && !m.closed && media.size == 1)
        idleOut()
        assertFalse(app.live.active)
        assertEquals("idle", app.live.state.value.endReason)
        fake.injectFinalRow(alpha, "late-after-auto-open", 1_800_000_000.0, "late-auto")
        reconcile()
        assertTrue("the late answer still resumes Live", await(20_000) { media.size == 2 && app.live.state.value.ready })
        assertTrue(await { media.last().appended("session.commentary.append", "late-after-auto-open").size == 1 })
    }

    @Test fun C08_autoOpeningDuringAnAutomaticResumeDoesNotCloseIt() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("first-reply")) }
        val model = viewModel()
        val m = ready()
        m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await { app.live.state.value.boundSessionId == alpha && !app.live.state.value.working })
        idleOut()
        fake.injectFinalRow(alpha, "resume-final", 1_800_000_000.0, "resume-r43")
        reconcile()
        assertTrue(await(20_000) { media.size == 2 && app.live.state.value.ready })
        val resumed = media.last()
        assertTrue(app.routedOpen.tryEmit(alpha))
        assertTrue(await { model.state.value.selected?.storedSessionId == alpha && !model.state.value.opening })
        settle()
        assertTrue("the resumed connection stays", app.live.active && !resumed.closed && media.size == 2)
        assertTrue(await { resumed.appended("session.commentary.append", "resume-final").size == 1 })
    }

    @Test fun C09_theUsersOwnNavigationDoesNotLoseTheSessionsReturn() {
        val alpha = conversation("alpha"); val beta = conversation("beta")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("first-reply")) }
        val model = viewModel()
        val m = ready()
        m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await { app.live.state.value.boundSessionId == alpha && !app.live.state.value.working })
        model.onUserNavigated(); model.open(app.wiring().core.sessions.activeConversation(beta)!!)
        assertTrue(await { model.state.value.selected?.storedSessionId == beta })
        assertTrue("a manual call itself is not closed by the user's navigation, as before", app.live.active && !m.closed)
        idleOut()
        fake.injectFinalRow(alpha, "still-returned", 1_800_000_000.0, "still-returned")
        reconcile()
        assertTrue("navigation is no revocation of work the session has", await { media.size == 2 && app.live.state.value.ready })
    }

    @Test fun C13_aClearedSelectionDoesNotLoseTheSessionsReturn() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("first-reply")) }
        val model = viewModel()
        model.open(app.wiring().core.sessions.activeConversation(alpha)!!)
        assertTrue(await { app.selectedConversationId == alpha })
        val m = ready()
        m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await { app.live.state.value.boundSessionId == alpha && !app.live.state.value.working })
        app.selectedConversationId = null
        idleOut()
        fake.injectFinalRow(alpha, "after-clear", 1_800_000_000.0, "after-clear")
        reconcile()
        assertTrue(await { media.size == 2 && app.live.state.value.ready })
    }

    @Test fun C10_anExplicitEndAfterRoutingStaysEndedAndAcceptedWorkGoesOn() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("first-reply")) }
        val m = ready()
        m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await { app.live.state.value.boundSessionId == alpha && !app.live.state.value.working })
        app.live.end(); settle()
        assertFalse(app.live.active)
        fake.injectFinalRow(alpha, "after-stop", 1_800_000_000.0, "after-stop")
        reconcile(); settle()
        assertEquals("explicit Stop never reopens", 1, media.size)
        assertEquals(1, fake.prompts.size)
        assertFalse(app.live.active)
    }

    @Test fun C11_backendPollingIsNotAKeepaliveAndTheIdleAndCapPoliciesAreUnchanged() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("first-reply")) }
        val m = ready()
        m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await { app.live.state.value.boundSessionId == alpha && !app.live.state.value.working })
        fake.injectRow(alpha, "assistant", "progress")
        assertTrue(await { m.appended("session.thinking.append", "progress").isNotEmpty() })
        idleOut()
        assertFalse("backend progress did not extend genuine inactivity", app.live.active)
        assertEquals("idle", app.live.state.value.endReason)
    }

    @Test fun C12_noSecondDelegationIsSubmittedWhileOneIsWorking() {
        val alpha = conversation("alpha")
        val release = java.util.concurrent.CountDownLatch(1)
        fake.turnBehavior = { "async_hold" }
        fake.submitReplyFault = { _ -> release.await(15, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            val m = ready()
            m.user("alpha 에 부탁해"); m.delegate("d1")
            assertTrue(await { fake.prompts.size == 1 && app.live.state.value.working })
            m.user("alpha 에 또 부탁해"); m.delegate("d2"); settle()
            assertEquals("no resubmit, one at a time", 1, fake.prompts.size)
            assertTrue(m.appended("session.commentary.append", "already pending").isNotEmpty())
            assertEquals(alpha, fake.prompts.single().first)
            assertTrue(app.live.active && !m.closed)
        } finally { release.countDown(); fake.submitReplyFault = null }
    }
}
