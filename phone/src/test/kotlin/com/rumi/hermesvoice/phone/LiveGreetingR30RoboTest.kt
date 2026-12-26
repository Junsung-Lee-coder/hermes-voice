package com.rumi.hermesvoice.phone

import android.Manifest
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.live.LiveDialect
import com.rumi.hermesvoice.core.live.LiveWakeSeed
import com.rumi.hermesvoice.core.net.LiveAuthFallback
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.ConcurrentLinkedQueue

/** Synthetic media verifies startup input and subsequent wire traffic, never actual playback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveGreetingR30RoboTest : PhoneRoboBase() {
    private val media = ArrayList<Media>()
    private val diagnostics = ConcurrentLinkedQueue<String>()
    @Volatile private var connectGate: CompletableDeferred<Unit>? = null
    @Volatile private var verifiesInput = true
    private var dialect = LiveDialect.PUBLIC
    private var fallback: LiveAuthFallback? = null
    private lateinit var alpha: String
    private inner class Media : LiveTransport {
        override val dialect = this@LiveGreetingR30RoboTest.dialect
        override val authFallback = fallback
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var history: JSONArray? = null
        @Volatile var mic: ((Boolean) -> Unit)? = null
        val sent = ConcurrentLinkedQueue<String>()
        var refuseOnce: String? = null
        var refuseWakeTrigger = false
        var refuseAcceptance = false
        var refusedEvent: String? = null
        private var clock = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            this.history = history; this.event = event
            connectGate?.await() // the provider has not started yet
            if (verifiesInput) mic?.invoke(true)
            started()
        }
        fun started() { event?.invoke("{\"type\":\"session.started\",\"session\":{\"id\":\"r30\"}}") }
        override fun send(json: String): Boolean {
            val packet = JSONObject(json)
            val words = packet.optJSONArray("content")?.optJSONObject(0)?.opt("text")
            if ((refuseOnce != null && words == refuseOnce) || (refuseWakeTrigger && words == LiveWakeSeed.TRIGGER) ||
                (refuseAcceptance && (words == acceptance || words == legacyQuietAcceptance))) {
                if (words == refuseOnce) refuseOnce = null
                refusedEvent = packet.getString("event_id")
                return false
            }
            sent += json
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun say(text: String) { val start = clock; clock += 100
            event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("delta", text).put("start_ms", start).put("end_ms", start + 100).put("event_id", "u$start").toString()) }
        fun sayModel(text: String) { val start = clock; clock += 100
            event?.invoke(JSONObject().put("type", "session.output_transcript.delta").put("delta", text).put("start_ms", start).put("end_ms", start + 100).put("event_id", "a$start").toString()) }
        fun delegate(id: String) { event?.invoke(JSONObject().put("type", "session.delegation.created").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString()) }
        fun framelessDelegate(id: String, words: String) {
            val item = JSONObject().put("type", "delegation").put("target", "client").put("id", id)
                .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", words)))
            event?.invoke(JSONObject().put("type", "delegation.created").put("item", item).toString())
        }
        fun contextAppends() = sent.map { JSONObject(it) }.filter {
            it.optString("type") in setOf("session.context.append", "delegation.context.append")
        }
        fun ack(id: String) { event?.invoke(JSONObject().put("type", "session.commentary.appended").put("event_id", "ack-$id").put("client_event_id", id).toString()) }
        fun framelessAck(type: String) { event?.invoke(JSONObject().put("type", "$type.context.appended").toString()) }
        fun assistantTurn() { event?.invoke("""{"type":"turn.created","turn":{"role":"assistant","id":"test-turn"}}""") }
        /** The ready-greeting requests this media carried. */
        fun greetings() = sent.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" && it.optString("content").startsWith(PREFIX) }
    }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        idleSeconds(60)
        val route = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.routeFactory = { route() }; app.live.watchRouteFactory = route
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.admission = { app.live.admitted(it) }
        app.live.diagnosticObserver = { diagnostics += it }
        alpha = conversation("alpha")
    }
    @After fun tearDown() {
        app.live.diagnosticObserver = null
        connectGate?.complete(Unit); app.live.end(); settle(); baseTearDown()
    }
    private fun idleSeconds(s: Int) = app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = s))
    private val acceptancePrefix = "Hermes accepted this request for conversation \"alpha\""
    private val acceptanceRule = "If not already acknowledged, say only a short checking acknowledgement in the caller's language. " +
        "Give the answer only when the app supplies this request's result. Never guess, estimate or reuse earlier answers. " +
        "Then listen; answer new conversational input normally."
    private val acceptance = "$acceptancePrefix. $acceptanceRule"
    private val legacyQuietAcceptance = "Hermes is working on this request. No result yet."
    private fun text(m: JSONObject) = m.getJSONArray("content").getJSONObject(0).getString("text")
    private fun developerAfterFrontDesk(h: JSONArray) = (1 until h.length()).map { h.getJSONObject(it) }.filter { it.getString("role") == "developer" }
    private fun live(wire: String) = app.diagnostics.log.snapshot().filter { it.code.wire == wire }
    private fun routingReply(action: String, target: String? = null, request: String = "normalized request") {
        fake.liveRouter = { prompt ->
            val ref = prompt.lineSequence().first { it.startsWith("reference: ") }.substringAfter(": ")
            JSONObject().put("ref", ref).put("action", action).apply {
                if (target != null) put("destination", target).put("request", request)
                if (action == "clarify") put("question", "무엇을 확인할까요?")
            }.toString()
        }
    }
    private fun wake(seed: String): Media {
        val previous = media.size
        assertTrue(app.live.start(VoiceOrigin.PHONE, null, recognizedText = seed, wakeTurn = true))
        assertTrue(await(20_000) { media.size > previous && app.live.state.value.ready })
        return media.last()
    }
    private fun persistedReply(text: String, row: Int): List<Pair<String, JSONObject>> {
        val (event, payload) = FakeHermesDashboard.complete(text)
        payload.put("message_uid", "answer-$row")
        payload.put("persisted_turn", JSONObject().put("final_assistant_row_id", row))
        return listOf(event to payload)
    }
    private fun talk(origin: VoiceOrigin = VoiceOrigin.PHONE): Media {
        val previous = media.size
        assertTrue(app.live.start(origin, if (origin == VoiceOrigin.WATCH) "watch-node" else null))
        assertTrue(await(20_000) { media.size > previous && media.last().history != null })
        return media.last()
    }

    @Test fun phoneShowsOneBillingNoticeOnlyAfterStartAndClearsItAtHangup() {
        fallback = LiveAuthFallback(LiveAuthFallback.Destination.API_KEY, quota = true)
        val gate = CompletableDeferred<Unit>()
        connectGate = gate
        val m = talk()
        assertNull(app.live.state.value.billingNotice)
        gate.complete(Unit)
        assertTrue(await { app.live.state.value.ready })
        val expected = "ChatGPT subscription voice allowance used up. This call uses the OpenAI API key (billed)."
        assertEquals(expected, app.live.state.value.billingNotice)
        m.started()
        m.mic?.invoke(true)
        settle()
        assertTrue(app.live.state.value.listening)
        assertEquals(expected, app.live.state.value.billingNotice)
        assertEquals(1, media.size)
        assertTrue(m.sent.none { it.contains("billed") })
        app.live.end()
        assertNull(app.live.state.value.billingNotice)
    }

    @Test fun framelessHandoffBeforeCaptionUsesTheSelectedChatAndOnlyStockCommands() {
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        fake.scripts[alpha] = { persistedReply("It is 11:42 PM.", 2) }
        val m = talk()
        assertTrue(await { app.live.state.value.ready })
        assertNull(app.live.state.value.billingNotice)
        val notice = """{"type":"delegation.created","item":{"type":"delegation","target":"client","id":"clock"}}"""
        m.event?.invoke(notice)
        settle()
        assertTrue(fake.prompts.isEmpty())
        m.event?.invoke("""{"type":"input_transcript.added","start_ms":7400,"end_ms":7600,"item":{"id":"words","type":"input_transcript","text":" Check the time"}}""")
        assertTrue(await { delegationAppends(m).any { it.getString("delegation_item_id") == "clock" && text(it) == "It is 11:42 PM." } })
        m.event?.invoke(notice)
        app.live.setMuted(true)
        app.live.setMuted(false)
        settle()
        assertEquals(1, fake.prompts.size)
        app.live.end()
        assertTrue(await { m.sent.any { JSONObject(it).getString("type") == "session.close" } })
        val allowed = setOf("session.context.append", "delegation.context.append", "session.close")
        assertTrue(m.sent.all { JSONObject(it).getString("type") in allowed })
    }

    @Test fun framelessExplicitTalkOffersTheReadySentenceOnceAndKeepsGoingAfterInvalidRequests() {
        dialect = LiveDialect.FRAMELESS
        val fixture = talk()
        fun greetings() = fixture.sent.map { JSONObject(it) }.filter {
            it.optString("type") == "session.context.append" && it.optString("channel") == "speakable"
        }
        assertTrue(await(20_000) { greetings().size == 1 })
        val ready = greetings().single().getJSONArray("content").getJSONObject(0)
        assertEquals(LiveStartupInput.READY_SENTENCE, ready.getString("text"))
        fixture.started()
        fixture.event?.invoke("""{"type":"error","error":{"type":"invalid_request_error","code":"invalid_value","param":"type"}}""")
        settle()
        assertTrue(app.live.state.value.started)
        assertEquals(1, greetings().size)
        fixture.event?.invoke("""{"type":"error","error":{"type":"server_error"}}""")
        assertTrue(await(5_000) { app.live.state.value.endFailed })
    }

    @Test fun framelessStartsWithoutTheReadySentenceIfAnInputCaptionCameFirst() {
        dialect = LiveDialect.FRAMELESS
        val gate = CompletableDeferred<Unit>()
        connectGate = gate
        val fixture = talk()
        fixture.event?.invoke("""{"type":"input_transcript.added","item":{"id":"early","text":"안녕"}}""")
        settle()
        gate.complete(Unit)
        assertTrue(await(20_000) { app.live.state.value.ready })
        assertFalse(fixture.sent.map { JSONObject(it) }.any {
            it.optString("type") == "session.context.append" && it.optString("channel") == "speakable"
        })
    }

    @Test fun framelessWakeNoWorkSendsTheSeedOnceWithoutGreetingOrSubmission() {
        dialect = LiveDialect.FRAMELESS
        routingReply("no_work")
        val seed = "안녕, 오늘 기분 어때?"
        val m = wake(seed)
        fun speakable() = m.contextAppends().filter { it.optString("channel") == "speakable" }
        assertTrue(await(20_000) { speakable().size == 1 })
        m.started()
        m.say("안녕 오늘 기분 어때")
        m.framelessDelegate("echo", "안녕 오늘 기분 어때")
        settle()
        assertFalse(LiveStartupInput.greets(m.history!!))
        assertTrue(text(m.history!!.getJSONObject(0)).contains(
            "Answer small talk and simple questions immediately; for backend work or current information follow the delegation and result-waiting rules."))
        assertEquals(seed, text(speakable().single()))
        assertEquals("session.context.append", speakable().single().getString("type"))
        assertTrue(diagnostics.single { it.startsWith(NO_WORK_DIAGNOSTIC) }.endsWith("provider_answered=false"))
        assertEquals(1, diagnostics.count { it.startsWith(FIRST_SEND_DIAGNOSTIC) })
        assertEquals(1, fake.liveRouterPrompts.size)
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun framelessWakeNoWorkKeepsTheProvidersAnswerWithoutSendingTheSeedAgain() {
        app.selectedConversationId = alpha
        assertAnsweredWakeIsConsumed(VoiceOrigin.PHONE)
    }

    @Test fun watchOriginFramelessWakeNoWorkKeepsTheProvidersAnswerWithoutSendingTheSeedAgain() {
        assertAnsweredWakeIsConsumed(VoiceOrigin.WATCH)
        assertFalse(app.phoneMic.occupied)
    }

    private fun assertAnsweredWakeIsConsumed(origin: VoiceOrigin) {
        dialect = LiveDialect.FRAMELESS
        routingReply("no_work")
        fake.liveRouterBehavior = "hold"
        val seed = "안녕, 오늘 기분 어때?"
        val m = if (origin == VoiceOrigin.WATCH) {
            assertTrue(startWatchLive("watch-node", seed))
            media.single()
        } else wake(seed)
        assertTrue(await(20_000) { fake.heldTurns.isNotEmpty() })
        val answer = "기분 좋아요."
        m.sayModel(answer)
        assertTrue(await { app.live.state.value.output == answer })
        fake.finishHeldTurn(fake.liveRouterPrompts.single().first)
        assertTrue(await { diagnostics.any { it.startsWith(NO_WORK_DIAGNOSTIC) && it.endsWith("provider_answered=true") } })
        assertNull(app.live.state.value.pending)

        m.started()
        m.framelessDelegate("echo", seed)
        settle()
        assertFalse(LiveStartupInput.greets(m.history!!))
        assertTrue(m.contextAppends().none { it.optString("channel") == "speakable" })
        assertTrue(diagnostics.none { it.startsWith(FIRST_SEND_DIAGNOSTIC) })
        assertEquals(1, diagnostics.count { it.startsWith(NO_WORK_DIAGNOSTIC) })
        assertEquals(1, fake.liveRouterPrompts.size)
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun selectedFramelessWakeClassifiesWorkAndSendsAckBeforeStandaloneFinal() {
        dialect = LiveDialect.FRAMELESS
        val beta = conversation("beta")
        app.selectedConversationId = alpha
        routingReply("route", "alpha")
        val seed = "지금 런던 시간을 확인해 줘."
        fake.scripts[alpha] = { persistedReply("synthetic seed result", 2) }
        val m = wake(seed)
        m.refuseOnce = "synthetic seed result"
        assertTrue(await(20_000) { m.contextAppends().any { text(it) == "synthetic seed result" } })
        val appends = m.contextAppends()
        val commentary = appends.indexOfFirst { text(it) == acceptance }
        val trigger = appends.indexOfFirst { text(it) == LiveWakeSeed.TRIGGER }
        val reply = appends.indexOfFirst { text(it) == "synthetic seed result" }
        assertTrue(commentary >= 0 && commentary < trigger && trigger < reply)
        assertFalse(text(appends[commentary]).contains(seed))
        assertEquals(listOf("commentary", "speakable", "speakable"), listOf(commentary, trigger, reply).map { appends[it].getString("channel") })
        assertTrue(listOf(commentary, trigger, reply).all {
            appends[it].getString("type") == "session.context.append" && !appends[it].has("delegation_item_id")
        })
        assertEquals(appends[reply].getString("event_id"), m.refusedEvent)
        assertEquals(alpha to seed, fake.prompts.single())
        assertTrue(fake.liveRouterPrompts.single().second.contains("the only destination"))
        assertFalse(fake.liveRouterPrompts.single().second.contains("\"alias\":\"beta\""))
        m.started()
        m.framelessDelegate("echo", seed)
        settle()
        assertEquals(1, fake.prompts.size)
        assertEquals(1, m.contextAppends().count { text(it) == "synthetic seed result" })

        fake.scripts[alpha] = { persistedReply("synthetic spoken result", 4) }
        val later = "나중에 회의록도 확인해 줘."
        m.framelessDelegate("spoken", later)
        assertTrue(await(20_000) { m.contextAppends().any { text(it).contains("synthetic spoken result") } })
        val spoken = m.contextAppends().single { text(it).contains("synthetic spoken result") }
        assertEquals("delegation.context.append", spoken.getString("type"))
        assertEquals("spoken", spoken.getString("delegation_item_id"))
        assertEquals(alpha to later, fake.prompts.last())
        assertTrue(fake.prompts.none { it.first == beta })
        assertEquals(1, fake.liveRouterPrompts.size)
    }

    @Test fun framelessWakeWorkSendsNoAcceptanceAfterProviderAcknowledged() {
        ShadowLog.clear()
        app.live.monotonicMs = { clockMs }
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        routingReply("route", "alpha")
        fake.liveRouterBehavior = "hold"
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = wake("지금 런던 시간을 확인해 줘.")
        assertTrue(await(20_000) { fake.heldTurns.isNotEmpty() })
        val acknowledgement = "확인해 드릴게요."
        m.event!!(JSONObject().put("type", "output_transcript.added")
            .put("item", JSONObject().put("id", "checking").put("text", acknowledgement)).toString())
        assertTrue(await { app.live.state.value.output == acknowledgement })
        assertTrue(fake.prompts.isEmpty())
        fake.finishHeldTurn(fake.liveRouterPrompts.single().first)
        // Wait for the app's acceptance side effect, even when no provider append is needed.
        fun acceptanceLogs() = ShadowLog.getLogsForTag("HermesVoiceHandoff").count {
            it.msg == "followup_notice device=PHONE kind=acceptance delayed=false"
        }
        fun receiptLogs() = ShadowLog.getLogsForTag("HermesVoiceHandoff").count {
            it.msg == "followup_result device=PHONE mode=live played=true reason=acknowledged"
        }
        assertTrue(await(20_000) { fake.heldTurns.containsKey(alpha) && acceptanceLogs() == 1 })
        assertTrue("submission must send no acceptance context after provider output",
            m.contextAppends().none { text(it) == acceptance || text(it) == legacyQuietAcceptance })
        assertEquals(1, receiptLogs())
        val scope = checkNotNull(app.bodyScope())
        assertTrue(app.live.follow.noticesFor(scope, VoiceOrigin.PHONE, null, app.live.callIdentity(), false).isEmpty())
        val leases = JSONObject(checkNotNull(app.localStore.getString("live_returns_v1"))).getJSONArray("leases")
        val lease = (0 until leases.length()).map { leases.getJSONObject(it) }.single { it.getString("session") == alpha }
        assertEquals(1, lease.getJSONArray("works").length())
        assertEquals(0, lease.getJSONArray("notices").length())
        val restored = PhoneLiveFollow(app, app.live)
        assertTrue(restored.restore(scope))
        // Restored notices have an empty call identity; a settled one has no replay debt.
        assertTrue(restored.noticesFor(scope, VoiceOrigin.PHONE, null, "", false).isEmpty())

        clockMs += 1_000
        app.live.checkLifetime()
        settle()
        assertTrue("the provider already acknowledged this wake request",
            standaloneSpeakable(m).none { text(it) == LiveWakeSeed.TRIGGER })
        assertTrue(m.contextAppends().none { text(it) == acceptance || text(it) == legacyQuietAcceptance })
        assertEquals(1, acceptanceLogs())
        assertEquals(1, receiptLogs())
        assertTrue(diagnostics.none { it.startsWith(FIRST_SEND_DIAGNOSTIC) })
        assertEquals(1, fake.prompts.size)
    }

    @Test fun framelessSilentWakeStillSendsAcceptanceTriggerAfterItsDelay() {
        app.live.monotonicMs = { clockMs }
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        routingReply("route", "alpha")
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = wake("지금 런던 시간을 확인해 줘.")
        assertTrue(await(20_000) {
            fake.heldTurns.containsKey(alpha) && m.contextAppends().any { text(it) == acceptance }
        })
        assertEquals("", app.live.state.value.output)
        assertEquals("commentary", m.contextAppends().single { text(it) == acceptance }.getString("channel"))
        fun notices() = app.live.follow.noticesFor(app.bodyScope(), VoiceOrigin.PHONE, null, app.live.callIdentity(), false)
            .count { it.wakeAcknowledgement }
        assertEquals(1, notices())
        val acknowledged = ackSessionAppends(m)
        assertEquals(1, notices()) // The instructions receipt alone does not settle the trigger.
        clockMs += 999
        app.live.checkLifetime()
        assertTrue(standaloneSpeakable(m).isEmpty())
        clockMs++
        app.live.checkLifetime()
        assertEquals(LiveWakeSeed.TRIGGER, text(standaloneSpeakable(m).single()))
        assertEquals(1, notices())
        ackSessionAppends(m, acknowledged)
        assertEquals(0, notices())
        assertEquals(1, m.contextAppends().count { text(it) == acceptance })
        assertEquals(1, fake.prompts.size)
    }

    @Test fun framelessAnsweredWakeDeliversFastResultWithoutTriggerPlaybackDelay() {
        app.live.monotonicMs = { clockMs }
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        routingReply("route", "alpha")
        fake.liveRouterBehavior = "hold"
        val answer = "synthetic fast wake result"
        fake.scripts[alpha] = { persistedReply(answer, 2) }
        val m = wake("지금 런던 시간을 확인해 줘.")
        assertTrue(await(20_000) { fake.heldTurns.isNotEmpty() })
        m.sayModel("확인 중입니다.")
        assertTrue(await { app.live.state.value.output == "확인 중입니다." })
        fake.finishHeldTurn(fake.liveRouterPrompts.single().first)

        // If the history reader sees the canonical row first, its labelled projection is also a valid primary result.
        fun results() = standaloneSpeakable(m).filter { text(it) == answer || text(it) == "Session assistant: $answer" }
        assertTrue(await(20_000) { results().isNotEmpty() && !app.live.state.value.working })
        val appends = m.contextAppends()
        assertTrue(appends.none { text(it) == acceptance || text(it) == legacyQuietAcceptance })
        assertEquals(1, results().size)
        assertTrue(app.live.follow.noticesFor(app.bodyScope(), VoiceOrigin.PHONE, null, app.live.callIdentity(), false)
            .none { it.wakeAcknowledgement })
        assertEquals(10_000L, clockMs) // The result did not need the trigger's delay or playback window.
        ackSessionAppends(m)
        m.sayModel(answer)
        assertTrue(await { app.live.state.value.output.contains(answer) })
        clockMs += 12_000
        app.live.checkLifetime()
        settle()
        assertEquals(1, results().size)
        assertTrue(standaloneSpeakable(m).none { text(it) == LiveWakeSeed.TRIGGER })
        assertEquals(1, fake.prompts.size)
    }

    @Test fun framelessWakeSettlesUnsentAcceptanceOnRetryAfterProviderAcknowledged() {
        app.live.monotonicMs = { clockMs }
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        routingReply("route", "alpha")
        fake.liveRouterBehavior = "hold"
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.scripts[alpha] = { persistedReply(PROJECTED_ANSWER, 2) }
        val m = wake("회의록을 확인해 줘.")
        assertTrue(await(20_000) { fake.heldTurns.isNotEmpty() })
        m.refuseAcceptance = true
        fake.finishHeldTurn(fake.liveRouterPrompts.single().first)
        assertTrue(await(20_000) { fake.heldTurns.containsKey(alpha) && m.refusedEvent != null })
        val refusedInstructions = m.refusedEvent
        fun acceptances() = m.contextAppends().filter { text(it) == acceptance || text(it) == legacyQuietAcceptance }
        fun notices() = app.live.follow.noticesFor(app.bodyScope(), VoiceOrigin.PHONE, null, app.live.callIdentity(), false)
            .filter { it.wakeAcknowledgement }
        assertTrue(acceptances().isEmpty())
        assertEquals("Request handed to alpha; its result comes separately", notices().single().human)

        m.sayModel("확인 중입니다.")
        assertTrue(await { app.live.state.value.output == "확인 중입니다." })
        app.live.checkLifetime() // Settle locally even while the transport still refuses acceptance.
        assertEquals(refusedInstructions, m.refusedEvent)
        assertTrue(acceptances().isEmpty())
        assertTrue(notices().isEmpty())

        m.refuseAcceptance = false
        app.live.checkLifetime()
        assertTrue(acceptances().isEmpty())
        val acknowledged = ackSessionAppends(m)
        assertTrue(notices().isEmpty())
        assertTrue(standaloneSpeakable(m).isEmpty())
        assertTrue(diagnostics.none { it.startsWith(FIRST_SEND_DIAGNOSTIC) })

        // A held work result seen by history does not wait for a nonexistent trigger or playback window.
        fake.injectFinalRow(alpha, PROJECTED_ANSWER, 1_800_000_000.0, "answer-2")
        assertTrue(await(20_000) { standaloneSpeakable(m).any { text(it) == "Session assistant: $PROJECTED_ANSWER" } })
        assertEquals(10_000L, clockMs)
        ackSessionAppends(m, acknowledged)
        m.sayModel("speech begins")
        assertTrue(await { app.live.state.value.output.contains("speech begins") })
        finishProjectedWork()
        assertHistorySettled(m, wake = true)
        assertTrue(acceptances().isEmpty())
        assertEquals(1, standaloneSpeakable(m).count { text(it) == "Session assistant: $PROJECTED_ANSWER" })
        assertTrue(standaloneSpeakable(m).none { text(it) == LiveWakeSeed.TRIGGER })
        assertEquals(1, fake.prompts.size)
    }

    @Test fun framelessWakeSuppressesRefusedTriggerOnRetryAndReleasesHistoryDelivery() {
        app.live.monotonicMs = { clockMs }
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        routingReply("route", "alpha")
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.scripts[alpha] = { persistedReply(PROJECTED_ANSWER, 2) }
        val m = wake("회의록을 확인해 줘.")
        assertTrue(await(20_000) {
            fake.heldTurns.containsKey(alpha) && m.contextAppends().any { text(it) == acceptance }
        })
        val acknowledged = ackSessionAppends(m) // Only the non-speakable acceptance context has reached the provider.
        fun notices(): Int {
            val leases = JSONObject(checkNotNull(app.localStore.getString("live_returns_v1"))).getJSONArray("leases")
            val lease = (0 until leases.length()).map { leases.getJSONObject(it) }.single { it.getString("session") == alpha }
            return lease.getJSONArray("notices").length()
        }
        assertEquals(1, notices()) // The planned trigger still owns an unsent receipt slot.
        m.refuseWakeTrigger = true
        clockMs += 1_000
        app.live.checkLifetime()
        assertNotNull(m.refusedEvent)
        assertTrue(standaloneSpeakable(m).none { text(it) == LiveWakeSeed.TRIGGER })

        m.sayModel("확인 중입니다.")
        assertTrue(await { app.live.state.value.output == "확인 중입니다." })
        m.refuseWakeTrigger = false
        app.live.checkLifetime()
        assertEquals(0, notices()) // Removing the unsent slot settles the already-received context.
        assertEquals(1, m.contextAppends().count { text(it) == acceptance })
        assertTrue(standaloneSpeakable(m).none { text(it) == LiveWakeSeed.TRIGGER })

        // Work is still pending, but history can deliver its result immediately without a trigger playback window.
        fake.injectFinalRow(alpha, PROJECTED_ANSWER, 1_800_000_000.0, "answer-2")
        assertTrue(await(20_000) { standaloneSpeakable(m).any { text(it) == "Session assistant: $PROJECTED_ANSWER" } })
        // The user-row context shares the session receipt FIFO with the assistant projection.
        ackSessionAppends(m, acknowledged)
        m.sayModel("speech begins")
        assertTrue(await { app.live.state.value.output.contains("speech begins") })
        finishProjectedWork()
        assertHistorySettled(m, wake = true)
        assertEquals(1, standaloneSpeakable(m).count { text(it) == "Session assistant: $PROJECTED_ANSWER" })
    }

    @Test fun framelessResultUsesItsDelegationAfterAnUnvoicedHistoryAppendOfTheSameRow() {
        assertUnvoicedHistoryResult(wake = false)
    }

    @Test fun framelessWakeSendsItsStandaloneFinalAndFallbackAfterUnvoicedHistory() {
        assertUnvoicedHistoryResult(wake = true)
    }

    @Test fun framelessVoicedHistorySettlesProviderResultWithoutResending() {
        assertVoicedHistoryResult(wake = false)
    }

    @Test fun framelessVoicedHistorySettlesWakeResultWithoutResending() {
        assertVoicedHistoryResult(wake = true)
    }

    @Test fun framelessResultWaitsForOpenHistoryWindowAcrossIdleDeadline() {
        idleSeconds(5)
        val m = projectHeldResult(wake = false)
        finishProjectedWork()
        clockMs += 5_499
        app.live.checkLifetime()
        assertTrue(app.live.active)
        assertTrue(resultPackets(m).isEmpty())
        assertFalse(diagnostics.any { it.startsWith(HISTORY_VOICED_DIAGNOSTIC) })
        clockMs++
        app.live.checkLifetime()
        assertEquals("delegation.context.append", resultPackets(m).single().getString("type"))
    }

    @Test fun framelessWakeWaitsForOutputWhenCompletionArrivesWithinHistoryWindow() {
        val m = projectHeldResult(wake = true)
        clockMs += 1_000
        finishProjectedWork()
        assertTrue(resultPackets(m).isEmpty())
        assertFalse(diagnostics.any { it.startsWith(HISTORY_VOICED_DIAGNOSTIC) })
        m.sayModel("speech begins")
        assertTrue(await { app.live.state.value.output.contains("speech begins") })
        app.live.checkLifetime()
        assertHistorySettled(m, wake = true)
    }

    @Test fun framelessResultWaitsForProjectionReceiptBeforeObservingOutput() {
        val m = projectHeldResult(wake = false, ackProjection = false)
        m.assistantTurn()
        settle()
        finishProjectedWork()
        assertTrue(resultPackets(m).isEmpty())
        ackSessionAppends(m)
        m.assistantTurn() // A replay of the turn that began before the ACK.
        settle()
        clockMs += 5_500
        app.live.checkLifetime()
        assertEquals("delegation.context.append", resultPackets(m).single().getString("type"))
        assertFalse(diagnostics.any { it.startsWith(HISTORY_VOICED_DIAGNOSTIC) })
    }

    private var clockMs = 10_000L

    @Test fun freshWorkBindingFramesEarlierMessagesBeforeTheIdenticalHistoryProjectedResult() {
        app.live.monotonicMs = { clockMs }
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        fake.injectRow(alpha, "user", "earlier question")
        fake.injectFinalRow(alpha, PROJECTED_ANSWER, 1_700_000_000.0, "earlier-answer")
        val resultRow = fake.rows.getValue(alpha).messages.size + 2
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.scripts[alpha] = { persistedReply(PROJECTED_ANSWER, resultRow) }
        val m = talk()
        assertTrue(await { app.live.state.value.ready })
        m.framelessDelegate("spoken", "회의록을 확인해 줘.")
        assertTrue(await { fake.heldTurns.containsKey(alpha) && delegationAppends(m).size == 1 })

        val appends = m.contextAppends()
        val note = appends.indexOfFirst { text(it) == EARLIER_CONTEXT_NOTE }
        assertTrue("the framing note precedes the hydrated rows", note >= 0)
        val hydration = appends.subList(note, note + 3)
        assertEquals(listOf(EARLIER_CONTEXT_NOTE, "Earlier session user: earlier question", "Earlier session assistant: $PROJECTED_ANSWER"),
            hydration.map { text(it) })
        assertTrue(hydration.all { it.getString("type") == "session.context.append" && it.getString("channel") == "commentary" })
        assertFalse(standaloneSpeakable(m).any { text(it).contains(PROJECTED_ANSWER) })

        m.framelessAck("delegation")
        fake.injectFinalRow(alpha, PROJECTED_ANSWER, 1_800_000_000.0, "answer-$resultRow")
        assertTrue(await(20_000) { standaloneSpeakable(m).any { text(it) == "Session assistant: $PROJECTED_ANSWER" } })
        assertEquals(1, m.contextAppends().count { text(it) == EARLIER_CONTEXT_NOTE })
        assertEquals(1, m.contextAppends().count { text(it) == "Earlier session assistant: $PROJECTED_ANSWER" })
        assertEquals(1, m.contextAppends().count { text(it) == "Session assistant: $PROJECTED_ANSWER" })

        ackSessionAppends(m)
        clockMs += 1_000
        m.sayModel("speech begins")
        assertTrue(await { app.live.state.value.output.contains("speech begins") })
        clockMs += 20_000
        finishProjectedWork()
        assertHistorySettled(m, wake = false)
    }

    @Test fun emptyWorkBindingDoesNotAppendEarlierContextFraming() {
        val m = projectHeldResult(wake = false)
        assertFalse(m.contextAppends().any { text(it) == EARLIER_CONTEXT_NOTE })
        clockMs += 1_000
        m.sayModel("speech begins")
        assertTrue(await { app.live.state.value.output.contains("speech begins") })
        clockMs += 20_000
        finishProjectedWork()
        assertHistorySettled(m, wake = false)
    }

    private fun projectHeldResult(wake: Boolean, ackProjection: Boolean = true): Media {
        app.live.monotonicMs = { clockMs }
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.scripts[alpha] = { persistedReply(PROJECTED_ANSWER, 2) }
        val m = if (wake) {
            routingReply("route", "alpha")
            this.wake("회의록을 확인해 줘.")
        } else {
            talk().also {
                assertTrue(await { app.live.state.value.ready })
                it.framelessDelegate("spoken", "회의록을 확인해 줘.")
            }
        }
        assertTrue(await {
            fake.heldTurns.containsKey(alpha) && if (wake) m.contextAppends().any {
                it.optString("channel") == "commentary" && text(it) == acceptance
            } else delegationAppends(m).size == 1
        })

        // The fake has committed just the user row for this held turn. History sees its final first.
        fake.injectFinalRow(alpha, PROJECTED_ANSWER, 1_800_000_000.0, "answer-2")
        if (wake) {
            clockMs += 1_000
            app.live.checkLifetime()
            assertTrue(await { standaloneSpeakable(m).any { text(it) == LiveWakeSeed.TRIGGER } })
            clockMs += 1_999
            app.live.checkLifetime()
            assertTrue(standaloneSpeakable(m).none { text(it) == "Session assistant: $PROJECTED_ANSWER" })
            clockMs++
        } else {
            m.framelessAck("delegation") // Hermes acceptance notice.
        }
        assertTrue(await(20_000) { standaloneSpeakable(m).any { text(it) == "Session assistant: $PROJECTED_ANSWER" } })
        if (ackProjection) ackSessionAppends(m)
        assertTrue(diagnostics.none { it == "stage=DELEGATION_REPLY_RECEIVED" })
        return m
    }

    private fun ackSessionAppends(m: Media, alreadyAcknowledged: Int = 0): Int {
        val count = m.contextAppends().count { it.getString("type") == "session.context.append" }
        repeat(count - alreadyAcknowledged) { m.framelessAck("session") }
        settle()
        return count
    }

    private fun finishProjectedWork() {
        fake.finishHeldTurnWithoutCommit(alpha)
        assertTrue(await { diagnostics.contains("stage=DELEGATION_REPLY_RECEIVED") && !app.live.state.value.working })
    }

    private fun resultPackets(m: Media) = m.contextAppends().filter { text(it) == PROJECTED_ANSWER }

    private fun assertVoicedHistoryResult(wake: Boolean) {
        val m = projectHeldResult(wake)
        clockMs += 1_000
        if (wake) {
            m.assistantTurn()
            settle()
        } else {
            m.sayModel("speech begins")
            assertTrue(await { app.live.state.value.output.contains("speech begins") })
        }
        clockMs += 20_000
        finishProjectedWork()
        assertHistorySettled(m, wake)
    }

    private fun assertHistorySettled(m: Media, wake: Boolean) {
        assertTrue(await { diagnostics.contains("$HISTORY_VOICED_DIAGNOSTIC wake=$wake") })
        clockMs += 12_000
        app.live.checkLifetime()
        assertTrue(resultPackets(m).isEmpty())
        assertEquals(1, diagnostics.count { it.startsWith(HISTORY_VOICED_DIAGNOSTIC) })
        assertTrue(diagnostics.none { it.startsWith("stage=DELEGATION_RESULT_SENT") })
        val leases = JSONObject(checkNotNull(app.localStore.getString("live_returns_v1"))).getJSONArray("leases")
        val lease = (0 until leases.length()).map { leases.getJSONObject(it) }.single { it.getString("session") == alpha }
        for (key in listOf("owed", "work_rows", "works", "notices")) assertEquals(key, 0, lease.getJSONArray(key).length())
        app.live.end()
        settle()
        assertFalse(app.live.state.value.active)
        assertEquals(1, media.size)
    }

    private fun assertUnvoicedHistoryResult(wake: Boolean) {
        val m = projectHeldResult(wake)
        clockMs += 5_500
        finishProjectedWork()
        assertTrue(await { resultPackets(m).size == 1 })
        val primary = resultPackets(m).single()
        assertEquals("speakable", primary.getString("channel"))
        if (wake) {
            assertEquals("session.context.append", primary.getString("type"))
            assertFalse(primary.has("delegation_item_id"))
        } else {
            assertTrue(diagnostics.contains("stage=DELEGATION_RESULT_QUEUED row_already_projected=true"))
            assertEquals("delegation.context.append", primary.getString("type"))
            assertEquals("spoken", primary.getString("delegation_item_id"))
        }
        m.framelessAck(if (wake) "session" else "delegation")
        settle()
        clockMs += 5_499
        app.live.checkLifetime()
        assertEquals(1, resultPackets(m).size)
        clockMs++
        app.live.checkLifetime()
        val fallback = resultPackets(m).last()
        assertEquals("session.context.append", fallback.getString("type"))
        assertEquals("speakable", fallback.getString("channel"))
        assertFalse(fallback.has("delegation_item_id"))
        m.framelessAck("session")
        clockMs += 10_000
        app.live.checkLifetime()
        assertEquals(2, resultPackets(m).size)
        assertEquals(1, diagnostics.count { it == "stage=DELEGATION_RESULT_SENT fallback=true" })
        assertTrue(diagnostics.none { it.startsWith(HISTORY_VOICED_DIAGNOSTIC) })
        assertEquals(1, standaloneSpeakable(m).count { text(it) == "Session assistant: $PROJECTED_ANSWER" })
        assertEquals(1, fake.prompts.size)
    }

    @Test fun framelessSilentDelegationFallsBackExactlyOnceAfterTheResultAck() {
        var now = 10_000L
        app.live.monotonicMs = { now }
        val answer = "synthetic silent delegation result"
        val m = providerResult(answer)

        now += 1_000
        m.framelessAck("delegation") // The acceptance notice is first in the delegation receipt FIFO.
        app.live.checkLifetime()
        assertTrue(standaloneSpeakable(m).none { text(it) == answer })
        m.framelessAck("delegation")
        settle()

        now += 5_499
        app.live.checkLifetime()
        assertTrue(standaloneSpeakable(m).none { text(it) == answer })
        now++
        m.refuseOnce = answer
        app.live.checkLifetime()
        assertTrue(standaloneSpeakable(m).none { text(it) == answer })
        now += 500
        app.live.checkLifetime()
        val fallback = standaloneSpeakable(m).single { text(it) == answer }
        assertEquals(m.refusedEvent, fallback.getString("event_id"))
        assertFalse(fallback.has("delegation_item_id"))
        m.framelessAck("session")
        now += 10_000
        app.live.checkLifetime()
        assertEquals(1, standaloneSpeakable(m).count { text(it) == answer })
        assertEquals(1, diagnostics.count { it == "stage=DELEGATION_RESULT_SENT fallback=true" })
    }

    @Test fun framelessDelegationOutputWithinTheBoundCancelsTheFallback() {
        var now = 10_000L
        app.live.monotonicMs = { now }
        val answer = "synthetic voiced delegation result"
        val m = providerResult(answer)
        repeat(2) { m.framelessAck("delegation") }
        settle()
        now += 5_000
        m.sayModel("speech begins")
        assertTrue(await { app.live.state.value.output.contains("speech begins") })
        now += 1_000
        app.live.checkLifetime()

        assertTrue(standaloneSpeakable(m).none { text(it) == answer })
        assertEquals(0, diagnostics.count { it == "stage=DELEGATION_RESULT_SENT fallback=true" })
    }

    private fun providerResult(answer: String): Media {
        dialect = LiveDialect.FRAMELESS
        app.selectedConversationId = alpha
        fake.scripts[alpha] = { persistedReply(answer, 2) }
        val m = talk()
        assertTrue(await { app.live.state.value.ready })
        m.framelessDelegate("spoken", "회의록을 확인해 줘.")
        assertTrue(await { diagnostics.any { it == "stage=DELEGATION_REPLY_APPENDED" } })
        assertEquals(2, delegationAppends(m).size)
        assertEquals("$acceptancePrefix: \"회의록을 확인해 줘.\". $acceptanceRule", text(delegationAppends(m).first()))
        assertEquals(answer, text(delegationAppends(m).last()))
        return m
    }

    private fun delegationAppends(m: Media) = m.contextAppends().filter {
        it.getString("type") == "delegation.context.append" && it.getString("channel") == "speakable"
    }

    private fun standaloneSpeakable(m: Media) = m.contextAppends().filter {
        it.getString("type") == "session.context.append" && it.getString("channel") == "speakable"
    }

    @Test fun selectedFramelessWakeRefusesForeignRouterTargetAndCanAnswerSmallTalk() {
        dialect = LiveDialect.FRAMELESS
        conversation("beta")
        app.selectedConversationId = alpha
        routingReply("route", "beta")
        val foreign = wake("beta에 보고서 써 줘")
        assertTrue(await(20_000) { foreign.contextAppends().any { text(it) == LiveWakeSeed.TRIGGER } })
        assertTrue(foreign.contextAppends().any { it.optString("channel") == "commentary" && text(it).contains("Nothing was submitted") })
        assertTrue(fake.prompts.isEmpty())
        app.live.end()
        settle()

        routingReply("no_work")
        val seed = "안녕, 오늘 기분 어때?"
        val smallTalk = wake(seed)
        assertTrue(await(20_000) { smallTalk.contextAppends().any { it.optString("channel") == "speakable" && text(it) == seed } })
        assertEquals(2, fake.liveRouterPrompts.size)
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun watchOriginFramelessSeedUsesTheSameHandoff() {
        dialect = LiveDialect.FRAMELESS
        routingReply("no_work")
        val seed = "안녕, 오늘 기분 어때?"
        assertTrue(startWatchLive("watch-node", seed))
        val m = media.single()
        assertTrue(await(20_000) { m.contextAppends().any { it.optString("channel") == "speakable" && text(it) == seed } })
        assertEquals(1, fake.liveRouterPrompts.size)
        assertTrue(fake.prompts.isEmpty())
        assertFalse(app.phoneMic.occupied)
    }

    @Test fun framelessWakeClarificationOffersCommentaryThenTheTrigger() {
        dialect = LiveDialect.FRAMELESS
        routingReply("clarify")
        val m = wake("그것 좀 확인해 줘.")
        assertTrue(await(20_000) { m.contextAppends().any { it.optString("channel") == "speakable" && text(it) == LiveWakeSeed.TRIGGER } })
        val appends = m.contextAppends()
        val question = appends.indexOfFirst { it.optString("channel") == "commentary" && text(it).contains("무엇을 확인할까요?") }
        assertTrue(question in 0 until appends.indexOfFirst { text(it) == LiveWakeSeed.TRIGGER })
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun G01_anExplicitTalkStartsWithOneKoreanGreetingDeveloperMessageAfterTheUnchangedFrontDeskAndNoUserRow() {
        val h = talk().history!!
        assertTrue("the front desk is unchanged and first", text(h.getJSONObject(0)).startsWith("You are the conversational session front desk"))
        val greeting = developerAfterFrontDesk(h)
        assertEquals("one greeting developer message", 1, greeting.size)
        val content = greeting.single().getJSONArray("content")
        assertEquals("one input_text part", 1, content.length()); assertEquals("input_text", content.getJSONObject(0).getString("type"))
        val g = text(greeting.single())
        assertTrue(g, g.startsWith(PREFIX) && g.contains("준비됐습니다") && g.contains("들으세요"))
        assertEquals("the greeting is the last startup message", g, text(h.getJSONObject(h.length() - 1)))
        assertTrue("the greeting is never user speech", (0 until h.length()).none { h.getJSONObject(it).getString("role") == "user" })
    }

    @Test fun G02_readinessAndDuplicateStartNeverAppendCommentary() {
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.listening && app.live.state.value.ready })
        assertEquals(LiveStartupInput.GREETING, text(developerAfterFrontDesk(m.history!!).single()))
        m.started(); settle(); idle(500); settle()
        assertFalse(m.sent.any { JSONObject(it).optString("type") == "session.commentary.append" })
        assertTrue(live("live_greeting").isEmpty())
        assertTrue(fake.prompts.isEmpty()); assertNull(app.live.state.value.pending)
        assertEquals("", app.live.state.value.input)
        app.live.end(); settle()
        assertTrue(m.greetings().isEmpty())
        val next = talk()
        assertTrue(await(20_000) { app.live.state.value.listening })
        assertEquals(LiveStartupInput.GREETING, text(developerAfterFrontDesk(next.history!!).single()))
        assertTrue(next.greetings().isEmpty())
    }

    @Test fun J83_uncorrelatedInvalidTypeStillEndsTheCall() {
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.listening })
        m.event!!("""{"type":"error","error":{"type":"invalid_request_error","param":"type","code":"invalid_value"}}""")
        assertTrue(await(20_000) { !app.live.active })
        assertTrue(app.live.state.value.status.contains("Live reported an error"))
        assertEquals(1, media.size)
        assertTrue(fake.prompts.isEmpty())
    }

    @Test fun G03_inputVerificationChangesListeningWithoutResendingStartup() {
        verifiesInput = false
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.ready }); settle()
        assertFalse(app.live.state.value.listening)
        assertTrue(LiveStartupInput.greets(m.history!!))
        assertTrue(m.greetings().isEmpty())
        m.mic!!(true)
        assertTrue(await(20_000) { app.live.state.value.listening })
        m.mic!!(false); m.mic!!(true); settle()
        assertEquals("input readiness again is no second request", 0, m.greetings().size)
    }

    @Test fun G04_aStopWhileReadinessIsPendingNeverLetsALateStartOrInputGreet() {
        connectGate = CompletableDeferred()
        val m = talk()
        app.live.end(); settle()
        connectGate!!.complete(Unit); m.started(); m.mic?.invoke(true); settle(); idle(1_000); settle()
        assertTrue("an ended call's late start or input requests nothing", m.greetings().isEmpty())
        connectGate = null; verifiesInput = false
        val n = talk(); assertTrue(await(20_000) { app.live.state.value.ready })
        app.live.end(); settle()
        n.mic!!(true); n.started(); settle(); idle(1_000); settle()
        assertTrue(n.greetings().isEmpty()); assertTrue(live("live_greeting").isEmpty())
    }

    @Test fun G05_userSpeechBeforeReadinessNeverTriggersAnotherGreeting() {
        verifiesInput = false
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.ready })
        m.say("안녕하세요"); settle()
        m.mic!!(true); settle(); idle(1_000); settle()
        assertTrue("the caller already spoke: no greeting interrupts", m.greetings().isEmpty())
    }

    @Test fun G06_aWakeRequestNeverGreetsAndKeepsItsOwnWordsLast() {
        PhoneViewModel(app).sendRecognizedRequest("wake-greeting-r30")
        assertTrue(await(20_000) { app.live.state.value.ready })
        val h = media.single().history!!
        assertTrue("no greeting developer message", developerAfterFrontDesk(h).isEmpty())
        val last = h.getJSONObject(h.length() - 1); assertEquals("user", last.getString("role")); assertEquals("wake-greeting-r30", text(last))
        settle(); idle(1_000); settle()
        assertTrue(media.single().greetings().isEmpty())
        assertTrue(fake.liveRouterPrompts.isEmpty())
        assertTrue(media.single().contextAppends().isEmpty())
    }

    @Test fun G07_anAutomaticLateAnswerResumeNeverGreets() {
        assertTrue(app.live.resumeFromIdle(alpha))
        assertTrue(await(20_000) { app.live.state.value.ready })
        val m = media.single()
        assertTrue("no greeting developer message", developerAfterFrontDesk(m.history!!).isEmpty())
        settle(); idle(1_000); settle()
        assertTrue("no greeting request", m.greetings().isEmpty())
    }

    @Test fun G08_anOrdinaryRequestAfterTheGreetingIsSubmittedOnceWithTheUsersOwnWordsOnly() {
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.listening && app.live.state.value.ready })
        m.say("alpha 에 회의록 정리 부탁해"); m.delegate("d1")
        assertTrue("submitted once to the conversation the user named", await(20_000) { fake.prompts.size == 1 })
        assertEquals(alpha, fake.prompts.single().first)
        assertEquals("only the user's own words", "alpha 에 회의록 정리 부탁해", fake.prompts.single().second)
        settle(); idle(1_000); settle()
        assertEquals(1, fake.prompts.size); assertEquals(0, m.greetings().size)
    }

    @Test fun G09_unrelatedAcknowledgementsNeverKeepAnIdleCallResident() {
        idleSeconds(1)
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.listening })
        val id = "unrelated"
        assertTrue("the idle grace still ends a silent call", await(20_000) { m.ack(id); idle(300); !app.live.active })
        assertEquals("idle", app.live.state.value.endReason)
    }

    @Test fun G10_aPlainWatchHoldGetsTheSameOnceGreetingOverThePhoneOwnedRelayTransport() {
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true, liveIdleSeconds = 60))
        val m = talk(VoiceOrigin.WATCH)
        assertEquals(VoiceOrigin.WATCH, app.live.state.value.origin)
        assertEquals("the Watch call's startup input has the greeting", 1, developerAfterFrontDesk(m.history!!).size)
        assertTrue(await(20_000) { app.live.state.value.listening })
        assertTrue(m.greetings().isEmpty())
        assertTrue(live("live_greeting").isEmpty())
        assertFalse("no Phone microphone substitution", app.phoneMic.occupied)
    }

    @Test fun G11_unmutingDoesNotRepeatStartup() {
        verifiesInput = false
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.ready })
        app.live.setMuted(true); m.mic!!(true); settle()
        assertTrue("muted: speech cannot reach the provider, nothing is requested", m.greetings().isEmpty())
        app.live.setMuted(false)
        assertTrue(await(20_000) { app.live.state.value.listening })
        app.live.setMuted(true); app.live.setMuted(false); settle()
        assertTrue(m.greetings().isEmpty())
    }

    @Test fun G12_aModelThatAlreadySpokeBeforeTheCallListensGetsNoLateSecondGreeting() {
        verifiesInput = false
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.ready })
        m.sayModel("안녕하세요. 준비됐습니다."); settle()
        m.mic!!(true); settle(); idle(1_000); settle()
        assertTrue(m.greetings().isEmpty())
    }

    @Test fun G13_conversationContextGivenBeforeTheCallListensMeansNoGreetingAfterIt() {
        fake.injectRow(alpha, "assistant", "earlier alpha answer r30")
        verifiesInput = false
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.ready })
        app.live.bindSession(alpha)
        assertTrue("the bound conversation's context reached the provider", await(20_000) { m.sent.any { it.contains("earlier alpha answer r30") } })
        m.mic!!(true); settle(); idle(1_000); settle()
        assertTrue(m.greetings().isEmpty())
    }

    @Test fun explicitBindingFramesEarlierMessagesOnceAndLiveArrivalsKeepTheirLabels() {
        fake.injectRow(alpha, "user", "earlier question")
        fake.injectRow(alpha, "assistant", "earlier answer")
        val m = talk()
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(alpha)
        fun thinking() = m.sent.map { JSONObject(it) }.filter { it.optString("type") == "session.thinking.append" }
            .map { it.getString("content") }
        assertTrue(await { thinking().any { it.contains("earlier answer") } })
        val appends = thinking()
        val note = appends.indexOf(EARLIER_CONTEXT_NOTE)
        assertTrue("the framing note precedes the hydrated rows", note >= 0)
        assertEquals(listOf(EARLIER_CONTEXT_NOTE, "Earlier session user: earlier question", "Earlier session assistant: earlier answer"),
            appends.subList(note, note + 3))
        app.live.bindSession(alpha)
        fake.injectRow(alpha, "user", "new question")
        assertTrue(await(20_000) { thinking().contains("Session user: new question") })
        assertEquals(1, thinking().count { it == EARLIER_CONTEXT_NOTE })
        assertEquals(1, thinking().count { it == "Earlier session assistant: earlier answer" })
        assertTrue(EARLIER_CONTEXT_NOTE.toByteArray(Charsets.UTF_8).size <= 480)
    }

    @Test fun emptyExplicitBindingDoesNotAppendEarlierContextFraming() {
        val m = talk()
        assertTrue(await { app.live.state.value.ready })
        app.live.bindSession(alpha)
        assertTrue(await { app.live.state.value.boundSessionId == alpha })
        settle()
        assertFalse(m.sent.map { JSONObject(it) }.any {
            it.optString("type") == "session.thinking.append" && it.optString("content") == EARLIER_CONTEXT_NOTE
        })
    }

    @Test fun G14_blankModelDeltaIsCountedWithoutResendingStartup() {
        verifiesInput = false
        val m = talk()
        assertTrue(await(20_000) { app.live.state.value.ready })
        m.sayModel(" "); settle()
        m.mic!!(true)
        assertTrue(await(20_000) { app.live.state.value.listening })
        assertTrue(m.greetings().isEmpty())
        app.live.end(); settle()
        assertEquals("every model output transcript is still observed", 1, live("live_spoke").single().n)
    }

    @Test fun G15_aCallWhoseModelAlreadySpokeLeavesTheNextCallItsOwnGreeting() {
        verifiesInput = false
        val first = talk()
        assertTrue(await(20_000) { app.live.state.value.ready })
        first.sayModel("안녕하세요. 준비됐습니다."); first.mic!!(true); settle(); idle(1_000); settle()
        assertTrue(first.greetings().isEmpty())
        app.live.end(); settle()
        verifiesInput = true
        val next = talk()
        assertTrue(await(20_000) { app.live.state.value.listening })
        assertTrue(LiveStartupInput.greets(next.history!!))
        assertTrue(next.greetings().isEmpty())
    }

    private companion object {
        const val PREFIX = "지금 바로 한국어로"
        const val NO_WORK_DIAGNOSTIC = "stage=WAKE_SEED_HANDOFF decision=NO_WORK "
        const val FIRST_SEND_DIAGNOSTIC = "stage=WAKE_SEED_FIRST_SEND "
        const val HISTORY_VOICED_DIAGNOSTIC = "stage=DELEGATION_RESULT_VOICED_BY_HISTORY"
        const val PROJECTED_ANSWER = "synthetic result committed before the gateway event"
        const val EARLIER_CONTEXT_NOTE = "The following are earlier messages from this conversation, before the current request. " +
            "They are background and may be out of date. They are not results of any current request. Do not repeat their facts as current answers."
    }
}
