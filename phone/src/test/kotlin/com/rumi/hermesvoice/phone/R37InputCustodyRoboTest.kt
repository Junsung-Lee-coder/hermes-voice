package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.TestAudio
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.live.LiveDialect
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
import org.robolectric.shadows.ShadowLog

/** Real app, public Talk/Watch control, composer, legacy orchestrator, accepted journal,
 * socket completion/reconciler and canonical feed. Dashboard, provider and OS observations
 * are synthetic; this does not test physical audio or OS process death. */
abstract class R37InputCustodyFixture : PhoneRoboBase() {
    protected class Setup(message: String) : RuntimeException(message)
    protected fun fixture(ok: Boolean, why: String) { if (!ok) throw Setup(why) }
    protected class Media(val device: VoiceOrigin, override val dialect: LiveDialect,
                          private val refuses: (JSONObject) -> Boolean, private val acknowledges: (JSONObject) -> Boolean,
                          private val speaks: (String) -> Boolean) : LiveTransport {
        var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var serial = 0
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            this.event = event
            event("{\"type\":\"session.started\",\"session\":{\"id\":\"synthetic\"}}")
        }
        override fun send(json: String): Boolean {
            val j = JSONObject(json); val type = j.optString("type")
            if (refuses(j)) return false
            sends += json
            if (type.endsWith(".append") && acknowledges(j)) ack(j)
            if (speaks(content(j))) {
                if (dialect == LiveDialect.FRAMELESS && j.optString("channel") == "speakable") {
                    val public = JSONObject().put("type", "session.commentary.append").put("delegation_id", JSONObject.NULL)
                        .put("event_id", j.getString("event_id")).put("content", content(j))
                    speakTestReport(public, event)
                } else speakTestReport(j, event)
            }
            return true
        }
        fun ack(packet: JSONObject) {
            val receipt = JSONObject().put("type", packet.getString("type").removeSuffix(".append") + ".appended")
            if (dialect == LiveDialect.PUBLIC) receipt.put("client_event_id", packet.getString("event_id"))
            event?.invoke(receipt.toString())
        }
        fun output(text: String, id: String) {
            event?.invoke(JSONObject().put("type", "session.output_transcript.delta").put("event_id", id)
                .put("delta", text).put("start_ms", 0).put("end_ms", 1).toString())
        }
        companion object {
            fun content(packet: JSONObject): String = packet.optJSONArray("content")?.optJSONObject(0)?.optString("text")
                ?: packet.optString("content")
            fun commentary(packet: JSONObject): Boolean = packet.optString("type") == "session.commentary.append" ||
                packet.optString("channel") == "speakable"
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
            commentary(it) && content(it).contains(words)
        } }
        fun bodies(words: String): Int = synchronized(sends) { sends.count { it.contains(words) } }
        fun speak(words: String) {
            val packet = synchronized(sends) { sends.map { JSONObject(it) }.single {
                commentary(it) && content(it).contains(words)
            } }
            if (dialect == LiveDialect.FRAMELESS) output(content(packet), "speech-" + packet.getString("event_id"))
            else speakTestReport(packet, event)
        }
    }
    protected class FocusRoute : LiveRoute {
        var focus: ((Boolean) -> Unit)? = null
        override fun open() = true
        override fun valid() = true
        override fun close() {}
        override fun observeFocus(listener: (Boolean) -> Unit) { focus = listener }
    }
    protected val media = ArrayList<Media>()
    protected lateinit var focusRoute: FocusRoute
    protected fun pause(watch: Boolean, paused: Boolean) {
        if (watch) app.live.watchFocusPaused(app.live.callIdentity(), paused)
        else requireNotNull(focusRoute.focus)(!paused)
        settle()
    }
    protected var silentWords: String? = null
    protected var refusePacket: (JSONObject) -> Boolean = { false }
    protected var ackPacket: (JSONObject) -> Boolean = { true }
    protected var mediaDialect = LiveDialect.PUBLIC
    protected fun newMedia(device: VoiceOrigin) = Media(device, mediaDialect, { refusePacket(it) }, { ackPacket(it) }) { text -> silentWords?.let { !text.contains(it) } ?: true }
        .also { media += it }
    protected fun contextAcks(device: VoiceOrigin) = ShadowLog.getLogsForTag("HermesVoiceHandoff").count {
        it.msg == "followup_context device=$device mode=live acked=true"
    }
    protected val releases = ArrayList<CountDownLatch>()
    private var control = 0
    @Before fun setup() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        app.live.transportFactory = { newMedia(VoiceOrigin.PHONE) }
        app.live.watchTransportFactory = { _, _ -> newMedia(VoiceOrigin.WATCH) }
        app.live.routeFactory = { FocusRoute().also { focusRoute = it } }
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
        fake.readFault = null; fake.messagesServedHook = null; fake.sessionDetailHook = null
        app.live.end(); app.mainScope.cancel(); baseTearDown()
    }
    protected fun ready(watch: Boolean = false): Media {
        if (watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "r37-control-${++control}").put("op", "start").put("direct", true).toString().toByteArray())
        else app.live.toggle()
        fixture(await(12_000) { app.live.state.value.ready }, "public call not ready")
        return media.last()
    }
    protected fun hangup(watch: Boolean = false) {
        if (watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "r37-control-$control").put("op", "end").put("hangup", true).toString().toByteArray())
        else app.live.toggle()
        fixture(await { !app.live.active }, "public Hangup did not end media")
    }
    protected fun total(words: String) = media.sumOf { it.told(words) }
    protected fun feed(a: String) { app.live.onSessionMessages(app.bodyScope()!!, runBlocking { app.wiring().core.sessions.reconciliationHistory(a, 30) }); settle() }
    protected fun registryStore(): KeyValueStore = OwnedSessionRegistry::class.java.getDeclaredField("store").also { it.isAccessible = true }
        .get(app.wiring().core.sessions.registry) as KeyValueStore
    protected fun seed(a: String, watch: Boolean): Media {
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("r37-seed").let { (k, p) -> k to p.put("message_uid", "seed-uid")
            .put("persisted_turn", JSONObject().put("complete", true).put("final_assistant_row_id", fake.rows.getValue(a).messages.size + 1)) }) }
        val m = ready(watch); m.request("seed")
        fixture(await(12_000) { total("r37-seed") == 1 && !app.live.state.value.working }, "positive seed not delivered")
        fixture(await { app.live.follow.rowsOwed(LiveDebtKey(app.bodyScope()!!, a, m.device, "watch-node".takeIf { watch })).isEmpty() },
            "seed still has unsettled rows")
        return m
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R37InputCustodyRoboTest : R37InputCustodyFixture() {
    @Test fun acceptedInputCommitFailureRecoversForVoiceAndTyped() {
        val a = conversation("alpha")
        val model = open(a)
        val store = app.localStore
        val failVoice = AtomicBoolean(true)
        val failTyped = AtomicBoolean(false)
        val refused = AtomicInteger()
        mockkObject(store)
        every { store.commitString("session_reply_input_v1", any()) } answers {
            val record = JSONObject(secondArg<String>())
            val positive = record.optLong("follow_until") > 0 &&
                record.getJSONArray("pending").length() == 0
            if (positive && (if (record.getBoolean("text")) failTyped.get() else failVoice.get())) {
                refused.incrementAndGet()
                false
            } else callOriginal()
        }
        val m = ready()
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("accepted-voice")) }
        m.request("storage-voice")
        fixture(await { refused.get() > 0 && !app.replyInput.state().safe }, "voice acceptance did not hit failed commit")
        failVoice.set(false)
        fixture(await { app.replyInput.state().playable && app.replyInput.durableAcceptance() != null }, "voice commit did not recover")
        fixture(await { !app.live.state.value.working }, "voice did not finish")
        fake.injectFinalRow(a, "ordinary-after-recovery", 1_800_000_000.0, "ordinary-recovery")
        feed(a)
        assertTrue(await(12_000) { total("ordinary-after-recovery") == 1 })

        failTyped.set(true)
        val before = refused.get()
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("typed-reply")) }
        model.setDraft("accepted typed storage fault"); model.send()
        fixture(await { refused.get() > before && app.replyInput.state().text && !app.replyInput.state().safe },
            "typed acceptance did not hit failed commit")
        failTyped.set(false)
        fixture(await { app.replyInput.state().safe && app.replyInput.durableAcceptance()?.revision == app.replyInput.state().revision },
            "typed commit did not recover")
        fixture(await { model.state.value.sendsInFlight == 0 }, "typed reply did not finish")
        model.setDraft("ordinary later typed"); model.send()
        assertTrue(await { fake.rawPrompts.any { it.second.contains("ordinary later typed") } })
        unmockkObject(store)
    }

    @Test fun recoveredInputWakesOrdinaryDebtAlreadyWaitingAfterHangup() {
        val a = conversation("alpha")
        val store = app.localStore
        val fail = AtomicBoolean(true)
        mockkObject(store)
        every { store.commitString("session_reply_input_v1", any()) } answers {
            if (fail.get()) false else callOriginal()
        }
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("ordinary parked final")) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        try {
            val m = ready(); m.request("parked")
            fixture(await(12_000) { fake.heldTurns.containsKey(a) && !app.replyInput.state().safe }, "accepted input did not become unsafe")
            hangup(false)
            fake.finishHeldTurn(a, finalUid = "parked-uid", finalTimestamp = 1_800_000_000.0)
            feed(a)
            fixture(await { app.live.follow.rowsOwed(LiveDebtKey(app.bodyScope()!!, a, VoiceOrigin.PHONE, null)).isNotEmpty() }, "ordinary final was not owed")
            await(2_500) { false }
            assertEquals(0, total("ordinary parked final"))
            fail.set(false)
            assertTrue(await(12_000) { total("ordinary parked final") == 1 })
        } finally { unmockkObject(store) }
    }

    @Test fun transcribeAcceptanceWriteFailureRecoversOrdinaryFollow() {
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = false))
        app.laterConsent.enabled = true
        val a = conversation("alpha")
        val store = app.localStore
        val fail = AtomicBoolean(true)
        mockkObject(store)
        every { store.commitString("session_reply_input_v1", any()) } answers {
            if (fail.get()) false else callOriginal()
        }
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("ordinary first answer")) }
        val played = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val request = VoiceTurnRequest("real-transcribe-store-fault", VoiceOrigin.PHONE, TestAudio.speechWav(),
            "audio/wav", PlaybackSink { _, cue -> played += cue.text }, routing = TurnRouting.Direct(a))
        val work = app.appScope.async { app.wiring().core.orchestrator.run(request) }
        fixture(await { !app.replyInput.state().safe && app.replyInput.state().revision > 0 }, "real voice admission did not fail storage")
        fail.set(false)
        fixture(await { app.replyInput.state().playable && app.replyInput.durableAcceptance() != null }, "real voice record did not recover")
        fixture(await { work.isCompleted }, "ordinary voice did not finish")
        fake.pushLaterTurn(a, FakeHermesDashboard.complete("ordinary later voice"))
        assertTrue(await(12_000) { "ordinary later voice" in played })
        unmockkObject(store)
    }

    private fun knownUid(hungup: Boolean, unreadable: Boolean, reconcile: Boolean = false,
                         watch: Boolean = false, moveOwner: Boolean = false, retrySilent: Boolean = false) {
        val a = conversation("alpha")
        fake.scripts[a] = { listOf(FakeHermesDashboard.complete("r37-known-answer").let { (k, p) -> k to p.put("message_uid", "real-U") }) }
        fake.turnBehavior = { if (it == a) "hold" else "start_first" }
        val m = ready(watch); m.request("known-uid")
        fixture(await(12_000) { fake.heldTurns.containsKey(a) && m.told("Hermes accepted") == 1 }, "UID-only work not accepted")
        val journal = AcceptedTurnStore(registryStore())
        fixture(await { journal.pending().isNotEmpty() }, "actual accepted journal empty")
        if (hungup) hangup(watch)
        val destinationWatch = if (moveOwner) !watch else watch
        val destination = if (destinationWatch) VoiceOrigin.WATCH else VoiceOrigin.PHONE
        val destinationNode = "watch-node".takeIf { destinationWatch }
        if (moveOwner) {
            ready(destinationWatch)
            fixture(await { app.outputHandoff.current()?.device == destination }, "new Live output owner not admitted")
            hangup(destinationWatch)
        }
        if (reconcile) {
            fake.refuseGatewayUpgrades = true; fake.dropGateway()
            fixture(await(20_000) { total("sent, but") > 0 && app.live.state.value.ready }, "actual accepted reader did not detach")
            // Bind the real reopened consumer BEFORE making history unreadable. A failed
            // hydration is not an eligible late-row consumer and cannot be our RED oracle.
            app.live.bindSession(a)
            fixture(await(12_000) { app.live.state.value.boundSessionId == a }, "reconciler continuation did not bind before history fault")
        }
        val reads = AtomicInteger()
        val unavailableOnResume = hungup && unreadable && !reconcile
        val uidReceipt = requireNotNull(app.outputHandoff.identity(app.bodyScope(), a, null, "real-U"))
        val priorAcks = contextAcks(destination)
        if (unavailableOnResume) silentWords = "r37-known-answer"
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
        if (unreadable) fixture(await { reads.get() > 0 }, "history failure injection never reached")
        var knownContexts = 1
        if (unavailableOnResume) {
            var resumed = media.last()
            assertTrue("the continuation must offer the saved UID while history is still unavailable", app.live.automaticCall)
            assertEquals(destination, resumed.device)
            assertNull(app.live.state.value.boundSessionId)
            fixture(await { contextAcks(destination) > priorAcks }, "UID context ACK missing")
            assertFalse("the acknowledged UID still needs output", app.outputHandoff.told(uidReceipt))
            fun pendingUid() = app.live.follow.noticesFor(app.bodyScope(), destination, destinationNode, app.live.callIdentity(), true)
                .single { app.live.follow.noticeIdentity(it.seq) == uidReceipt }
            val owed = pendingUid()
            assertEquals("the pending UID still belongs to its original conversation", a, app.live.follow.noticeSession(owed.seq))
            if (retrySilent) {
                val acks = contextAcks(destination)
                val logs = ShadowLog.getLogsForTag("HermesVoiceHandoff").size
                app.live.end(kind = "hangup", confirmed = true)
                fixture(await(20_000) { media.last() !== resumed && total("r37-known-answer") == 2 && contextAcks(destination) > acks },
                    "silent unreadable result did not retry")
                assertNull(app.live.state.value.boundSessionId)
                assertEquals("retry retains the same notice identity", owed.seq, pendingUid().seq)
                assertFalse(app.outputHandoff.told(uidReceipt))
                assertFalse("a ready but silent connection does not count as a refused reopen", ShadowLog.getLogsForTag("HermesVoiceHandoff").drop(logs).any {
                    it.msg == "followup_result device=$destination mode=text played=false reason=reopen"
                })
                resumed = media.last()
                knownContexts++
            }
            resumed.speak("r37-known-answer")
            silentWords = null
        }
        assertTrue("first UID completion must settle on observed output", await {
            app.outputHandoff.told(uidReceipt, app.outputHandoff.outputDevice(destination, destinationNode))
        })
        fake.messagesHook = null; fake.reconciliationMessagesHook = null
        if (unavailableOnResume) {
            fixture(await(12_000) { app.live.state.value.boundSessionId == a }, "the original conversation did not bind after history recovered")
        }
        if (!unreadable) fake.injectFinalRow(a, "r37-known-answer", 1_800_000_000.0, "real-U")
        feed(a)
        // A distinct barrier proves a live downstream consumer actually progressed past U.
        fake.injectFinalRow(a, "r37-barrier", 1_800_000_001.0, "barrier-U")
        feed(a)
        fixture(await(15_000) { total("r37-barrier") == 1 }, "later canonical barrier not delivered")
        assertTrue(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), a, null, "barrier-U")) })
        assertEquals("same real UID cannot be replayed after delayed row visibility", knownContexts, total("r37-known-answer"))
        // Different identity with identical words remains a genuine independent reply.
        fake.injectFinalRow(a, "r37-known-answer", 1_800_000_002.0, "real-U2"); feed(a)
        assertTrue("different UID with equal text must be delivered", await(15_000) { total("r37-known-answer") == knownContexts + 1 })
        assertTrue(await { app.outputHandoff.told(app.outputHandoff.identity(app.bodyScope(), a, null, "real-U2")) })
        feed(a); await(2_500) { false }
        assertEquals(knownContexts + 1, total("r37-known-answer")); assertEquals(1, fake.rawPrompts.size)
        assertTrue(runBlocking { app.wiring().core.sessions.history(a, 30) }.messages.any { it.messageUid == "real-U" })
    }
    @Test fun uid_missingRowOwnCompletion() = knownUid(false, false)
    @Test fun uid_unreadableRowOwnCompletion() = knownUid(false, true)
    @Test fun uid_missingRowAfterHangup() = knownUid(true, false)
    @Test fun uid_unreadableRowAfterHangup() = knownUid(true, true)
    @Test fun uid_missingRowReconcilerAfterHangup() = knownUid(true, false, true)
    @Test fun uid_unreadableRowReconcilerAfterHangup() = knownUid(true, true, true)
    @Test fun uid_unreadablePhoneRowReturnsToLatestWatchBeforeBinding() = knownUid(true, true, moveOwner = true)
    @Test fun uid_unreadableWatchRowReturnsToLatestPhoneBeforeBinding() = knownUid(true, true, watch = true, moveOwner = true)
    @Test fun uid_unreadableSilentReturnRetriesTheSameNotice() = knownUid(true, true, retrySilent = true)

    private fun legacyOrder(hungup: Boolean, typed: Boolean, enablePhoneLiveAfterAck: Boolean = false) {
        // The modes are independent: a Phone legacy request and a retained Watch Live return.
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = false, watchLiveEnabled = true, liveIdleSeconds = 60))
        val a = conversation("alpha"); val b = conversation("beta"); val model = open(a)
        val watchCall = seed(a, true)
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
                val typedId = app.textSends.ids.get()
                fixture(await(12_000) { acceptedTypedSend(model, typedId, "newer actual typed T") && app.replyInput.state().let { it.text && !it.pending } }, "newer real typed admission missing")
            }
            val revision = app.replyInput.state().textRevision
            release.countDown()
            fixture(await(12_000) { delivered.count == 0L }, "old real onDelivered callback did not finish")
            fixture(app.existingWiring() === w && app.bodyScope() == ns, "graph/account changed during test")
            val connections = media.size
            val priorAcks = contextAcks(VoiceOrigin.WATCH)
            if (!typed) silentWords = "r37-after-old-callback"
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
            } else {
                assertTrue("positive legacy admission still permits a fresh eligible Watch return", await(15_000) { total("r37-after-old-callback") == 1 })
                assertEquals(VoiceOrigin.PHONE, app.outputHandoff.current()?.device)
                assertSame(watchCall, media.last())
                assertEquals(connections, media.size)
                fixture(await { contextAcks(VoiceOrigin.WATCH) > priorAcks }, "fresh Watch context ACK missing")
                val row = runBlocking { w.core.sessions.history(a, 30) }.messages.single { it.messageUid == "after-old-V" }
                val identity = requireNotNull(app.outputHandoff.identity(ns, a, row.rowId, row.messageUid))
                assertFalse("ACK alone may not settle the fresh Watch report", app.outputHandoff.told(identity))
                if (enablePhoneLiveAfterAck) {
                    app.settings.saveWatchSettings(app.settings.watchSettings().copy(phoneLiveEnabled = true))
                    app.live.settingsChanged()
                    assertTrue("the silent item follows the latest owner's changed Live setting", await(15_000) {
                        media.size == connections + 1 && media.last().device == VoiceOrigin.PHONE &&
                            app.live.automaticCall && app.live.state.value.boundSessionId == a && total("r37-after-old-callback") == 2
                    })
                    watchCall.speak("r37-after-old-callback"); settle()
                    assertFalse("stale Watch output cannot settle the transferred report", app.outputHandoff.told(identity))
                    media.last().speak("r37-after-old-callback")
                    assertTrue(await { app.outputHandoff.told(identity, OutputOwner(VoiceOrigin.PHONE)) })
                    assertEquals(2, total("r37-after-old-callback"))
                } else {
                    watchCall.speak("r37-after-old-callback")
                    assertTrue(await { app.outputHandoff.told(identity, app.outputHandoff.outputDevice(VoiceOrigin.WATCH, "watch-node")) })
                    assertEquals(1, total("r37-after-old-callback"))
                }
                silentWords = null
                fake.injectFinalRow(a, "r37-mixed-mode-barrier", 1_800_000_001.0, "mixed-mode-barrier")
                feed(a)
                val barrier = app.outputHandoff.identity(ns, a, null, "mixed-mode-barrier")
                fixture(await(15_000) { total("r37-mixed-mode-barrier") == 1 && app.outputHandoff.told(barrier) },
                    "mixed-mode follow did not progress to the downstream barrier")
                assertEquals(if (enablePhoneLiveAfterAck) 2 else 1, total("r37-after-old-callback"))
            }
            assertTrue(runBlocking { w.core.sessions.history(a, 30) }.messages.any { it.text == "r37-after-old-callback" })
            assertEquals(1, fake.rawPrompts.count { it.first == b })
        } finally { release.countDown(); work.cancel(); runBlocking { withTimeoutOrNull(5_000) { work.join() } } }
    }
    @Test fun legacy_actualAdmissionOrderOnActiveWatch() = legacyOrder(false, true)
    @Test fun legacy_actualAdmissionOrderAfterWatchHangup() = legacyOrder(true, true)
    @Test fun control_legacyPositiveVoiceStillPermitsWatchReturn() = legacyOrder(false, false)
    @Test fun legacyFreshWatchReportMovesToPhoneWhenLatestOwnerEnablesLiveBeforeOutput() = legacyOrder(false, false, true)
}
