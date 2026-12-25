package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.net.HistoryMessage
import com.rumi.hermesvoice.core.net.HistoryPage
import com.rumi.hermesvoice.phone.live.LiveDebtKey
import com.rumi.hermesvoice.phone.live.LiveRowRule
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.PlaybackTarget
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.LiveWork
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceController
import kotlinx.coroutines.runBlocking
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

/**
 * A process restart: what is owed survives on this Phone and a new controller picks it up under the same account, origin and current holds. A second controller stands in for the new process; provider peer and OS admission are simulated.
 * This uses restore symbols new to this change, so it has no predecessor run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveReturnRecoveryR48RoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        @Volatile var history: JSONArray = JSONArray()
        @Volatile var acks = true
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.history = history; this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (acks && type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            if (acks) speakTestReport(j, event)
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
        fun comments() = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }
        fun commentary(id: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" && it.optString("delegation_id") == id }
    }
    private val media = ArrayList<Media>()
    private val finalUid = "alpha-final"
    private var now = 1000L
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs = { now }
        wire(app.live)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
    }
    private fun wire(c: PhoneLiveVoiceController) {
        c.transportFactory = { Media().also { media += it } }
        c.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        c.admission = { c.admitted(it) }
    }
    @After fun tearDown() { fake.refuseGatewayUpgrades = false; fake.turnBehavior = { "start_first" }; app.live.end(); settle(); baseTearDown() }
    private fun newProcess() = PhoneLiveVoiceController(app).also { c -> c.monotonicMs = { now }; wire(c) }
    private fun said(m: Media, words: String) = await { m.comments().any { it.getString("content").contains(words) } }
    /** Work accepted, hung up, its result not in yet. */
    private fun owed(messageUid: String? = null): String {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = {
            val completion = FakeHermesDashboard.complete("alpha-done")
            messageUid?.let { completion.second.put("message_uid", it) }
            listOf(completion)
        }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        app.live.toggle()
        assertTrue(await { app.live.state.value.ready })
        val m = media.last()
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue(said(m, "accepted"))
        app.live.toggle()
        assertTrue(await { !app.live.active })
        return alpha
    }
    // The chat collector ends its exact activity slot after releasing the turn and
    // marking the accepted record idle. Teardown no longer publishes a failure banner.
    private fun disconnectReader(session: String) {
        val activity = app.wiring().core.activity
        assertTrue("the old reader started", await { activity.snapshot().bubbles.any { it.sessionId == session } })
        val key = activity.snapshot().bubbles.single { it.sessionId == session }.key
        fake.refuseGatewayUpgrades = true
        fake.dropGateway()
        app.live.end()
        assertTrue("the old reader is gone", await(20_000) { key in activity.snapshot().closed })
    }
    private fun page(id: String) = runBlocking { app.wiring().core.sessions.history(id, 30) }

    /** The new process owns the app's controller, which is what the reconciler reports to. */
    private fun becomeLive(c: PhoneLiveVoiceController) { for (f in PhoneApp::class.java.declaredFields) if (f.name == "liveLazy" || f.name == "live\$delegate") { f.isAccessible = true; f.set(app, lazyOf(c)) } }
    @Test fun aResultTheReconcilerFindsAfterARestartReopensLiveWithoutResending() {
        val alpha = owed()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        val saved = app.localStore.getString("live_returns_v1")!!
        // The process dies: its reader goes with it, and the turn finishes while nothing is listening.
        disconnectReader(alpha)
        fake.finishHeldTurn(alpha)
        app.localStore.putString("live_returns_v1", saved)
        val scope = app.bodyScope()!!
        val c = newProcess(); becomeLive(c)
        assertTrue("what was owed came back", c.restoreReturns(scope))
        fake.refuseGatewayUpgrades = false
        assertTrue("reopened", await(15_000) { app.wiring().core.reconcileAccepted(); media.size == 2 && c.state.value.ready })
        assertTrue(said(media.last(), "alpha-done"))
        assertEquals(1, fake.rawPrompts.size)
        c.end(); settle()
    }
    @Test fun aRestoredWatchCallStaysTextOnlyBecauseItsControlDiedWithTheProcess() {
        val scope = app.bodyScope()!!
        // What a Watch call's hang-up saved, from the real writer, handed to a process that has no control for it.
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        val alpha = conversation("alpha"); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        assertTrue(startWatchLive("watch-node"))
        assertTrue(await { app.live.state.value.ready })
        val m = media.last(); m.acks = false
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue(said(m, "accepted"))
        app.live.end("Ended from Watch; Hermes work continues", kind = "hangup")
        val saved = app.localStore.getString("live_returns_v1")!!
        app.live.end(); settle(); media.clear()
        app.localStore.putString("live_returns_v1", saved)
        val c = newProcess()
        // This synthetic graph replacement must also replace the process-local Watch control.
        // A real public Start above now owns it; retaining that old object would not model its death.
        becomeLive(c)
        PhoneApp::class.java.getDeclaredField("liveWatch\$delegate").apply { isAccessible = true }
            .set(app, lazyOf(com.rumi.hermesvoice.phone.live.PhoneLiveWatchControl(app)))
        assertTrue(c.restoreReturns(scope))
        settle()
        assertEquals("no Watch media without its control", 0, media.size); assertFalse(c.active)
        assertFalse(c.state.value.status.contains("saved"))
        assertFalse(c.state.value.status.contains("handed to alpha"))
        assertTrue(c.follow.noticesFor(scope, VoiceOrigin.WATCH, "watch-node", "", true).isEmpty())
    }
    @Test fun aSignOutInAProcessThatNeverRestoredStillForgets() {
        owed()
        val scope = app.bodyScope()!!
        val c = newProcess()
        c.end("Sign-in or connection scope changed")
        assertFalse(newProcess().restoreReturns(scope))
    }
    @Test fun liveOffBeforeRestoreKeepsTextWithoutRetryWhenLiveIsEnabled() {
        app.laterConsent.enabled = false
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alpha = owed(finalUid)
        val scope = app.bodyScope()!!
        val speechBefore = fake.speakRequests.get()
        val c = restartWithCompletedWork(alpha)
        val model = PhoneViewModel(app)
        model.setLiveMode(VoiceOrigin.PHONE, false)
        assertTrue(c.restoreReturns(scope))
        fake.refuseGatewayUpgrades = false
        val notifications = app.getSystemService(NotificationManager::class.java)
        assertTrue("the restored final settles as text", await(15_000) {
            app.wiring().core.reconcileAccepted()
            val saved = app.localStore.getString("live_returns_v1").orEmpty()
            val leases = if (saved.isBlank()) JSONArray() else JSONObject(saved).getJSONArray("leases")
            (0 until leases.length()).map { leases.getJSONObject(it) }.any {
                it.optString("session") == alpha && it.getJSONArray("suppressed_rows").length() > 0
            }
        })
        assertFalse(c.state.value.status.contains("saved"))
        assertTrue(notifications.activeNotifications.none { it.id == ReplyAlertNotifier.LIVE_NOTICE_ID })
        val history = page(alpha)
        val reply = history.messages.single { it.final && it.text == "alpha-done" && it.messageUid == finalUid }
        val identity = app.outputHandoff.identity(scope, alpha, reply.rowId, reply.messageUid)
        assertEquals(speechBefore, fake.speakRequests.get())
        assertFalse(c.active)
        assertEquals(1, media.size)

        model.setLiveMode(VoiceOrigin.PHONE, true)
        c.onSessionMessages(scope, history)
        c.onForeground()
        settle()
        assertFalse(app.outputHandoff.told(identity))
        assertEquals(0, media.sumOf { m -> m.comments().count { it.getString("content").contains("alpha-done") } })
        assertEquals(1, media.size)
        assertEquals(speechBefore, fake.speakRequests.get())
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun anExpiredRestoreSilentlyDropsOnlyTheDelivery() {
        val alpha = conversation("alpha"); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.live.toggle()
        assertTrue(await { app.live.state.value.ready })
        val m = media.last(); m.acks = false
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue(said(m, "accepted"))
        app.live.toggle()
        val saved = app.localStore.getString("live_returns_v1")!!
        app.live.end(); settle()
        app.localStore.putString("live_returns_v1", saved.replace(Regex("\"until_wall\":\\d+"), "\"until_wall\":1"))
        val c = newProcess()
        assertFalse(c.restoreReturns(app.bodyScope()!!))
        settle()
        val posted = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).activeNotifications.map { it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString() }
        assertFalse(posted.any { it.contains("handed to alpha") })
        assertTrue(app.localStore.getString("live_returns_v1").isNullOrBlank())
        assertEquals(1, media.size)
    }
    @Test fun anOwedHandoffSurvivesARestart() {
        val alpha = conversation("alpha"); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        app.live.toggle()
        assertTrue(await { app.live.state.value.ready })
        val m = media.last(); m.acks = false
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue(said(m, "accepted"))
        app.live.toggle()
        // The process dies here, with what it saved: the old controller reopens nothing, and the new one finds those bytes.
        val saved = app.localStore.getString("live_returns_v1")!!
        app.live.end(); settle(); assertEquals(1, media.size)
        app.localStore.putString("live_returns_v1", saved)
        val c = newProcess()
        assertTrue(c.restoreReturns(app.bodyScope()!!))
        assertTrue(await { media.size == 2 && c.state.value.ready })
        assertTrue("still owed after the restart", said(media.last(), "accepted"))
        assertEquals(1, fake.rawPrompts.size)
        c.end(); settle()
    }
    @Test fun overflowRefusalPreservesAnUnfinishedRowAndANewFinalBetweenAdmittedRows() {
        val session = conversation("overflow")
        val scope = requireNotNull(app.bodyScope())
        val key = LiveDebtKey(scope, session, VoiceOrigin.PHONE, null)
        val follow = app.live.follow
        fun row(id: Long, reason: String = "stop") = HistoryMessage(id, "assistant", "reply-$id", 100.0, finishReason = reason)
        fun page(rows: List<HistoryMessage>) = HistoryPage(session, rows, rows.size, rows.map { it.rowId })
        follow.bind(key, page(listOf(row(5, "length"))), now)
        follow.ended("idle", wasActive = true, liveOff = false)
        var attempts = 0
        app.live.admission = {
            attempts++
            if (attempts == 1) follow.page(scope, page(listOf(row(39))), now)
            throw IllegalStateException("synthetic OS refusal")
        }
        follow.page(scope, page((6L..38L).map { row(it) } + row(40)), now)
        assertTrue("39 arrived during setup and got its own first attempt", await { attempts == 2 && !app.live.active })
        assertEquals(LiveRowRule.SKIP, follow.rowRule(scope, session, 38))
        assertEquals(LiveRowRule.SKIP, follow.rowRule(scope, session, 40))
        assertEquals(LiveRowRule.TELL, follow.rowRule(scope, session, 5))
        val cold = newProcess()
        cold.admission = { attempts++; throw IllegalStateException("synthetic OS refusal") }
        assertTrue(cold.restoreReturns(scope))
        cold.follow.page(scope, page(listOf(row(5))), now)
        assertTrue("the pre-cursor final gets its own first attempt", await { attempts == 3 && !cold.active })
        assertEquals(LiveRowRule.SKIP, cold.follow.rowRule(scope, session, 5))
        cold.follow.page(scope, page((5L..40L).map { row(it) }), now)
        cold.onForeground(); settle()
        assertEquals(3, attempts)
        assertTrue(media.isEmpty())
    }

    @Test fun repeatedRefusedPageCannotHideARawGapFilledAfterRestore() {
        val session = conversation("gap")
        val scope = requireNotNull(app.bodyScope())
        val key = LiveDebtKey(scope, session, VoiceOrigin.PHONE, null)
        val follow = app.live.follow
        fun row(id: Long) = HistoryMessage(id, "assistant", "reply-$id", 100.0, finishReason = "stop")
        follow.bind(key, HistoryPage(session, listOf(row(5)), 1, listOf(5L)), now)
        follow.ended("idle", wasActive = true, liveOff = false)
        var attempts = 0
        app.live.admission = { attempts++; throw IllegalStateException("synthetic OS refusal") }
        // A blank assistant stop is present in raw IDs only.
        val raw = (6L..40L).toList()
        val gap = HistoryPage(session, raw.filterNot { it == 39L }.map(::row), raw.size, raw)
        follow.page(scope, gap, now)
        assertTrue(await { attempts == 1 && !app.live.active })
        follow.page(scope, gap, now)
        settle()
        assertEquals(1, attempts)
        val cold = newProcess()
        cold.admission = { attempts++; throw IllegalStateException("synthetic OS refusal") }
        assertTrue(cold.restoreReturns(scope))
        assertEquals(LiveRowRule.SKIP, cold.follow.rowRule(scope, session, 40))
        val filled = gap.copy(messages = raw.map(::row))
        cold.follow.page(scope, filled, now)
        assertTrue("the gap gets its first attempt", await { attempts == 2 && !cold.active })
        assertEquals(LiveRowRule.SKIP, cold.follow.rowRule(scope, session, 39))
        cold.follow.page(scope, filled, now)
        cold.onForeground(); settle()
        assertEquals(2, attempts)
        assertTrue(media.isEmpty())
    }

    @Test fun anAssistantStopFilledAfterSuccessfulCatchupAndRestartGetsItsFirstOffer() {
        val session = conversation("gap")
        val scope = requireNotNull(app.bodyScope())
        val key = LiveDebtKey(scope, session, VoiceOrigin.PHONE, null)
        val follow = app.live.follow
        fun page(body: String) = HistoryPage.parse(JSONObject().put("session_id", session).put("messages", JSONArray()
            .put(JSONObject().put("role", "assistant").put("id", 6).put("finish_reason", "stop").put("content", body))
            .put(JSONObject().put("role", "assistant").put("id", 7).put("finish_reason", "stop").put("content", "newer"))))
        follow.bind(key, HistoryPage(session, emptyList(), 1, listOf(5L)), now)
        follow.page(scope, page(""), now)
        assertEquals(setOf(7L), follow.rowsOwed(key))
        follow.handed(scope, session, 7)
        follow.checkpoint(scope, session, 7)
        follow.ended("idle", wasActive = true, liveOff = false)
        val cold = newProcess()
        var attempts = 0
        cold.admission = { attempts++; throw IllegalStateException("synthetic OS refusal") }
        assertTrue(cold.restoreReturns(scope))
        assertEquals(7L, cold.follow.cursor(key))
        cold.follow.page(scope, page(""), now)
        assertEquals(0, attempts)
        cold.follow.page(scope, page("filled"), now)
        assertTrue(await { attempts == 1 && !cold.active })
        assertEquals(LiveRowRule.SKIP, cold.follow.rowRule(scope, session, 6))
        cold.follow.page(scope, page("filled"), now)
        cold.onForeground(); settle()
        assertEquals(1, attempts)
        assertTrue(media.isEmpty())
    }

    @Test fun manualDelegationCannotConsumeAnUnconfirmedAutomaticReportAsHistory() {
        val session = conversation("alpha")
        val scope = requireNotNull(app.bodyScope())
        val key = LiveDebtKey(scope, session, VoiceOrigin.PHONE, null)
        val follow = app.live.follow
        follow.bind(key, page(session), now)
        follow.ended("idle", wasActive = true, liveOff = false)
        app.live.transportFactory = { Media().also { it.acks = false; media += it } }
        fake.injectFinalRow(session, "pending-final", 1_800_000_000.0, "pending-uid")
        val history = page(session)
        val row = history.messages.single { it.messageUid == "pending-uid" }.rowId
        follow.page(scope, history, now)
        assertTrue(await { media.size == 1 && app.live.listenOnly && app.live.automaticCall })
        assertTrue(said(media.first(), "pending-final"))
        fake.scripts[session] = { listOf(FakeHermesDashboard.complete("new result")) }
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route")
            .put("destination", "alpha").put("request", "new request").toString() }
        fake.turnBehavior = { if (it == session) "hold" else "start_first" }
        assertTrue(app.live.start())
        assertTrue(await { media.size == 2 && app.live.state.value.ready && !app.live.automaticCall })
        val manual = media.last()
        manual.user("new request"); manual.delegate("new")
        assertTrue(await { fake.heldTurns.containsKey(session) })
        assertTrue("unchanged poll offers the exact earlier report", said(manual, "pending-final"))
        assertFalse(manual.sends.any { it.contains("session.thinking.append") && it.contains("pending-final") })
        assertTrue(row in follow.rowsOwed(key))
        val identity = requireNotNull(app.outputHandoff.identity(scope, session, row, "pending-uid"))
        assertFalse(app.outputHandoff.told(identity))
        app.live.end(kind = "hangup", confirmed = true)
        val saved = requireNotNull(app.localStore.getString("live_returns_v1"))
        app.live.end(); settle()
        app.localStore.putString("live_returns_v1", saved)
        val cold = newProcess(); becomeLive(cold)
        assertTrue(cold.restoreReturns(scope))
        assertTrue(row in cold.follow.rowsOwed(key))
        assertTrue(await(15_000) { app.outputHandoff.told(identity) })
        assertEquals(1, media.last().comments().count { it.optString("content").contains("pending-final") })
        assertEquals(1, fake.rawPrompts.size)
    }

    @Test fun deathDuringSecondSilentOfferPreservesTheLimitAndTheNextManualDelivery() {
        val session = conversation("restart")
        val scope = requireNotNull(app.bodyScope())
        val key = LiveDebtKey(scope, session, VoiceOrigin.PHONE, null)
        app.live.follow.bind(key, page(session), now)
        app.live.follow.ended("idle", wasActive = true, liveOff = false)
        app.live.transportFactory = { Media().also { it.acks = false; media += it } }
        fake.injectFinalRow(session, "restart-final", 1_800_000_000.0, "restart-uid")
        val history = page(session)
        val row = history.messages.single { it.messageUid == "restart-uid" }.rowId
        val identity = requireNotNull(app.outputHandoff.identity(scope, session, row, "restart-uid"))
        app.live.follow.page(scope, history, now)
        assertTrue(await { media.size == 1 && app.live.automaticCall })
        assertTrue(said(media.single(), "restart-final"))
        app.live.end(kind = "provider", confirmed = true)
        assertTrue(await { media.size == 2 && app.live.automaticCall })
        assertTrue(said(media.last(), "restart-final"))
        // Save at dispatch. The lost process never runs a second preserving teardown.
        val saved = requireNotNull(app.localStore.getString("live_returns_v1"))
        app.live.end(); settle()
        app.localStore.putString("live_returns_v1", saved)
        val cold = newProcess(); becomeLive(cold)
        assertTrue(cold.restoreReturns(scope))
        cold.follow.page(scope, history, now)
        cold.onForeground(); settle()
        assertFalse(cold.active)
        assertEquals(2, media.size)
        assertTrue(row in cold.follow.rowsOwed(key))
        assertFalse(app.outputHandoff.told(identity))
        assertTrue(cold.start())
        assertTrue(await { media.size == 3 && cold.state.value.ready && !cold.automaticCall })
        cold.bindSession(session)
        assertTrue(await { app.outputHandoff.told(identity) })
        assertEquals(1, media.last().comments().count { it.optString("content").contains("restart-final") })
        assertTrue(fake.rawPrompts.isEmpty())
    }

    @Test fun aCappedRowCannotRewindATruncatedScanAheadOfNewWork() {
        val session = conversation("truncated")
        val scope = requireNotNull(app.bodyScope())
        fake.injectFinalRow(session, "capped-final", 1_800_000_000.0, "capped")
        val first = page(session).messages.single { it.messageUid == "capped" }.rowId
        // Visible in history and the catch-up buffer, but no provider packets.
        repeat(1_000) { fake.injectFinalRow(session, "step", 1_800_000_001.0, "step-$it", reason = "tool_calls") }
        fake.injectFinalRow(session, "new-final", 1_800_000_002.0, "independent")
        val last = page(session).messages.single { it.messageUid == "independent" }.rowId
        assertTrue(last - first > 1_000)
        val lease = JSONObject().put("origin", "PHONE").put("session", session).put("returning", true)
            .put("until_wall", System.currentTimeMillis() + 180_000).put("through", first - 1)
            .put("owed", JSONArray(listOf(first, last))).put("work_rows", JSONArray(listOf(first)))
            .put("automatic_offers", JSONArray().put(JSONArray().put(first).put(2)))
        app.localStore.putString("live_returns_v1", JSONObject().put("scope", scope)
            .put("leases", JSONArray().put(lease)).toString())
        val cold = newProcess(); becomeLive(cold)
        assertTrue(cold.restoreReturns(scope))
        val newer = requireNotNull(app.outputHandoff.identity(scope, session, last, "independent"))
        val older = requireNotNull(app.outputHandoff.identity(scope, session, first, "capped"))
        assertTrue("advance beyond the truncated buffer", await(40_000) { app.outputHandoff.told(newer) })
        assertTrue("revisit the deferred row after settlement", await(40_000) { app.outputHandoff.told(older) })
        val reports = media.single().comments().map { it.optString("content") }
        assertEquals(1, reports.count { it.contains("new-final") })
        assertEquals(1, reports.count { it.contains("capped-final") })
        assertTrue(reports.indexOfFirst { it.contains("new-final") } < reports.indexOfFirst { it.contains("capped-final") })
        assertTrue(fake.rawPrompts.isEmpty())
    }

    /** V4 C1: the idle clock runs here. 1,000 rows below the reply took longer to read, at one poll every 2 s, than the 10 s idle grace. */
    @Test fun aReopenedCallOutlastsItsIdleGraceWhileItReadsALongHistoryDownToItsReply() {
        val session = conversation("long-history")
        val scope = requireNotNull(app.bodyScope())
        fake.injectFinalRow(session, "seen-final", 1_800_000_000.0, "seen")
        val first = page(session).messages.single { it.messageUid == "seen" }.rowId
        repeat(1_000) { fake.injectFinalRow(session, "step", 1_800_000_001.0, "step-$it", reason = "tool_calls") }
        fake.injectFinalRow(session, "new-final", 1_800_000_002.0, "independent")
        val last = page(session).messages.single { it.messageUid == "independent" }.rowId
        val lease = JSONObject().put("origin", "PHONE").put("session", session).put("returning", true)
            .put("until_wall", System.currentTimeMillis() + 180_000).put("through", first)
            .put("owed", JSONArray(listOf(last)))
        app.localStore.putString("live_returns_v1", JSONObject().put("scope", scope)
            .put("leases", JSONArray().put(lease)).toString())
        val cold = newProcess(); becomeLive(cold)
        cold.monotonicMs = { android.os.SystemClock.elapsedRealtime() }
        assertTrue(cold.restoreReturns(scope))
        val reply = requireNotNull(app.outputHandoff.identity(scope, session, last, "independent"))
        assertTrue("the reply was offered", await(40_000) { app.outputHandoff.told(reply) })
        assertEquals("on the call that was opened for it", 1, media.size)
        assertEquals(1, media.single().comments().count { it.optString("content").contains("new-final") })
        assertTrue(fake.rawPrompts.isEmpty())
    }

    /** V4 C5: an empty stop may never become a reply. It borrows one of the 256 remembered rows, also across a restart. */
    @Test fun anEmptyStopGivesItsPlaceBackToAVisibleUnfinishedReply() {
        val session = conversation("last-slot")
        val scope = requireNotNull(app.bodyScope())
        fun read(ids: List<Long>, blanks: List<Long> = emptyList()) = HistoryPage(session, ids.map {
            HistoryMessage(it, "assistant", "sample-$it", 100.0, messageUid = "id-$it", finishReason = "length") },
            ids.size + blanks.size, (ids + blanks).sorted(), blankStops = blanks)
        fun known(): Set<Long> {
            val saved = JSONObject(requireNotNull(app.localStore.getString("live_returns_v1"))).getJSONArray("leases").getJSONObject(0).getJSONArray("known")
            return (0 until saved.length()).map { saved.getLong(it) }.toSet()
        }
        val key = LiveDebtKey(scope, session, VoiceOrigin.PHONE, null)
        app.live.follow.bind(key, read(listOf(5L)), now)
        app.live.follow.workBegun(key, LiveWork("pending", "alpha", "call", false), now, true) // what keeps this conversation's memory saved
        app.live.follow.page(scope, read((10L..263L).toList(), listOf(270L)), now)
        assertEquals(256, known().size)
        assertTrue("an empty stop is remembered while there is room", 270L in known())
        app.live.follow.page(scope, read(listOf(300L), listOf(270L)), now)
        assertEquals(256, known().size)
        assertTrue("the visible unfinished reply is remembered", 300L in known())
        assertFalse("in the place the empty stop had borrowed", 270L in known())
    }

    @Test fun attemptedRowsAndADispatchedRowlessUidCannotReopenAfterProcessDeath() {
        val target = conversation("restore-attempts")
        val scope = requireNotNull(app.bodyScope())
        val key = "live_returns_v1"
        val lease = JSONObject().put("origin", "PHONE").put("session", target).put("returning", true)
            .put("until_wall", System.currentTimeMillis() + 120_000)
            .put("owed", JSONArray("[11,12]")).put("silent_attempts", JSONArray("[[11,1]]"))
            .put("in_flight", JSONArray("[12,-7]"))
            .put("turn_uids", JSONArray().put("dispatched"))
            .put("completions", JSONArray().put(JSONObject().put("uid", "dispatched").put("notice", 7)))
        app.localStore.putString(key, JSONObject().put("scope", scope).put("next_seq", 8)
            .put("leases", JSONArray().put(lease)).toString())
        repeat(2) {
            val c = newProcess(); becomeLive(c)
            assertTrue(c.restoreReturns(scope))
            c.onForeground(); settle()
            assertTrue(media.isEmpty())
            val migrated = JSONObject(requireNotNull(app.localStore.getString(key))).getJSONArray("leases").getJSONObject(0)
            for (field in listOf("owed", "turn_uids", "in_flight", "silent_attempts"))
                assertEquals(field, 0, migrated.getJSONArray(field).length())
            val suppressed = migrated.getJSONArray("suppressed_rows")
            assertEquals(setOf(11L, 12L), (0 until suppressed.length()).map { suppressed.getLong(it) }.toSet())
            assertTrue(migrated.getJSONArray("completions").getJSONObject(0).getBoolean("suppressed"))
            assertFalse(c.follow.wasTold(scope, target, null, "dispatched", null))
        }
    }

    @Test fun legacyRefusedSilentAndInFlightNoticesAreRetiredBeforeAnyRestoreButParkedWorkSurvives() {
        val scope = requireNotNull(app.bodyScope())
        val target = conversation("migration")
        val notices = JSONArray()
        for (seq in 1..5) notices.put(JSONObject().put("seq",seq).put("text","Session assistant: migration-$seq")
            .put("human","migration-$seq").put("aggregate",seq == 4))
        val lease = JSONObject().put("origin","PHONE").put("session",target).put("refused",true)
            .put("until_wall",System.currentTimeMillis()+120_000).put("returning",true).put("notices",notices)
            .put("silent_attempts",JSONArray("[[-2,1],[-3,0]]")).put("in_flight",JSONArray("[ -5 ]"))
            .put("works",JSONArray().put(JSONObject().put("id","pending").put("alias","migration")))
        val key = "live_returns_v1"
        app.localStore.putString(key, JSONObject().put("scope",scope).put("next_seq",6)
            .put("leases",JSONArray().put(lease)).toString())
        val c = newProcess(); becomeLive(c)
        assertTrue(c.restoreReturns(scope))
        assertTrue(await { media.size == 1 && c.state.value.ready && media.single().comments().any { it.optString("content").contains("migration-3") } })
        assertTrue(await { c.follow.noticesFor(scope, VoiceOrigin.PHONE, null, "", true).isEmpty() })
        assertEquals("migration", c.follow.workAlias("pending"))
        assertFalse(media.single().comments().any { it.optString("content").contains(Regex("migration-[1245]")) })
        c.end(kind="hangup",confirmed=true); settle()
        val fresh = newProcess(); becomeLive(fresh)
        assertTrue(fresh.restoreReturns(scope))
        fresh.onForeground(); settle()
        assertEquals("migration", fresh.follow.workAlias("pending"))
        assertEquals(1,media.size)
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.none { it.id == ReplyAlertNotifier.LIVE_NOTICE_ID })
    }

    @Test fun aRoutingCutOffByARestartIsSaidNotGuessed() {
        conversation("alpha")
        fake.liveRouterBehavior = "hold"
        app.live.toggle()
        assertTrue(await { app.live.state.value.ready })
        val m = media.last()
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue(await { fake.liveRouterPrompts.isNotEmpty() })
        app.live.toggle()
        assertTrue(await { !app.live.active })
        fake.liveRouterBehavior = "start_first"
        val c = newProcess()
        assertTrue(c.restoreReturns(app.bodyScope()!!))
        assertTrue(await { media.size == 2 && c.state.value.ready })
        assertTrue(said(media.last(), "not known to have been submitted"))
        assertEquals(0, fake.rawPrompts.size)
        c.end(); settle()
    }
    @Test fun anotherAccountRestoresNothing() {
        val alpha = owed()
        val c = newProcess()
        assertFalse(c.restoreReturns("another-account"))
        c.onSessionMessages("another-account", page(alpha)); settle()
        assertEquals(1, media.size); assertFalse(c.state.value.active)
    }
    @Test fun signOutForgetsWhatWasOwed() {
        owed()
        val scope = app.bodyScope()!!
        app.tokens.clear(); app.invalidateSessionTitles(); settle()
        assertFalse(newProcess().restoreReturns(scope))
    }
    @Test fun liveOffDebtSurvivesRestoreAndPlaysOnceInTurnMode() {
        app.laterConsent.enabled = true
        val alpha = owed(finalUid)
        val scope = app.bodyScope()!!
        val model = PhoneViewModel(app)
        model.setLiveMode(VoiceOrigin.PHONE, false)
        val c = restartWithCompletedWork(alpha)
        val played = ConcurrentLinkedQueue<PlaybackCue>()
        app.wiring().core.orchestrator.playbackRoute.accept(PlaybackTarget(VoiceOrigin.PHONE, PlaybackSink { _, cue -> played += cue }))
        assertTrue(c.restoreReturns(scope))
        fake.refuseGatewayUpgrades = false
        assertTrue("the restored final played through the phone's turn mode", await(15_000) {
            app.wiring().core.reconcileAccepted()
            app.laterReplies.value == "Later reply played on the phone"
        })
        val history = page(alpha)
        c.onSessionMessages(scope, history)
        c.onForeground()
        settle()
        val reply = played.single()
        assertEquals("alpha-done", reply.text)
        assertEquals(SpokenRole.FINAL, reply.role)
        assertEquals(VoiceOrigin.PHONE, reply.device)
        assertTrue(reply.later)
        assertFalse(c.active)
        assertEquals(1, media.size)
        assertEquals(1, fake.rawPrompts.size)

        model.setLiveMode(VoiceOrigin.PHONE, true)
        c.onSessionMessages(scope, history)
        c.onForeground()
        settle()
        assertEquals("the played final did not reopen Live", 1, media.size)
        assertEquals(1, played.size)
    }

    private fun restartWithCompletedWork(session: String): PhoneLiveVoiceController {
        assertTrue(await { fake.heldTurns.containsKey(session) })
        val saved = checkNotNull(app.localStore.getString("live_returns_v1"))
        disconnectReader(session)
        // The stored final and the replayed completion share a UID. The fake only stamps finish_reason=stop with a final UID.
        fake.finishHeldTurn(session, finalUid = finalUid)
        app.localStore.putString("live_returns_v1", saved)
        return newProcess().also {
            becomeLive(it)
            assertEquals(VoiceOrigin.PHONE, app.outputHandoff.current()?.device)
        }
    }
}
