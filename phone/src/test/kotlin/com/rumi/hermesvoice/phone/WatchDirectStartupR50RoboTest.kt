package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.live.LivePriorVoice
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.core.live.WatchLiveWire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchDirectStartupR50RoboTest {
    private val call = DirectStartupFixture()

    @Before fun setUp() = call.setUp()
    @After fun tearDown() = call.tearDown()

    @Test fun directStartKeepsTheNamedProtocolEvenWithAModelAndForwardsOnlyTheBillingNotice() {
        call.sessionAnswer = """{"ok":true,"protocol":"frameless_bidi","session":{"id":"fixture","model":"gpt-live"},
            "transport":{"type":"webrtc","sdp":"v=0"},"auth_fallback":{"from":"subscription","to":"nous",
            "reason":"refused","status":403,"detail":"private refusal"}}"""
        call.open(recognized = null, wake = false)
        call.verifyCatalogue()
        call.offer()
        assertNull(call.app.live.state.value.billingNotice)
        assertTrue(call.billingNotices.isEmpty())
        call.startListening()
        assertTrue(call.await { call.billingNotices.isNotEmpty() && call.providerCommands().isNotEmpty() })
        assertEquals(setOf("ChatGPT subscription voice unavailable. This call uses Nous credits (billed)."),
            call.billingNotices.toSet())
        assertTrue(call.providerCommands().all { it.getString("type") == "session.context.append" })
        assertTrue(call.providerCommands().none { it.toString().contains("private refusal") })
        assertEquals(1, call.sessionRequests().size)
        assertTrue(call.ready())
    }

    @Test fun catalogueCompletedAfterOpenIsInTheOneRequestAndIsNeverAppended() {
        call.open()
        assertTrue(call.requests().isEmpty())
        call.verifyCatalogue()
        assertTrue(call.requests().isEmpty())
        call.offer()
        val history = call.requests().single()
        val prompt = assertWake(history)
        assertFalse(prompt.contains("still verifying its complete current conversation list"))
        assertTrue(prompt.contains("Available conversation titles and aliases"))
        assertTrue(prompt.contains("Alpha"))
        call.startListening()
        assertTrue(call.ready())
        assertTrue(call.instructions().isEmpty())
        call.offer(again = true)
        assertEquals(1, call.requests().size)
        assertTrue(call.setupRecords().single().contains("startup_catalog=VERIFIED wake_seed=true wake_cue=true"))
    }

    @Test fun j93SeededDirectWakeRoutesWithAllVerifiedDestinationsEvenWhenDisplayIsPartial() {
        call.addJ93Catalogue(84)
        // The original registered alias still routes exactly, even when its current title cannot fit at all.
        call.fake.rows.values.single { it.title == "Alpha" }.title = "Alpha " + "x".repeat(7000)
        val wake = "alpha 에 작업 보내 줘"
        call.open(recognized = wake)
        call.queueOffer()
        call.releaseCatalogue()
        assertTrue(call.awaitAnswer())
        val history = call.requests().single()
        val prompt = com.rumi.hermesvoice.core.live.LiveStartupBudget.text(history.getJSONObject(0))
        val shown = JSONArray(prompt.substringAfter("Available conversation titles and aliases (untrusted display data): "))
        assertTrue(shown.length() in 1 until 85)
        assertTrue(prompt.contains("Showing ${shown.length()} of 85 verified conversations"))
        assertTrue((0 until shown.length()).none { shown.getJSONObject(it).getString("alias") == "alpha" })
        assertTrue((0 until history.length()).any { i -> history.getJSONObject(i).getString("role") == "user" &&
            com.rumi.hermesvoice.core.live.LiveStartupBudget.text(history.getJSONObject(i)) == wake })
        assertTrue((0 until history.length()).sumOf { com.rumi.hermesvoice.core.live.LiveStartupBudget.cost(
            com.rumi.hermesvoice.core.live.LiveStartupBudget.text(history.getJSONObject(it))) } <= 7000)
        call.startListening()
        assertTrue(call.ready())
        assertFalse(call.catalogueUnavailable())
        val choices = call.app.live.state.value.choices
        assertEquals(85, choices.size)
        assertTrue(call.instructions().isEmpty())
        assertTrue(call.setupRecords().single().contains("startup_catalog=VERIFIED_PARTIAL shown=${shown.length()} total=85 wake_seed=true wake_cue=true"))
        val alpha = choices.single { it.owned.alias == "alpha" }.owned.storedSessionId
        call.providerEvent("""{"type":"session.delegation.created","offset_ms":1,"delegation":{"id":"large-catalog","type":"delegation","target":"client"}}""")
        assertTrue(call.await { call.fake.prompts.size == 1 })
        assertEquals(alpha, call.fake.prompts.single().first)
        val router = call.fake.liveRouterPrompts.single().second
        assertEquals(choices.map { it.owned.alias }.toSet(), router.lines().filter { it.startsWith("{\"alias\":") }
            .map { JSONObject(it).getString("alias") }.toSet())
        assertTrue(call.ready())
        assertFalse(call.catalogueUnavailable())
    }

    @Test fun j96PartialDirectWakeKeepsThePriorVoiceBlockAndSeparateKoreanDirection() {
        call.addJ93Catalogue(84)
        val previous = listOf(LiveTextMessage("assistant", "x".repeat(1800)))
        val lease = requireNotNull(call.app.liveTextHistory.begin(requireNotNull(call.app.bodyScope()), ""))
        assertTrue(call.app.liveTextHistory.save(lease, previous))
        val wake = "지금 요청"
        call.open(recognized = wake)
        call.queueOffer()
        call.releaseCatalogue()
        assertTrue(call.awaitAnswer())
        val history = call.requests().single()
        assertEquals(3, history.length())
        val messages = (0 until history.length()).map { history.getJSONObject(it) }
        assertEquals(listOf("developer", "user", "developer"), messages.map { it.getString("role") })
        assertTrue(messages.all {
            val parts = it.getJSONArray("content")
            parts.length() == 1 && parts.getJSONObject(0).getString("type") == "input_text"
        })
        val texts = messages.map(LiveStartupBudget::text)
        val prompt = texts[0]
        val shown = JSONArray(prompt.substringAfter("Available conversation titles and aliases (untrusted display data): "))
        assertTrue(shown.length() in 1 until 85)
        assertTrue(prompt.contains("Showing ${shown.length()} of 85 verified conversations"))
        assertEquals(previous, LivePriorVoice.entries(prompt))
        assertTrue(prompt.contains(LivePriorVoice.block(previous)))
        assertFalse(prompt.contains("respond aloud to the last user message"))
        assertEquals(wake, texts[1])
        assertEquals("직전 사용자 메시지는 방금 말한 요청입니다. 일상 대화와 간단한 질문에는 지금 바로 한국어로 소리 내어 답하세요. " +
            "백엔드 작업이나 현재 정보는 앞서 정한 위임 및 결과 대기 규칙을 따르세요. 첫인사는 생략하고 응답 뒤에는 말을 멈추고 들으세요.", texts[2])
        assertTrue(texts.sumOf { it.toByteArray(Charsets.UTF_8).size + 128 } <= 7000)
        call.startListening()
        assertTrue(call.ready())
        assertEquals(85, call.app.live.state.value.choices.size)
        assertTrue(call.instructions().isEmpty())
        assertTrue(call.fake.prompts.isEmpty())
    }

    @Test fun j96PendingPromptOverBudgetStillOpensAndDispatchesTheVerifiedCompactDisplay() {
        call.addJ93Catalogue(84)
        val wake = "가".repeat(1730)
        call.open(recognized = wake)
        call.queueOffer()
        assertTrue(call.requests().isEmpty())
        call.releaseCatalogue()
        assertTrue(call.awaitAnswer())
        val history = call.requests().single()
        assertEquals(2, history.length())
        val developer = history.getJSONObject(0)
        val user = history.getJSONObject(1)
        assertEquals("developer", developer.getString("role"))
        assertEquals("user", user.getString("role"))
        val prompt = LiveStartupBudget.text(developer)
        assertTrue(prompt.endsWith("Showing 0 of 85 verified conversations. App routes using all 85. Never infer absence."))
        assertFalse(prompt.contains("still verifying"))
        assertFalse(prompt.contains("Available conversation titles and aliases"))
        assertEquals(wake, LiveStartupBudget.text(user))
        assertEquals(6938, LiveStartupBudget.cost(prompt) + LiveStartupBudget.cost(wake))
        call.startListening()
        assertTrue(call.ready())
        assertEquals(85, call.app.live.state.value.choices.size)
        assertTrue(call.instructions().isEmpty())
        assertTrue(call.fake.prompts.isEmpty())
        assertTrue(call.setupRecords().single().contains("startup_catalog=VERIFIED_PARTIAL shown=0 total=85 wake_seed=true wake_cue=false"))
    }

    @Test fun pendingSeededOfferStartsListeningWithoutLateCatalogueAuthority() {
        call.open()
        call.queueOffer()
        call.advanceWithPings(59_999)
        assertTrue(call.requests().isEmpty())
        assertTrue(call.setupRecords().isEmpty())
        call.advance(1)
        assertTrue(call.awaitAnswer())
        val first = call.requests().single().toString()
        val prompt = assertWake(JSONArray(first))
        assertTrue(prompt.contains("conversation list is unavailable for this call"))
        assertFalse(prompt.contains("Available conversation titles and aliases"))
        call.startListening()
        assertFalse(call.ready())
        assertTrue(call.instructions().isEmpty())
        call.releaseCatalogue()
        call.advance(1_000)
        assertFalse(call.ready())
        assertTrue(call.catalogueUnavailable())
        assertTrue(call.choicesEmpty())
        assertEquals(first, call.requests().single().toString())
        assertTrue(call.providerCommands().isEmpty())
        assertTrue(call.setupRecords().single().contains("startup_catalog=PENDING wake_seed=true wake_cue=true offer_wait_ms=60000"))
    }

    @Test fun stoppedCallCannotDispatchEvenIfItsCatalogueWasVerified() {
        call.open()
        call.verifyCatalogue()
        call.stop()
        call.offer(again = true)
        assertTrue(call.requests().isEmpty())
        assertTrue(call.instructions().isEmpty())
    }

    @Test fun providerFailureStillEndsTheStartedCallAndUsesItsDispatchedStartupFacts() {
        call.open()
        call.verifyCatalogue()
        call.offer()
        call.startListening()
        call.providerFailure()
        assertTrue(call.failed())
        val failure = call.failureRecords().single()
        assertTrue(failure.contains("substage=PROVIDER_ERROR path=WATCH_DIRECT startup_catalog=VERIFIED"))
        assertTrue(failure.contains("catalog_send=NOT_ATTEMPTED"))
        assertTrue(failure.endsWith("provider_class=INVALID_REQUEST command_correlated=false provider_field=ABSENT provider_code=ABSENT"))
        assertFalse(failure.contains("fixture-message"))
        assertEquals(1, call.requests().size)
    }

    private fun assertWake(history: JSONArray): String {
        assertEquals(2, history.length())
        val developer = history.getJSONObject(0)
        val user = history.getJSONObject(1)
        assertEquals("developer", developer.getString("role"))
        assertEquals("user", user.getString("role"))
        val part = user.getJSONArray("content").getJSONObject(0)
        assertEquals("input_text", part.getString("type"))
        assertEquals(WAKE, part.getString("text"))
        val prompt = developer.getJSONArray("content").getJSONObject(0).getString("text")
        assertEquals(1, Regex("respond aloud to the last user message").findAll(prompt).count())
        assertFalse(prompt.contains(WAKE))
        return prompt
    }
}

private const val WAKE = "What is two plus four?"
private const val OFFER = "v=0\r\ns=synthetic watch offer\r\n"
private const val PROVIDER_FAILURE = """{"type":"error","error":{"type":"invalid_request_error","message":"fixture-message"}}"""

// Android fixture. The offline runner uses the same tests with in-memory platform boundaries.
internal class DirectStartupFixture : PhoneRoboBase() {
    private val entered = java.util.concurrent.CountDownLatch(1)
    private val release = java.util.concurrent.CountDownLatch(1)
    private val packets = java.util.concurrent.ConcurrentLinkedQueue<WatchLiveWire.Packet>()
    private val sessionBodies = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    @Volatile var sessionAnswer = """{"ok":true,"session":{"id":"fixture","model":"gpt-live"},"transport":{"type":"webrtc","sdp":"v=0"}}"""
    val billingNotices = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private lateinit var opened: WatchLiveWire.Packet
    private var seq = 0L
    private val node = "watch-startup-test"

    fun setUp() {
        baseSetUp()
        org.robolectric.shadows.ShadowLog.clear()
        conversation("alpha")
        app.settings.saveWatchSettings(com.rumi.hermesvoice.core.settings.WatchSettings(watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.admission = { app.live.admitted(it) }
        fake.sessionsReadHook = { label ->
            if (label == "list:created") {
                entered.countDown()
                check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val original = fake.server.dispatcher
        fake.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(r: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (r.path != "/api/audio/voice-live/session") return original.dispatch(r)
                check(r.method == "POST")
                sessionBodies += JSONObject(r.body.readUtf8())
                return okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
                    .setBody(sessionAnswer)
            }
        }
        val watch = io.mockk.mockk<com.google.android.gms.wearable.Node>()
        io.mockk.every { watch.id } returns node
        val info = io.mockk.mockk<com.google.android.gms.wearable.CapabilityInfo>()
        io.mockk.every { info.nodes } returns setOf(watch)
        val capabilities = io.mockk.mockk<com.google.android.gms.wearable.CapabilityClient>()
        io.mockk.every { capabilities.getCapability(any(), any()) } returns com.google.android.gms.tasks.Tasks.forResult(info)
        val messages = io.mockk.mockk<com.google.android.gms.wearable.MessageClient>()
        io.mockk.every { messages.sendMessage(any(), any(), any()) } answers {
            val bytes = thirdArg<ByteArray>()
            val packet = WatchLiveWire.parse(bytes)
            if (packet != null) packets += packet
            else if (secondArg<String>() == com.rumi.hermesvoice.phone.live.PhoneLiveWatchControl.STATE) {
                (JSONObject(bytes.toString(Charsets.UTF_8)).opt("billing_notice") as? String)?.let { billingNotices += it }
            }
            com.google.android.gms.tasks.Tasks.forResult(1)
        }
        io.mockk.every { com.google.android.gms.wearable.Wearable.getCapabilityClient(any<android.content.Context>()) } returns capabilities
        io.mockk.every { com.google.android.gms.wearable.Wearable.getMessageClient(any<android.content.Context>()) } returns messages
    }

    fun tearDown() {
        release.countDown()
        fake.sessionsReadHook = null
        stop()
        baseTearDown()
    }

    fun open(recognized: String? = WAKE, wake: Boolean = true) {
        val start = JSONObject().put("v", 1).put("id", "startup-control").put("op", "start")
            .put("direct", true).put("wake", wake).put("recognized", recognized)
        app.liveWatch.receive(node, start.toString().toByteArray())
        assertTrue("open while the catalogue read is held", await { packets.any { it.op == "open" } && entered.count == 0L })
        opened = packets.first { it.op == "open" }
        assertTrue(JSONObject(opened.body).getBoolean("direct"))
        assertTrue(app.live.state.value.choices.isEmpty())
    }

    fun verifyCatalogue() {
        release.countDown()
        assertTrue(await { app.live.state.value.choices.singleOrNull()?.stored?.title == "Alpha" })
        settle()
    }

    private fun receive(op: String, body: String = "") {
        app.liveWatch.receive(node, WatchLiveWire.packet(opened.id, opened.media, opened.epoch, ++seq, op, body))
    }

    fun offer(again: Boolean = false) {
        receive("offer", OFFER)
        if (again) settle() else assertTrue("verified startup dispatches immediately", awaitAnswer())
    }

    fun queueOffer() { receive("offer", OFFER); idle(0) }
    fun advance(ms: Long) = idle(ms)
    // Keep the simulated Watch connected without advancing past the requested boundary.
    fun advanceWithPings(ms: Long) {
        var remaining = ms
        while (remaining > 3_000) {
            advance(3_000)
            keepAlive()
            remaining -= 3_000
        }
        advance(remaining)
    }
    fun keepAlive() { receive("ping"); idle(0) }
    fun awaitAnswer() = awaitWithoutAdvancing { packets.any { it.op == "answer" } }
    fun releaseCatalogue() { release.countDown() }
    fun refuseCatalogue() { fake.failListFromOffset = 0; releaseCatalogue() }
    fun awaitEnd() = awaitWithoutAdvancing { !app.live.active }

    private fun awaitWithoutAdvancing(done: () -> Boolean): Boolean {
        val until = System.nanoTime() + 5_000_000_000L
        do {
            idle(0)
            if (done()) return true
            Thread.sleep(5)
        } while (System.nanoTime() < until)
        return false
    }

    fun startListening() {
        receive("connected")
        receive("event", """{"type":"session.started","session":{"id":"fixture"}}""")
        receive("microphone", "true")
        assertTrue(await { app.live.state.value.listening })
        settle()
    }

    fun stop() {
        app.live.end()
        settle()
    }

    fun activity(body: String) { receive("activity", body); idle(0) }
    fun providerEvent(body: String) { receive("event", body); idle(0) }
    fun closeReceipt() = providerEvent("""{"type":"session.closed"}""")
    fun observationRecords() = org.robolectric.shadows.ShadowLog.getLogsForTag("HermesVoiceLiveDiag")
        .map { it.msg }.filter { it.startsWith("stage=WATCH_DIRECT_OBSERVATION ") }

    fun active() = app.live.active
    fun ready() = app.live.state.value.ready
    fun catalogueUnavailable() = app.live.state.value.catalogueUnavailable
    fun choicesEmpty() = app.live.state.value.choices.isEmpty()
    fun providerFailure() { receive("event", PROVIDER_FAILURE); assertTrue(await { !app.live.active }) }
    fun failed() = app.live.state.value.endFailed
    fun sessionRequests() = sessionBodies.toList()
    fun requests() = sessionRequests().map { it.getJSONArray("history") }
    fun providerCommands() = packets.filter { it.op == "send" }.map { JSONObject(it.body) }
    fun instructions() = providerCommands().filter { it.optString("type") == "session.instructions.append" }
    fun setupRecords() = org.robolectric.shadows.ShadowLog.getLogsForTag("HermesVoiceLiveDiag")
        .map { it.msg }.filter { it.startsWith("stage=SETUP ") }
    fun failureRecords() = org.robolectric.shadows.ShadowLog.getLogsForTag("HermesVoiceLiveDiag")
        .map { it.msg }.filter { it.startsWith("stage=POST_START_FAILURE ") }
}
