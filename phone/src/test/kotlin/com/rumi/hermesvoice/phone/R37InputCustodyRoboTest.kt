package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.TestAudio
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.net.AcceptedTurnStore
import com.rumi.hermesvoice.core.sessions.OwnedSessionRegistry
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.phone.live.*
import io.mockk.*
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Real app, public Talk/Watch control, composer, legacy orchestrator, accepted journal,
 * socket completion/reconciler and canonical feed. Dashboard, provider and OS observations
 * are synthetic; this does not test physical audio or OS process death. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R37InputCustodyRoboTest : PhoneRoboBase() {
    private class Setup(message: String) : RuntimeException(message)
    private fun fixture(ok: Boolean, why: String) { if (!ok) throw Setup(why) }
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
    private var control = 0
    @Before fun setup() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(node)
        val caps = mockk<CapabilityClient>(); every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        fake.liveRouter = { prompt -> JSONObject().put("ref", Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1])
            .put("action", "route").put("destination", "alpha").put("request", "일을 해 줘").toString() }
    }
    @After fun cleanup() {
        releases.forEach { it.countDown() }; fake.refuseGatewayUpgrades = false
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        app.live.end(); app.mainScope.cancel(); baseTearDown()
    }
    private fun ready(watch: Boolean = false): Media {
        if (watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "r37-control-${++control}").put("op", "start").put("direct", true).toString().toByteArray())
        else app.live.toggle()
        fixture(await(12_000) { app.live.state.value.ready }, "public call not ready")
        return media.last()
    }
    private fun hangup(watch: Boolean = false) {
        if (watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "r37-control-$control").put("op", "end").put("hangup", true).toString().toByteArray())
        else app.live.toggle()
        fixture(await { !app.live.active }, "public Hangup did not end media")
    }
    private fun total(words: String) = media.sumOf { it.told(words) }
    private fun feed(a: String) { app.live.onSessionMessages(app.bodyScope()!!, runBlocking { app.wiring().core.sessions.reconciliationHistory(a, 30) }); settle() }
    private fun registryStore(): KeyValueStore = OwnedSessionRegistry::class.java.getDeclaredField("store").also { it.isAccessible = true }
        .get(app.wiring().core.sessions.registry) as KeyValueStore
    private fun seed(a: String, watch: Boolean): Media {
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("r37-seed").let { (k, p) -> k to p.put("message_uid", "seed-uid")
            .put("persisted_turn", JSONObject().put("complete", true).put("final_assistant_row_id", fake.rows.getValue(a).messages.size + 1)) }) }
        val m = ready(watch); m.request("seed")
        fixture(await(12_000) { total("r37-seed") == 1 && !app.live.state.value.working }, "positive seed not delivered")
        return m
    }
    private fun knownUid(hungup: Boolean, unreadable: Boolean, reconcile: Boolean = false) {
        val a = conversation("alpha")
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("r37-known-answer").let { (k, p) -> k to p.put("message_uid", "real-U") }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        val m = ready(); m.request("known-uid")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && m.told("Hermes accepted") == 1 }, "UID-only work not accepted")
        val journal = AcceptedTurnStore(registryStore())
        fixture(await { journal.pending().isNotEmpty() }, "actual accepted journal empty")
        if (hungup) hangup()
        if (reconcile) {
            fake.refuseGatewayUpgrades = true; fake.dropGateway()
            fixture(await(20_000) { total("sent, but") > 0 && app.live.state.value.ready }, "actual accepted reader did not detach")
            // Bind the real reopened consumer BEFORE making history unreadable. A failed
            // hydration is not an eligible late-row consumer and cannot be our RED oracle.
            app.live.bindSession(a)
            fixture(await(12_000) { app.live.state.value.boundSessionId == a }, "reconciler continuation did not bind before history fault")
        }
        val reads = AtomicInteger()
        if (unreadable) {
            fake.messagesHook = { s, _, _ -> if (s == a) { reads.incrementAndGet(); 503 } else 0 }
            fake.reconciliationMessagesHook = fake.messagesHook
            fake.finishHeldTurn(a, finalUid = "real-U", finalTimestamp = 1_800_000_000.0)
        } else {
            val before = fake.rows.getValue(a).messages.size
            fake.finishHeldTurnWithoutCommit(a)
            fixture(fake.rows.getValue(a).messages.size == before, "completion invented a row")
        }
        if (reconcile) { fake.refuseGatewayUpgrades = false; app.wiring().core.reconcileAccepted() }
        fixture(await(20_000) { total("r37-known-answer") == 1 }, "first UID completion was not delivered")
        if (unreadable) fixture(reads.get() > 0, "history failure injection never reached")
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        if (!unreadable) fake.injectFinalRow(a, "r37-known-answer", 1_800_000_000.0, "real-U")
        feed(a)
        // A distinct barrier proves a live downstream consumer actually progressed past U.
        fake.injectFinalRow(a, "r37-barrier", 1_800_000_001.0, "barrier-U")
        feed(a)
        fixture(await(15_000) { total("r37-barrier") == 1 }, "later canonical barrier not delivered")
        assertEquals("same real UID cannot be replayed after delayed row visibility", 1, total("r37-known-answer"))
        // Different identity with identical words remains a genuine independent reply.
        fake.injectFinalRow(a, "r37-known-answer", 1_800_000_002.0, "real-U2"); feed(a)
        assertTrue("different UID with equal text must be delivered", await(15_000) { total("r37-known-answer") == 2 })
        feed(a); await(2_500) { false }
        assertEquals(2, total("r37-known-answer")); assertEquals(1, fake.rawPrompts.size)
        assertTrue(runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.any { it.messageUid == "real-U" })
    }
    @Test fun uid_missingRowOwnCompletion() = knownUid(false, false)
    @Test fun uid_unreadableRowOwnCompletion() = knownUid(false, true)
    @Test fun uid_missingRowAfterHangup() = knownUid(true, false)
    @Test fun uid_unreadableRowAfterHangup() = knownUid(true, true)
    @Test fun uid_missingRowReconcilerAfterHangup() = knownUid(true, false, true)
    @Test fun uid_unreadableRowReconcilerAfterHangup() = knownUid(true, true, true)

    private fun legacyOrder(hungup: Boolean, typed: Boolean) {
        // The modes are independent: a Phone legacy request and a retained Watch Live return.
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true, liveIdleSeconds = 60))
        val a = conversation("alpha"); val b = conversation("beta"); val model = open(a)
        seed(a, true)
        fixture(app.liveWatch.canReopen("watch-node"), "actual Watch control absent")
        if (hungup) hangup(true)
        val w = app.wiring(); val ns = app.bodyScope()!!; val store = registryStore()
        val entered = CountDownLatch(1); val release = CountDownLatch(1); releases += release
        val delivered = CountDownLatch(1); val once = AtomicBoolean(false)
        val id = "r37-old-legacy-V"
        mockkObject(store)
        every { store.commitString(AcceptedTurnStore.KEY, any()) } answers {
            val rows = JSONArray(secondArg<String>())
            val old = (0 until rows.length()).any { i -> rows.getJSONObject(i).let { it.optString("id") == id && it.optString("kd") == "VOICE" && it.optString("ss") == b && it.optString("ns") == ns } }
            if (old && once.compareAndSet(false, true)) {
                entered.countDown()
                if (!release.await(20, TimeUnit.SECONDS)) throw Setup("legacy commit was not released")
            }
            callOriginal()
        }
        fake.transcript = "old legacy V"; fake.scripts[b] = { emptyList() }
        val request = VoiceTurnRequest(id, VoiceOrigin.PHONE, TestAudio.speechWav(), "audio/wav", PlaybackSink { _, _ -> },
            listener = object : VoiceTurnListener { override fun onDelivered(route: AssembledRoute) { delivered.countDown() } }, routing = TurnRouting.Direct(b))
        val work = app.appScope.async { w.core.orchestrator.run(request) }
        try {
            fixture(await(12_000) { entered.count == 0L }, "real post-submit voice journal not held")
            fixture(delivered.count == 1L && request.namespace == ns && fake.rawPrompts.count { it.first == b } == 1, "legacy ordering setup invalid")
            if (typed) {
                fake.scripts[a] = { emptyList() }
                model.setDraft("newer actual typed T"); model.send()
                fixture(await(12_000) { model.state.value.pendingSends.any { it.send.text == "newer actual typed T" && it.delivered } && app.replyInput.state().let { it.text && !it.pending } }, "newer real typed admission missing")
            }
            val revision = app.replyInput.state().textRevision
            release.countDown()
            fixture(await(12_000) { delivered.count == 0L }, "old real onDelivered callback did not finish")
            fixture(app.existingWiring() === w && app.bodyScope() == ns, "graph/account changed during test")
            val connections = media.size
            // This NEW row arrives after the old callback, not an already suppressed row.
            fake.injectFinalRow(a, "r37-after-old-callback", 1_800_000_000.0, "after-old-V"); feed(a)
            if (typed) {
                await(3_000) { false }
                assertTrue("old V callback cannot overwrite newer actual admitted TEXT", app.replyInput.state().text)
                assertFalse(app.replyInput.state().playable)
                assertEquals(revision, app.replyInput.state().textRevision)
                assertEquals("no initial/late automatic append", 0, total("r37-after-old-callback"))
                assertEquals("no automatic media wake", connections, media.size)
                if (hungup) { assertFalse(app.live.active); assertFalse(app.phoneMic.occupied) }
            } else assertTrue("positive legacy admission still permits a fresh eligible Watch return", await(15_000) { total("r37-after-old-callback") == 1 })
            assertTrue(runBlocking { w.core.sessions.history(a, 30) }.messages.any { it.text == "r37-after-old-callback" })
            assertEquals(1, fake.rawPrompts.count { it.first == b })
        } finally { release.countDown(); work.cancel(); runBlocking { withTimeoutOrNull(5_000) { work.join() } } }
    }
    @Test fun legacy_actualAdmissionOrderOnActiveWatch() = legacyOrder(false, true)
    @Test fun legacy_actualAdmissionOrderAfterWatchHangup() = legacyOrder(true, true)
    @Test fun control_legacyPositiveVoiceStillPermitsWatchReturn() = legacyOrder(false, false)
}
