package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.SendDelivery
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import java.util.Collections
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Supporting final-byte lifecycle checks, not claimed pre-edit RED. Actual public
 * producer makes the saved identity; new Follow restores that actual private-store
 * schema. This proves store decoding/new-instance reload, NOT OS process death or fsync. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R37CustodyEdgesRoboTest : PhoneRoboBase() {
    private class Setup(why: String) : RuntimeException(why)
    private fun fixture(ok: Boolean, why: String) { if (!ok) throw Setup(why) }
    private class Media : LiveTransport {
        var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var holdReplyAck = false
        var heldAck: String? = null
        private var seq = 0
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            this.event = event; event("{\"type\":\"session.started\",\"session\":{\"id\":\"fixture\"}}")
        }
        override fun send(json: String): Boolean {
            sends += json; val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) {
                val ack = JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("client_event_id", j.getString("event_id")).toString()
                if (holdReplyAck && j.optString("content").contains("r37-lifecycle-U")) heldAck = ack else event?.invoke(ack)
            }
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun request(id: String) {
            val n = seq++ * 200L
            event!!.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "words-$id").put("delta", "alpha 에 일을 부탁해 $id").put("start_ms", n).put("end_ms", n + 100).toString())
            event!!.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", n + 101)
                .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        }
        fun told(s: String) = synchronized(sends) { sends.map { JSONObject(it) }.count { it.optString("type") == "session.commentary.append" && it.optString("content").contains(s) } }
        fun speakReply() {
            val packet = synchronized(sends) { sends.map { JSONObject(it) }.single {
                it.optString("type") == "session.commentary.append" && it.optString("content").contains("r37-lifecycle-U")
            } }
            speakTestReport(packet, event)
        }
    }
    private lateinit var media: Media
    @Before fun setup() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.transportFactory = { Media().also { media = it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        fake.liveRouter = { prompt -> JSONObject().put("ref", Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1])
            .put("action", "route").put("destination", "alpha").put("request", "일을 해 줘").toString() }
    }
    @After fun cleanup() { fake.messagesHook = null; app.live.end(); app.mainScope.cancel(); baseTearDown() }
    private fun feed(a: String) { app.live.onSessionMessages(app.bodyScope()!!, runBlocking { app.wiring().core.sessions.reconciliationHistory(a, 30) }); settle() }
    private fun completion(answer: String = "r37-lifecycle-U"): String {
        val a = conversation("alpha")
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete(answer).let { (k, p) -> k to p.put("message_uid", "lifecycle-U") }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        app.live.toggle(); fixture(await { app.live.state.value.ready }, "public Talk not ready")
        media.request("missing-row")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && media.told("Hermes accepted") == 1 }, "actual voice work not accepted")
        return a
    }
    private fun savedCompletion(): JSONObject {
        val root = JSONObject(app.localStore.getString("live_returns_v1") ?: throw Setup("private return store missing"))
        val leases = root.getJSONArray("leases")
        for (i in 0 until leases.length()) {
            val c = leases.getJSONObject(i).optJSONArray("completions") ?: continue
            for (j in 0 until c.length()) if (c.getJSONObject(j).optString("uid") == "lifecycle-U") return c.getJSONObject(j)
        }
        throw Setup("actual known UID was not persisted")
    }
    private fun replyContextAcked() = ShadowLog.getLogsForTag("HermesVoiceHandoff").any {
        it.msg == "followup_context device=PHONE mode=live acked=true"
    }
    @Test fun uid_actualOutputReloadBindsDelayedRowWithoutReplay() {
        val a = completion(); fake.finishHeldTurnWithoutCommit(a)
        fixture(await(12_000) { media.told("r37-lifecycle-U") == 1 && !app.live.state.value.working && replyContextAcked() }, "UID completion context not delivered")
        assertTrue("the provider ACK leaves the standalone UID notice owed", savedCompletion().has("notice"))
        media.speakReply()
        assertTrue("its output settles notice custody", await { !savedCompletion().has("notice") })
        val saved = savedCompletion()
        assertFalse("no invented canonical row", saved.has("row"))
        assertFalse(saved.getBoolean("suppressed"))
        val reload = PhoneLiveFollow(app, app.live)
        assertTrue(reload.restore(app.bodyScope()!!))
        fake.injectFinalRow(a, "r37-lifecycle-U", 1_800_000_000.0, "lifecycle-U")
        val page = runBlocking { app.wiring().core.sessions.reconciliationHistory(a, 30) }
        reload.page(app.bodyScope()!!, page, app.live.clockNow())
        val row = page.messages.single { it.messageUid == "lifecycle-U" }
        assertEquals("restored spoken UID joins the actual canonical row", LiveRowRule.SKIP, reload.rowRule(app.bodyScope(), a, row.rowId))
        feed(a); await(3_000) { false }
        assertEquals(1, media.told("r37-lifecycle-U")); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun uid_textSuppressedCompletionReloadNeverResurrectsAfterNewVoice() {
        val a = completion(); val b = conversation("beta"); val model = open(b)
        model.setDraft("newer typed T"); model.send()
        val typedId = app.textSends.ids.get()
        fixture(await { acceptedTypedSend(model, typedId, "newer typed T") && app.replyInput.state().text }, "real typed acceptance missing")
        fake.finishHeldTurnWithoutCommit(a)
        fixture(await { !app.live.state.value.working }, "suppressed completion did not settle")
        assertTrue(savedCompletion().getBoolean("suppressed")); assertEquals(0, media.told("r37-lifecycle-U"))
        fake.turnBehavior = { "start_first" }; fake.scripts[a] = { listOf(FakeHermesDashboard.complete("r37-new-lifecycle-voice")) }
        media.request("fresh-voice")
        fixture(await(12_000) { media.told("r37-new-lifecycle-voice") == 1 }, "later actual voice not eligible")
        val reload = PhoneLiveFollow(app, app.live); assertTrue(reload.restore(app.bodyScope()!!))
        fake.injectFinalRow(a, "r37-lifecycle-U", 1_800_000_000.0, "lifecycle-U")
        val page = runBlocking { app.wiring().core.sessions.reconciliationHistory(a, 30) }
        reload.page(app.bodyScope()!!, page, app.live.clockNow())
        val row = page.messages.single { it.messageUid == "lifecycle-U" }
        assertEquals(LiveRowRule.SKIP, reload.rowRule(app.bodyScope(), a, row.rowId))
        feed(a); await(3_000) { false }; assertEquals(0, media.told("r37-lifecycle-U"))
    }
    @Test fun unit_pendingPermitHoldsAndProvenUnsentReleasesWithoutChangingVoice() {
        conversation("alpha"); val ns = app.bodyScope()!!
        val permit = app.replyInput.audioPermit() ?: throw Setup("eligible voice-mode permit missing")
        val pending = app.replyInput.beginTyped(ns) ?: throw Setup("typed custody missing")
        var effects = 0
        assertEquals(SessionReplyInput.Dispatch.HOLD, app.replyInput.dispatch(permit) { effects++ })
        assertEquals(0, effects)
        app.replyInput.finishedTyped(ns, pending, ChatSendResult.Failed("synthetic proven unsent", delivery = SendDelivery.NOT_SENT))
        assertEquals(SessionReplyInput.Dispatch.READY, app.replyInput.dispatch(permit) { effects++ })
        assertEquals(1, effects)
    }
    @Test fun uid_blankCompletionIsNotAnAudioNoticeOrAnAckOfFutureText() {
        val a = completion("")
        fun comments() = synchronized(media.sends) { media.sends.count { JSONObject(it).optString("type") == "session.commentary.append" } }
        val before = comments()
        fake.finishHeldTurnWithoutCommit(a)
        fixture(await { !app.live.state.value.working }, "blank completion did not settle")
        await(2_500) { false }
        assertEquals("an empty completion must not fabricate spoken reply-prefix content", before, comments())
        fake.injectFinalRow(a, "r37-visible-later-text", 1_800_000_000.0, "lifecycle-U"); feed(a)
        assertTrue("no delivery occurred yet: actual later text is still eligible", await(12_000) { media.told("r37-visible-later-text") == 1 })
    }
    @Test fun uid_rowArrivingBeforeNoticeAckCannotWakeAgainAfterOutputAndHangup() {
        val a = completion(); media.holdReplyAck = true
        // Prevent the ordinary catchup cursor from racing this controlled ACK order;
        // actual reconciliation history/feed still observes the real canonical row.
        fake.messagesHook = { s, _, _ -> if (s == a) 503 else 0 }
        fake.finishHeldTurnWithoutCommit(a)
        fixture(await(12_000) { media.told("r37-lifecycle-U") == 1 && media.heldAck != null }, "real pending append/ACK boundary not reached")
        fake.injectFinalRow(a, "r37-lifecycle-U", 1_800_000_000.0, "lifecycle-U"); feed(a)
        fixture(savedCompletion().has("row") && savedCompletion().has("notice"), "UID/row did not bind while real notice ACK remained pending")
        assertEquals("row cannot duplicate the pending notice", 1, media.told("r37-lifecycle-U"))
        media.event!!.invoke(media.heldAck!!)
        fixture(await { replyContextAcked() }, "actual provider context ACK did not arrive")
        assertTrue("ACK alone leaves the same UID/row notice owed", savedCompletion().has("notice"))
        media.speakReply()
        assertTrue("output settles the UID/row notice", await { !savedCompletion().has("notice") })
        val prior = media
        app.live.toggle(); await(3_000) { false }
        assertFalse("spoken UID row cannot reopen media as fresh debt", app.live.active)
        assertSame("no new provider connection after exact output then Hangup", prior, media)
        assertEquals(1, prior.told("r37-lifecycle-U"))
    }
}
