package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Real composer/app/repository/wire/follow consumers. Only provider media and dashboard/OS
 * observations are synthetic. Same source file is run against predecessor before edits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R33InputReturnRoboTest : PhoneRoboBase() {
    private class Setup(message: String) : RuntimeException(message)
    private fun fixture(ok: Boolean, message: String) { if (!ok) throw Setup(message) }
    private class Media : LiveTransport {
        var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var serial = 0
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            this.event = event
            event("{\"type\":\"session.started\",\"session\":{\"id\":\"synthetic\"}}")
        }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended")
                .put("client_event_id", j.getString("event_id")).toString())
            speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun request(id: String) {
            val offset = serial++ * 200L
            event!!.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "words-$id")
                .put("delta", "alpha 에 일을 부탁해 $id").put("start_ms", offset).put("end_ms", offset + 100).toString())
            event!!.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", offset + 101)
                .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        }
        fun told(words: String): Int = synchronized(sends) { sends.map { JSONObject(it) }.count {
            it.optString("type") == "session.commentary.append" && it.optString("content").contains(words)
        } }
    }
    private val media = ArrayList<Media>()
    private val releases = ArrayList<CountDownLatch>()
    @Before fun setup() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.transportFactory = { Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        fake.liveRouter = { prompt -> JSONObject().put("ref", Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1])
            .put("action", "route").put("destination", "alpha").put("request", "일을 해 줘").toString() }
    }
    @After fun cleanup() {
        releases.forEach { it.countDown() }; fake.submitReplyFault = null
        app.live.end(); app.mainScope.cancel(); baseTearDown()
    }
    private fun ready(): Media {
        app.live.toggle(); fixture(await(12_000) { app.live.state.value.ready }, "public Talk not ready")
        return media.last()
    }
    private fun total(words: String) = media.sumOf { it.told(words) }
    private fun feed(a: String) { app.live.onSessionMessages(app.bodyScope()!!, runBlocking { app.wiring().core.sessions.reconciliationHistory(a, 30) }); settle() }
    private fun seed(a: String): Media {
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("voice-seed")) }
        val m = ready(); m.request("seed")
        fixture(await(12_000) { total("voice-seed") == 1 && !app.live.state.value.working }, "positive voice result not delivered")
        return m
    }
    private fun foreignEqual(hangup: Boolean) {
        val a = conversation("alpha")
        // Completion A carries neither row nor UID. The held turn is the wire completion barrier.
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("equal-answer")) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        val m = ready(); m.request("foreign-empty")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && m.told("Hermes accepted") == 1 }, "A not positively accepted")
        if (hangup) app.live.toggle()
        // B is a distinct real message, acknowledged before A's completion is released.
        fake.injectFinalRow(a, "equal-answer", 1_800_000_000.0, "foreign-message")
        feed(a)
        fixture(await(12_000) { total("equal-answer") == 1 && app.live.state.value.ready }, "B not delivered")
        val before = fake.rows.getValue(a).messages.size
        fake.finishHeldTurnWithoutCommit(a)
        fixture(fake.rows.getValue(a).messages.size == before, "wire completion invented a canonical row")
        assertTrue("distinct fully ID-less completion A must not be erased by B's equal text", await(12_000) { total("equal-answer") == 2 })
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun identity_uidlessDistinctEqualOnCall() = foreignEqual(false)
    @Test fun identity_uidlessDistinctEqualAfterHangup() = foreignEqual(true)

    private fun typedReturn(hangup: Boolean) {
        val a = conversation("alpha"); val model = open(a); seed(a)
        if (hangup) app.live.toggle()
        val count = media.size
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("typed-answer")) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        model.setDraft("🎙 editable text is still typed"); model.send()
        val typedId = app.textSends.ids.get()
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && acceptedTypedSend(model, typedId, "🎙 editable text is still typed") }, "real typed acceptance not projected")
        fake.finishHeldTurn(a, finalUid = "typed-wire")
        fixture(await(12_000) { fake.rows.getValue(a).messages.any { it.optString("content") == "typed-answer" && it.optString("finish_reason") == "stop" } }, "typed canonical final reply missing")
        feed(a); await(3_000) { false }
        assertEquals("typed reply is never automatically injected", 0, total("typed-answer"))
        assertEquals("typed reply cannot open another media connection", count, media.size)
        if (hangup) { assertFalse(app.live.active); assertFalse(app.phoneMic.occupied) }
        assertTrue("canonical text/feed remain available", runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.any { it.text == "typed-answer" })
        assertEquals(0, fake.speakRequests.get()); assertEquals(2, fake.rawPrompts.size)
    }
    @Test fun typed_initialOnCallStaysText() = typedReturn(false)
    @Test fun typed_lateAfterHangupNeverWakesMedia() = typedReturn(true)

    private fun unchangedVoiceMode(unsent: Boolean) {
        val a = conversation("alpha"); val model = open(a); seed(a)
        model.setDraft("draft only")
        if (unsent) {
            fake.turnBehavior = { "not_owned" }; model.send()
            fixture(await(12_000) { model.state.value.failedSends.isNotEmpty() }, "proven-unsent failure missing")
        }
        fake.injectFinalRow(a, "voice-remains-eligible", 1_800_000_000.0, "voice-eligible")
        feed(a)
        assertTrue("draft/proven-unsent cannot replace delivered voice mode", await(12_000) { total("voice-remains-eligible") == 1 })
    }
    @Test fun control_draftDoesNotChangeDeliveredMode() = unchangedVoiceMode(false)
    @Test fun control_provenUnsentDoesNotChangeDeliveredMode() = unchangedVoiceMode(true)

    @Test fun typed_pendingAdmissionHoldsFeedBeforeAcceptanceCallback() {
        val a = conversation("alpha"); val model = open(a); seed(a)
        val entered = CountDownLatch(1); val release = CountDownLatch(1); releases += release
        fake.submitReplyFault = { entered.countDown(); if (!release.await(12, TimeUnit.SECONDS)) throw Setup("typed submit barrier unreleased") }
        fake.turnBehavior = { "hold" }; model.setDraft("typed-at-barrier"); model.send()
        val typedId = app.textSends.ids.get()
        fixture(await { entered.count == 0L }, "real typed submit reply boundary not reached")
        fake.injectFinalRow(a, "early-feed-answer", 1_800_000_000.0, "early-feed")
        feed(a); await(2_500) { false }
        assertEquals("feed cannot outrun the real acceptance callback", 0, total("early-feed-answer"))
        release.countDown(); fake.submitReplyFault = null
        fixture(await { acceptedTypedSend(model, typedId, "typed-at-barrier") }, "typed acceptance callback did not complete")
        feed(a); await(2_500) { false }
        assertEquals(0, total("early-feed-answer")); assertEquals(2, fake.rawPrompts.size)
    }
    @Test fun typed_suppressedRowsDoNotResurrectAfterLaterPositiveVoice() {
        val a = conversation("alpha"); val model = open(a); val m = seed(a)
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("typed-finished")) }; fake.turnBehavior = { "hold" }
        model.setDraft("typed"); model.send()
        val typedId = app.textSends.ids.get()
        fixture(await { acceptedTypedSend(model, typedId, "typed") }, "typed acceptance missing")
        fake.injectFinalRow(a, "suppressed-old", 1_800_000_000.0, "old-typed"); feed(a); settle()
        fake.finishHeldTurn(a, finalUid = "typed-finished-wire")
        fixture(await { model.state.value.sendsInFlight == 0 }, "typed completion did not release its real reader")
        fake.turnBehavior = { "start_first" }
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("fresh-voice")) }; m.request("new-voice")
        fixture(await(12_000) { total("fresh-voice") == 1 }, "new deliberate voice did not regain normal returns")
        feed(a); await(2_500) { false }
        assertEquals("old suppressed row must not be new voice debt", 0, total("suppressed-old"))
        assertEquals(3, fake.rawPrompts.size)
    }
}
