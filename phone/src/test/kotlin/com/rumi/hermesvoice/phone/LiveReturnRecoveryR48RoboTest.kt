package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.PlaybackTarget
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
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
    private fun page(id: String) = runBlocking { app.wiring().core.sessions.history(id, 30) }

    /** The new process owns the app's controller, which is what the reconciler reports to. */
    private fun becomeLive(c: PhoneLiveVoiceController) { for (f in PhoneApp::class.java.declaredFields) if (f.name == "liveLazy" || f.name == "live\$delegate") { f.isAccessible = true; f.set(app, lazyOf(c)) } }
    @Test fun aResultTheReconcilerFindsAfterARestartReopensLiveWithoutResending() {
        val alpha = owed()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        val saved = app.localStore.getString("live_returns_v1")!!
        // The process dies: its reader goes with it, and the turn finishes while nothing is listening.
        fake.refuseGatewayUpgrades = true; fake.dropGateway()
        app.live.end()
        assertTrue("the old reader is gone: ${app.live.state.value.status}", await(20_000) { app.live.state.value.status.contains("sent, but") })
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
    @Test fun aRestoredWatchCallStaysTextAndAlertBecauseItsControlDiedWithTheProcess() {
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
        assertTrue(c.state.value.status, c.state.value.status.contains("saved")); assertTrue(c.state.value.status.contains("handed to alpha"))
    }
    @Test fun aSignOutInAProcessThatNeverRestoredStillForgets() {
        owed()
        val scope = app.bodyScope()!!
        val c = newProcess()
        c.end("Sign-in or connection scope changed")
        assertFalse(newProcess().restoreReturns(scope))
    }
    @Test fun liveOffBeforeRestoreKeepsTheResultAsTextAndAlertUntilLiveOnTellsItOnce() {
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
        assertTrue("the restored final stays in text with a Live alert", await(15_000) {
            app.wiring().core.reconcileAccepted()
            c.state.value.status.contains("Late answer saved") &&
                notifications.activeNotifications.any {
                    it.tag?.startsWith("live-") == true &&
                        it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == "A reply from alpha is saved in that conversation"
                }
        })
        val history = page(alpha)
        val reply = history.messages.single { it.final && it.text == "alpha-done" && it.messageUid == finalUid }
        val identity = app.outputHandoff.identity(scope, alpha, reply.rowId, reply.messageUid)
        assertEquals(speechBefore, fake.speakRequests.get())
        assertFalse(c.active)
        assertEquals(1, media.size)

        model.setLiveMode(VoiceOrigin.PHONE, true)
        assertTrue(await { media.size == 2 && c.state.value.ready })
        assertTrue(said(media.last(), "alpha-done"))
        assertTrue("Live spoke the canonical final", await { app.outputHandoff.told(identity) })
        c.end(kind = "hangup")
        c.onSessionMessages(scope, history)
        c.onForeground()
        settle()
        assertEquals(1, media.sumOf { m -> m.comments().count { it.getString("content").contains("alpha-done") } })
        assertEquals(2, media.size)
        assertEquals(speechBefore, fake.speakRequests.get())
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun anExpiredRestoreAlertsWhatItOwedInsteadOfForgetting() {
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
        assertTrue("alerted: $posted", posted.any { it.contains("handed to alpha") })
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
        fake.refuseGatewayUpgrades = true
        fake.dropGateway()
        app.live.end()
        assertTrue("the old reader is gone", await(20_000) { app.live.state.value.status.contains("sent, but") })
        // The stored final and the replayed completion share a UID. The fake only stamps finish_reason=stop with a final UID.
        fake.finishHeldTurn(session, finalUid = finalUid)
        app.localStore.putString("live_returns_v1", saved)
        return newProcess().also {
            becomeLive(it)
            assertEquals(VoiceOrigin.PHONE, app.outputHandoff.current()?.device)
        }
    }
}
