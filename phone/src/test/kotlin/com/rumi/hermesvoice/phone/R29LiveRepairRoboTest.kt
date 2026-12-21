package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Actual app/controller/repository/socket/reconciler entrypoints. External OS, Data Layer,
 * routing model and provider media are synthetic. A fresh Application shares only the durable
 * Android context/preferences, never the previous Application graph or scopes. No device proof. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R29LiveRepairRoboTest : PhoneRoboBase() {
    private class Setup(message: String) : RuntimeException(message)
    private fun fixture(ok: Boolean, message: String) { if (!ok) throw Setup(message) }
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var offset = 0L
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
            event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "words-${serial++}")
                .put("delta", "alpha 에 일을 부탁해 $id").put("start_ms", offset).put("end_ms", offset + 100).toString())
            offset += 100
            event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", offset + 1)
                .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        }
        fun told(words: String): Int = synchronized(sends) {
            sends.map { JSONObject(it) }.count { it.optString("type") == "session.commentary.append" && it.optString("content").contains(words) }
        }
    }
    private val media = ArrayList<Media>()
    private val releases = ArrayList<CountDownLatch>()
    private var oldApp: PhoneApp? = null
    private var service: PhoneLiveVoiceService? = null
    private fun wire(a: PhoneApp) {
        a.live.transportFactory = { Media().also { media += it } }
        a.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        a.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        a.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        a.live.admission = { a.live.admitted(it) }
    }
    @Before fun setUp() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        wire(app)
        fake.liveRouter = { prompt ->
            val ref = Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1]
            JSONObject().put("ref", ref).put("action", "route").put("destination", "alpha").put("request", "일을 해 줘").toString()
        }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val info = mockk<CapabilityInfo>(); every { info.nodes } returns setOf(node)
        val caps = mockk<CapabilityClient>(); every { caps.getCapability(any(), any()) } returns Tasks.forResult(info)
        every { Wearable.getCapabilityClient(any<Context>()) } returns caps
        val messages = mockk<MessageClient>(); every { messages.sendMessage(any(), any(), any()) } returns Tasks.forResult(1)
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() {
        releases.forEach { it.countDown() }
        fake.beforeResumeReply = null
        fake.beforeEventsReply = null
        fake.refuseGatewayUpgrades = false
        runCatching { app.live.end() }; service?.finish(); PhoneLiveVoiceService.running?.finish()
        app.mainScope.cancel(); oldApp?.mainScope?.cancel(); oldApp?.appScope?.cancel()
        baseTearDown()
    }
    private fun ready(watch: Boolean = false): Media {
        if (watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-1").put("op", "start").toString().toByteArray())
        else app.live.toggle()
        fixture(await(12_000) { app.live.state.value.ready }, "eligible call did not become ready")
        return media.last()
    }
    private fun total(words: String) = media.sumOf { it.told(words) }
    private fun barrier(): Pair<CountDownLatch, CountDownLatch> = (CountDownLatch(1) to CountDownLatch(1)).also { releases += it.second }
    private fun hold(entered: CountDownLatch, release: CountDownLatch) {
        entered.countDown()
        if (!release.await(12, TimeUnit.SECONDS)) throw Setup("test failed to release its public IO barrier")
    }
    /** The actual GET limit=1 issued by execute, not a helper or the earlier hydration/routing wait. */
    private fun cursorRace(revoke: String?, watch: Boolean = false) {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("eligible-answer")) }
        val m = ready(watch)
        val (entered, release) = barrier()
        val delegate = fake.server.dispatcher
        val returned = AtomicBoolean(false)
        fake.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val u = request.requestUrl!!
                if (u.encodedPath == "/api/sessions/$alpha/messages" && u.queryParameter("limit") == "1") {
                    hold(entered, release)
                    return delegate.dispatch(request).also { returned.set(true) }
                }
                return delegate.dispatch(request)
            }
        }
        m.request("cursor")
        fixture(await(12_000) { entered.count == 0L }, "execute did not reach the real cursor await")
        fixture(fake.rawPrompts.isEmpty(), "request was sent before the cursor barrier")
        when (revoke) {
            "off" -> PhoneViewModel(app).setLiveMode(if (watch) VoiceOrigin.WATCH else VoiceOrigin.PHONE, false)
            "off-on" -> { PhoneViewModel(app).setLiveMode(VoiceOrigin.PHONE, false); PhoneViewModel(app).setLiveMode(VoiceOrigin.PHONE, true) }
            "privacy" -> PhoneViewModel(app).setUseHeadset(!app.settings.useHeadset)
            "account" -> PhoneViewModel(app).signOut()
            "watch" -> { app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-1").put("op", "end").toString().toByteArray()); fixture(await { !app.live.active }, "Watch Stop not delivered") }
            "hangup" -> app.live.toggle()
            "cancel" -> app.appScope.cancel()
        }
        release.countDown()
        fixture(await { returned.get() }, "cursor response did not leave the barrier")
        if (revoke == null || revoke == "hangup") {
            assertTrue("eligible request submits once", await(12_000) { fake.rawPrompts.size == 1 })
            settle(); assertEquals(1, fake.rawPrompts.size)
        } else {
            // Pump long enough for both the old send path and the post-read Main hop to finish.
            await(3_000) { false }
            assertEquals("revoked before submit: $revoke", 0, fake.rawPrompts.size)
            if (revoke == "cancel") assertTrue(app.appScope.coroutineContext[Job]!!.isCancelled)
        }
    }
    @Test fun G_cursorEligibleSubmitsOnce() = cursorRace(null)
    @Test fun G_cursorHangupKeepsDelegatedAuthority() = cursorRace("hangup")
    @Test fun H_cursorLiveOffPreventsSubmit() = cursorRace("off")
    @Test fun H_cursorOffOnDoesNotResurrectAuthority() = cursorRace("off-on")
    @Test fun H_cursorPrivacyPreventsSubmit() = cursorRace("privacy")
    @Test fun H_cursorAccountChangePreventsSubmit() = cursorRace("account")
    @Test fun H_cursorWatchStopPreventsSubmit() = cursorRace("watch", true)
    @Test fun H_cursorWatchLiveOffPreventsSubmit() = cursorRace("off", true)
    @Test fun G_cursorCancellationIsNotConsumed() = cursorRace("cancel")

    /** A later public session.resume awaits AFTER the cursor read, inside the real submit stack. */
    private fun resumeRace(revoke: Boolean) {
        val alpha = conversation("alpha"); val m = ready()
        val (entered, release) = barrier()
        fake.beforeResumeReply = { j -> if (j.optString("stored_session_id") == alpha) hold(entered, release) }
        m.request("resume")
        fixture(await(12_000) { entered.count == 0L }, "submit did not reach session.resume")
        fixture(fake.rawPrompts.isEmpty(), "already submitted at resume barrier")
        if (revoke) PhoneViewModel(app).setLiveMode(VoiceOrigin.PHONE, false)
        release.countDown()
        if (revoke) { await(3_000) { false }; assertEquals("late admission must recheck authority", 0, fake.rawPrompts.size) }
        else assertTrue(await(12_000) { fake.rawPrompts.size == 1 })
    }
    @Test fun G_resumeEligibleSubmitsOnce() = resumeRace(false)
    @Test fun H_resumeLiveOffPreventsSubmit() = resumeRace(true)

    private fun ordinalRace(revoke: Boolean) {
        val alpha = conversation("alpha"); val m = ready()
        val (entered, release) = barrier()
        fake.beforeEventsReply = { runtime -> if (runtime == "rt-$alpha") hold(entered, release) }
        m.request("ordinal")
        fixture(await(12_000) { entered.count == 0L }, "submit did not reach its replay/ordinal await")
        fixture(fake.rawPrompts.isEmpty(), "already submitted at ordinal barrier")
        if (revoke) PhoneViewModel(app).setLiveMode(VoiceOrigin.PHONE, false)
        release.countDown()
        if (revoke) { await(3_000) { false }; assertEquals(0, fake.rawPrompts.size) }
        else assertTrue(await(12_000) { fake.rawPrompts.size == 1 })
    }
    @Test fun G_ordinalEligibleSubmitsOnce() = ordinalRace(false)
    @Test fun H_ordinalLiveOffPreventsSubmit() = ordinalRace(true)

    /** Feed commits and ACKs this exact message BEFORE its identified completion is emitted.
     * UID-less control supplies the actual committed row address, not equal-text inference.
     * The fixture emits the real held turn's event WITHOUT committing a second row. */
    private fun feedFirst(hangup: Boolean, uid: Boolean, reconciler: Boolean = false, cursorUnavailable: Boolean = false, laterRows: Int = 0, cold: Boolean = false) {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("one-answer").let { (kind, payload) ->
            kind to payload.apply {
                if (uid) put("message_uid", "same-message")
            }
        }) }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready()
        if (cursorUnavailable) {
            val delegate = fake.server.dispatcher
            fake.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val u = request.requestUrl!!
                    return if (u.encodedPath == "/api/sessions/$alpha/messages" && u.queryParameter("limit") == "1") MockResponse().setResponseCode(503)
                    else delegate.dispatch(request)
                }
            }
        }
        m.request("feed-first")
        fixture(await(12_000) { fake.heldTurns.containsKey(alpha) && m.told("Hermes accepted") == 1 }, "held send not accepted")
        if (hangup) app.live.toggle()
        val acceptedStore = com.rumi.hermesvoice.core.net.AcceptedTurnStore(
            com.rumi.hermesvoice.core.sessions.OwnedSessionRegistry::class.java.getDeclaredField("store").apply { isAccessible = true }
                .get(app.wiring().core.sessions.registry) as com.rumi.hermesvoice.core.KeyValueStore)
        if (reconciler) {
            fixture(await { acceptedStore.pending().isNotEmpty() }, "actual registry accepted-turn journal was not populated")
            fake.refuseGatewayUpgrades = true; fake.dropGateway()
            fixture(await(20_000) { total("sent, but") > 0 && app.live.state.value.ready }, "accepted reader did not detach")
        }
        fake.injectFinalRow(alpha, "one-answer", 1_800_000_000.0, "same-message")
        app.live.onSessionMessages(app.bodyScope()!!, kotlinx.coroutines.runBlocking { app.wiring().core.sessions.reconciliationHistory(alpha, 30) })
        fixture(await(15_000) { total("one-answer") == 1 && app.live.state.value.ready }, "canonical row not delivered and ACKed")
        settle()
        val saved = JSONObject(app.localStore.getString("live_returns_v1")!!).getJSONArray("leases")
        val canonicalRow = fake.rows.getValue(alpha).messages.last().getLong("id")
        fixture((0 until saved.length()).any { i -> saved.getJSONObject(i).optJSONArray("told")?.let { a -> (0 until a.length()).any { a.getLong(it) == canonicalRow } } == true }, "canonical ACK not recorded")
        repeat(laterRows) { fake.injectFinalRow(alpha, "later-$it", 1_800_000_001.0 + it, "later-message-$it") }
        if (laterRows > 0) {
            fixture(kotlinx.coroutines.runBlocking { app.wiring().core.sessions.reconciliationHistory(alpha, 30) }.messages.none { it.rowId == canonicalRow }, "canonical row is still in the newest page")
        }
        if (cold) {
            fixture(await { acceptedStore.pending().isNotEmpty() }, "accepted journal must survive process replacement")
            restartPendingResident(alpha)
        }
        val rowCount = fake.rows.getValue(alpha).messages.size
        if (!uid) {
            // Script events are constructed at submit, BEFORE this canonical row existed.
            // Attach its actual address at the wire-emission boundary, not the then-last user row.
            val payload = fake.heldTurns.getValue(alpha).events.single { it.first == "message.complete" }.second!!
            payload.put("persisted_turn", JSONObject().put("final_assistant_row_id", canonicalRow)
                .put("row_ids", JSONArray().put(canonicalRow)).put("complete", false))
        }
        fake.finishHeldTurnWithoutCommit(alpha)
        fixture(fake.rows.getValue(alpha).messages.size == rowCount, "wire fixture committed an extra row")
        if (reconciler || cold) {
            fake.refuseGatewayUpgrades = false
            fixture(await(15_000) { app.wiring().core.reconcileAccepted(); acceptedStore.pending().isEmpty() }, "real reconciler did not settle the accepted turn")
        }
        fixture(await(12_000) { !app.live.state.value.working }, "rowless completion did not finish")
        await(3_000) { false }
        assertEquals("canonical ACK then its rowless completion is one reply", 1, total("one-answer"))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun M_feedAckBeforeRowlessOnCall() = feedFirst(false, true)
    @Test fun M_feedAckBeforeRowlessAfterHangup() = feedFirst(true, true)
    @Test fun M_feedAckBeforeUidlessRowAddressedCompletion() = feedFirst(false, false)
    @Test fun M_feedAckBeforeRowlessReconciler() = feedFirst(true, true, true)
    @Test fun M_uidCanonicalAckEvenWithoutWatermark() = feedFirst(false, true, cursorUnavailable = true)
    @Test fun M_uidAckOutsideNewestPageOnCall() = feedFirst(false, true, laterRows = 35)
    @Test fun M_uidAckOutsideNewestPageAfterHangup() = feedFirst(true, true, laterRows = 35)
    @Test fun M_uidAckOutsideNewestPageAfterColdRestart() = feedFirst(true, true, laterRows = 35, cold = true)

    /** The completed canonical delivery and still-pending accepted turn belong to a new Application. */
    private fun restartPendingResident(session: String) {
        val saved = app.localStore.getString("live_returns_v1") ?: throw Setup("pending return was not persisted")
        val before = app
        before.existingWiring()?.connector?.close(); before.appScope.cancel(); before.mainScope.cancel()
        PhoneLiveVoiceService.running?.finish(); oldApp = before
        fake.rpcLog.clear()
        val fresh = PhoneApp()
        val context = object : ContextWrapper(before.baseContext) { override fun getApplicationContext(): Context = fresh }
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(fresh, context)
        app = fresh; fresh.localStore.putString("live_returns_v1", saved)
        fixture(fresh.existingWiring() == null && !fresh.activityVisible, "pending restart reused the old graph")
        wire(fresh); fresh.onCreate()
        val sc = Robolectric.buildService(PhoneLiveVoiceService::class.java); val s = sc.get()
        ReflectionHelpers.setField(s, "mApplication", fresh); ReflectionHelpers.setField(s, "mBase", fresh)
        sc.create(); service = s; s.onStartCommand(null, 0, 1)
        fixture(s.resident && !s.microphoneHeld, "pending restart was not admitted output-only")
        fixture(await(15_000) { fresh.existingWiring() != null && fake.rpcLog.any {
            it.optString("method") == "session.events.since" && it.optJSONObject("params")?.optString("session_id") == "rt-$session"
        } }, "new Application did not attach the real accepted-turn replay")
        assertFalse(fresh.activityVisible); assertFalse(fresh.phoneMic.occupied)
    }

    /** Equal text in a different real message must not consume the held completion. */
    @Test fun G_foreignEqualUidDoesNotConsumeRowlessCompletion() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("equal-answer").let { (kind, payload) -> kind to payload.put("message_uid", "own-message") }) }
        fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready(); m.request("foreign-equal")
        fixture(await(12_000) { fake.heldTurns.containsKey(alpha) && m.told("Hermes accepted") == 1 }, "held send not accepted")
        fake.injectFinalRow(alpha, "equal-answer", 1_800_000_000.0, "foreign-message")
        app.live.onSessionMessages(app.bodyScope()!!, kotlinx.coroutines.runBlocking { app.wiring().core.sessions.reconciliationHistory(alpha, 30) })
        fixture(await(12_000) { total("equal-answer") == 1 }, "foreign canonical row was not delivered")
        fake.finishHeldTurnWithoutCommit(alpha)
        assertTrue("another message with equal words is still told", await(12_000) { total("equal-answer") == 2 })
        assertEquals(1, fake.rawPrompts.size)
    }

    private fun freshResident(mode: String): String {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("initial")) }
        val m = ready(); m.request("resident-seed")
        fixture(await(12_000) { m.told("initial") == 1 && !app.live.state.value.working }, "seed was not genuinely delegated")
        app.live.toggle(); settle()
        val saved = app.localStore.getString("live_returns_v1") ?: throw Setup("seed return not persisted")
        val before = app
        before.existingWiring()?.connector?.close(); before.appScope.cancel(); before.mainScope.cancel()
        PhoneLiveVoiceService.running?.finish()
        oldApp = before
        fake.restLog.clear()
        val fresh = PhoneApp()
        val context = object : ContextWrapper(before.baseContext) { override fun getApplicationContext(): Context = fresh }
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(fresh, context)
        app = fresh
        fresh.localStore.putString("live_returns_v1", saved)
        when (mode) {
            "off" -> fresh.settings.saveWatchSettings(fresh.settings.watchSettings().copy(phoneLiveEnabled = false, watchLiveEnabled = false))
            "signed-out" -> fresh.tokens.clear()
            "privacy" -> fresh.settings.useHeadset = !fresh.settings.useHeadset
            "no-mic" -> shadowOf(fresh).denyPermissions(Manifest.permission.RECORD_AUDIO)
        }
        fixture(fresh !== before && fresh.existingWiring() == null && !fresh.activityVisible, "fresh Application reused a graph")
        wire(fresh)
        fresh.onCreate()
        val sc = Robolectric.buildService(PhoneLiveVoiceService::class.java)
        val s = sc.get()
        ReflectionHelpers.setField(s, "mApplication", fresh)
        ReflectionHelpers.setField(s, "mBase", fresh)
        fixture(PhoneApp.from(s) === fresh, "service did not bind to fresh Application")
        sc.create(); service = s
        s.onStartCommand(null, 0, 1)
        if (mode == "off" || mode == "signed-out") {
            settle(); assertFalse(s.resident); assertNull(fresh.existingWiring()); return alpha
        }
        fixture(s.resident && !s.microphoneHeld, "eligible non-microphone resident not admitted")
        assertTrue("cold resident bootstraps authenticated graph before any Activity", await(8_000) { fresh.existingWiring() != null })
        assertFalse(fresh.activityVisible); assertFalse(fresh.live.active); assertFalse(fresh.phoneMic.occupied)
        assertEquals("Live ON/restart creates no provider connection", 1, media.size)
        assertTrue("cold return subscription restored", await(8_000) {
            fresh.localStore.getString("live_returns_v1")?.contains(alpha) == true && fake.restLog.any { it.startsWith("RECONCILE ") && it.contains("/$alpha/messages") }
        })
        fake.injectFinalRow(alpha, "cold-reply", 1_800_000_000.0, "cold-message")
        if (mode == "privacy") {
            await(7_000) { false }; assertEquals("privacy blocks media, not by speaker fallback", 1, media.size)
        } else {
            assertTrue("reply arrives without Activity or re-submission", await(15_000) { total("cold-reply") == 1 })
            assertTrue("default OFF late microphone", fresh.live.state.value.listenOnly)
            assertFalse(fresh.phoneMic.occupied)
        }
        assertEquals("no resend after cold restore", 1, fake.rawPrompts.size)
        return alpha
    }
    @Test fun M_trueColdResidentRestoresWithoutActivity() { freshResident("normal") }
    @Test fun G_trueColdLiveOffHasNoGraphOrMedia() { freshResident("off") }
    @Test fun G_trueColdSignedOutHasNoGraphOrMedia() { freshResident("signed-out") }
    @Test fun G_trueColdPrivacyChangeCannotOpenMedia() { freshResident("privacy") }
    @Test fun G_trueColdNoMicStillReceivesOutputOnly() { freshResident("no-mic") }
}
