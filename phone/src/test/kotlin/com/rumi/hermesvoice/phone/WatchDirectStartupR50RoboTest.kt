package com.rumi.hermesvoice.phone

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
        assertEquals(1, Regex("answer the last user message aloud immediately").findAll(prompt).count())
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
                    .setBody("""{"ok":true,"session":{"id":"fixture","model":"gpt-live"},"transport":{"type":"webrtc","sdp":"v=0"}}""")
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
            WatchLiveWire.parse(thirdArg<ByteArray>())?.let { packets += it }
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
