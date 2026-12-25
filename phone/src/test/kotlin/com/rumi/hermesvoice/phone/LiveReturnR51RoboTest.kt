package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.mockk.every
import io.mockk.mockk
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.FakeDevices
import com.rumi.hermesvoice.core.Gear
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.live.WatchLiveWire
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceController
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import java.util.Collections
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The app plays what an authorised session replies. Real controller, follow, repository, gateway reader, history projection, resident service and settings callers over a socket to the dashboard double. Simulated: the
 * producer's rows and events, the provider peer, the routing agent, OS admission and the Data Layer. Nothing here shows a microphone, a provider, Android background life or audibility on a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveReturnR51RoboTest : PhoneRoboBase() {
    private class Media(private val startOnConnect: Boolean = true) : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        @Volatile var closed = false
        @Volatile var muted = false
        var mic: ((Boolean) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            this.event = event; mic?.invoke(true)
            if (startOnConnect) emitStarted()
        }
        fun emitStarted() = checkNotNull(event).invoke("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}")
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) { this.muted = muted }
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() { closed = true }
        fun user(text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun comments() = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }
        fun told(words: String) = comments().count { it.getString("content").contains(words) }
    }
    private val media = ArrayList<Media>()
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private val decisions = ArrayDeque<(String) -> String>()
    private val watchPackets: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
    private var now = 1000L
    private var uid = 0
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun route(alias: String, request: String): (String) -> String = { r -> JSONObject().put("ref", r).put("action", "route").put("destination", alias).put("request", request).toString() }
    private fun decide(vararg next: (String) -> String) = synchronized(decisions) { decisions.addAll(next) }
    private fun wire(c: PhoneLiveVoiceController) {
        c.monotonicMs = { now }
        c.transportFactory = { Media().also { media += it } }
        c.watchTransportFactory = { _, _ -> Media().also { media += it } }
        c.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        c.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        c.admission = { c.admitted(it) }
    }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        wire(app.live)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 10))
        fake.liveRouter = { prompt -> (synchronized(decisions) { decisions.removeFirstOrNull() } ?: error("no scripted decision"))(ref(prompt)) }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
        val messages = mockk<MessageClient>()
        every { messages.sendMessage(any(), any(), any()) } answers { watchPackets += thirdArg<ByteArray>(); Tasks.forResult(1) }
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() { fake.refuseGatewayUpgrades = false; fake.turnBehavior = { "start_first" }; app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); baseTearDown() }
    private var controls = 0
    private fun ready(origin: VoiceOrigin = phone): Media {
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-${++controls}").put("op", "start").put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the call is up", await { app.live.state.value.ready })
        return media.last()
    }
    private fun hangUp(origin: VoiceOrigin = phone) {
        val call = app.live.callIdentity()
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "end").put("hangup", true).put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the media call ended", await { !app.live.active || app.live.callIdentity() != call }) // something still owed may reopen at once, on a new call
    }
    /** The session's first answer, with the row its completion names. */
    private fun firstAnswer(id: String, text: String) {
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete(text).let { (kind, payload) -> kind to payload.put("message_uid", "first-${++uid}").put("persisted_turn", JSONObject().put("final_assistant_row_id", fake.rows.getValue(id).messages.size + 1).put("complete", true)) }) }
    }
    /** An assistant reply in that session: a real final row, then its completion event on the session's socket. Who or what it answers is nobody's to say. */
    private fun reply(id: String, text: String) {
        fake.pushLaterTurn(id, "message.complete" to FakeHermesDashboard.complete(text).second.put("message_uid", "reply-${++uid}"))
    }
    private fun delegated(alias: String = "alpha", origin: VoiceOrigin = phone, answer: String = "위임했습니다"): Pair<String, Media> {
        val id = conversation(alias); firstAnswer(id, answer)
        val m = ready(origin)
        decide(route(alias, "회의록을 요약해 줘"))
        m.user("$alias 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue("the first answer was told", said(m, answer))
        assertTrue(await { !app.live.state.value.working })
        return id to m
    }
    private fun woken(count: Int = 2) = assertTrue("Live was reopened: ${media.size} connections", await(12_000) { media.size == count && app.live.state.value.ready })
    private fun said(m: Media, words: String) = await(12_000) { m.told(words) > 0 }
    private fun polled() { await(5_000) { false } }
    private fun lateMic(on: Boolean) {
        val model = PhoneViewModel(app)
        model.updateWatch(WatchSettings.parse(JSONObject(app.settings.watchSettings().toJson()).put("late_reply_live_mic", on).toString())!!)
        settle()
    }

    // The feed.
    private fun laterReply(origin: VoiceOrigin) {
        val (alpha, _) = delegated(origin = origin)
        hangUp(origin); polled()
        assertEquals("the first answer owes no reopening", 1, media.size)
        reply(alpha, "다음-답")
        woken()
        assertEquals("the device that delegated", origin, app.live.state.value.origin)
        assertTrue("that session's reply", said(media.last(), "다음-답"))
        assertTrue("no old provider delegation id", media.last().comments().all { it.isNull("delegation_id") })
        assertEquals("the first answer is not repeated", 0, media.last().told("위임했습니다"))
        assertEquals("sent once", 1, fake.rawPrompts.size); assertEquals(0, fake.speakRequests.get())
        assertFalse("no Phone microphone", app.phoneMic.occupied)
    }
    @Test fun S01_aSessionsLaterReplyAfterAHangupReachesPhone() = laterReply(phone)
    @Test fun S01_aSessionsLaterReplyAfterAHangupReachesWatch() = laterReply(watch)
    @Test fun S02_aLaterReplyOnTheConnectedCallKeepsComing() {
        val (alpha, m) = delegated()
        reply(alpha, "연결-중-다음-답")
        assertTrue(said(m, "연결-중-다음-답"))
        reply(alpha, "연결-중-그-다음-답")
        assertTrue(said(m, "연결-중-그-다음-답"))
        assertEquals(1, media.size)
    }
    @Test fun S03_navigationLosesNothing() {
        val (alpha, _) = delegated()
        hangUp()
        app.live.navigationStarted(); app.selectedConversationId = "somewhere-else"; app.live.navigationChanged(); settle()
        reply(alpha, "이동-뒤-답")
        woken()
        assertTrue(said(media.last(), "이동-뒤-답"))
    }
    @Test fun S04_eachNextReplyComesWithNoProofOfWhatItAnswers() {
        val (alpha, _) = delegated()
        hangUp(); reply(alpha, "둘째-답")
        woken(); assertTrue(said(media.last(), "둘째-답"))
        hangUp(); reply(alpha, "셋째-답")
        woken(3); assertTrue(said(media.last(), "셋째-답"))
        assertEquals("the older reply is not replayed", 0, media.last().told("둘째-답"))
        assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun S05_aReplyAfterAnIdleEndComesToo() {
        val (alpha, _) = delegated()
        now += 11_000; app.live.checkLifetime(); assertTrue(await { !app.live.active })
        reply(alpha, "유휴-뒤-답")
        woken(); assertTrue(said(media.last(), "유휴-뒤-답"))
    }
    @Test fun S06_aReplyInARowOnlyLaterReadIsStillTheSessions() {
        val (alpha, _) = delegated()
        hangUp(); polled()
        fake.injectFinalRow(alpha, "기록-답", 1_800_000_000.0, "row-only")
        app.onActivityStarted()
        woken(); assertTrue(said(media.last(), "기록-답"))
    }
    @Test fun S07_equalWordsInTwoRowsPlayTwiceAndOneRowOnce() {
        val (alpha, _) = delegated()
        hangUp(); reply(alpha, "같은-말")
        woken(); val m = media.last()
        assertTrue(said(m, "같은-말"))
        fake.pushLaterTurn(alpha, "message.complete" to FakeHermesDashboard.complete("같은-말").second) // the same turn's event again: no new row
        polled(); assertEquals("one row once", 1, m.told("같은-말"))
        reply(alpha, "같은-말")
        assertTrue("another row with the same words", await(12_000) { m.told("같은-말") == 2 })
    }
    @Test fun S08_itsOwnCompletionAndTheFeedAreOneRow() {
        val alpha = conversation("alpha"); firstAnswer(alpha, "한-번만"); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready(); decide(route("alpha", "회의록을 요약해 줘")); m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(said(m, "Hermes accepted")); hangUp()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.finishHeldTurn(alpha, "own-final", finalTimestamp = 1_800_000_000.0)
        woken(); assertTrue(said(media.last(), "한-번만"))
        polled(); assertEquals(1, media.last().told("한-번만"))
    }
    @Test fun S09_aUidOnlyCompletionIsNotToldAgainFromItsRow() {
        // Reverse order of the ACK-first control: actual UID, no row address in completion.
        // Without either identity this fixture cannot prove it is the same equal-text answer.
        val alpha = conversation("alpha"); fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("표시-없는-답").let { (kind, payload) -> kind to payload.put("message_uid", "rowless-final") }) }; fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready(); decide(route("alpha", "회의록을 요약해 줘")); m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(said(m, "Hermes accepted")); hangUp()
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.finishHeldTurn(alpha, "rowless-final", finalTimestamp = 1_800_000_000.0)
        woken(); assertTrue(said(media.last(), "표시-없는-답"))
        polled(); assertEquals(1, media.last().told("표시-없는-답"))
    }
    @Test fun S10_twoDevicesOneSessionAReplyGoesOnceToTheLastThatDelegated() {
        val (alpha, _) = delegated(origin = phone); hangUp(phone)
        firstAnswer(alpha, "둘째-기기-답")
        val b = ready(watch); decide(route("alpha", "둘째 일도 해 줘")); b.user("둘째도 부탁해"); b.delegate("d2")
        assertTrue(said(b, "둘째-기기-답")); assertTrue(await { !app.live.state.value.working }); hangUp(watch)
        val before = media.size
        reply(alpha, "다음-답")
        woken(before + 1)
        assertEquals(watch, app.live.state.value.origin)
        assertTrue(said(media.last(), "다음-답"))
        hangUp(watch); polled()
        assertEquals("not played again on the other device", before + 1, media.size)
    }
    @Test fun S11_theWatchsSessionNeverOpensThePhoneMicrophone() {
        val (alpha, _) = delegated(origin = watch); hangUp(watch)
        reply(alpha, "워치-답")
        woken()
        assertEquals(watch, app.live.state.value.origin); assertFalse(app.phoneMic.occupied)
        assertTrue(said(media.last(), "워치-답"))
    }
    @Test fun S12_aReplyInAnAuthorisedSessionIsNotDroppedForAnotherSessionsActivity() {
        val (alpha, _) = delegated(); val beta = conversation("beta"); fake.scripts[beta] = { emptyList() }
        hangUp(); polled()
        fake.injectFinalRow(beta, "다른-세션-답", 1_800_000_000.0, "beta-row"); app.onActivityStarted(); polled()
        assertEquals("another session opens nothing", 1, media.size)
        reply(alpha, "이-세션-답")
        woken(); assertTrue(said(media.last(), "이-세션-답")); assertEquals(0, media.last().told("다른-세션-답"))
    }
    @Test fun S13_aRestartKeepsTheSessionsReturn() {
        val (alpha, _) = delegated(); hangUp(); polled()
        val saved = app.localStore.getString("live_returns_v1").orEmpty()
        assertTrue("the return survives on disk", saved.contains(alpha))
        app.live.end(kind = "explicit"); settle() // stop the old controller before loading the saved process state
        fake.injectFinalRow(alpha, "재시작-뒤-답", 1_800_000_000.0, "after-restart")
        app.localStore.putString("live_returns_v1", saved)
        val c = PhoneLiveVoiceController(app); wire(c)
        for (f in PhoneApp::class.java.declaredFields) if (f.name == "liveLazy" || f.name == "live\$delegate") { f.isAccessible = true; f.set(app, lazyOf(c)) }
        assertTrue(c.restoreReturns(app.bodyScope()!!))
        assertTrue("reopened", await(15_000) { c.onForeground(); media.size == 2 && c.state.value.ready })
        assertTrue(said(media.last(), "재시작-뒤-답"))
        assertEquals(1, fake.rawPrompts.size)
    }
    private fun revoked(revoke: (PhoneViewModel) -> Unit) {
        val (alpha, _) = delegated(); hangUp(); polled()
        revoke(PhoneViewModel(app)); settle()
        runCatching { reply(alpha, "철회-뒤-답") }; runCatching { fake.injectFinalRow(alpha, "철회-뒤-기록", 1_800_000_000.0, "revoked") }
        polled(); assertEquals(1, media.size); assertFalse(app.live.active); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun G01_controlLiveOffDeniesTheResume() = revoked { it.setLiveMode(phone, false) }
    @Test fun G01_controlAPrivacyChangeDeniesTheResume() = revoked { it.setUseHeadset(!app.settings.useHeadset) }
    @Test fun G01_controlSignOutDeniesTheResume() = revoked { it.signOut() }

    @Test fun existingEnd_removingTheLeasedHeadsetDuringAdmissionPreventsOpeningSpeaker() {
        val devices = FakeDevices(listOf(Gear.a2dp))
        app.settings.useHeadset = true
        val headset = HeadsetPolicy({ app.settings.useHeadset }, devices)
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }.set(app, lazyOf(headset))
        val (alpha, _) = delegated(); hangUp(); polled()
        assertEquals(Gear.a2dp, app.headset.output())
        var admission: Long? = null
        var routeOpens = 0
        app.live.admission = { admission = it }
        app.live.routeFactory = { object : LiveRoute {
            override fun open(): Boolean { routeOpens++; return true }
            override fun valid() = true
            override fun close() {}
        } }
        reply(alpha, "헤드셋-분리-뒤-답")
        assertTrue(await(12_000) { admission != null && app.live.active })
        assertFalse(app.live.state.value.started)

        devices.disconnectAll(); assertNull(app.headset.output())
        app.live.admitted(admission!!)
        assertTrue(await { !app.live.active })
        val ended = app.live.state.value
        assertEquals("fence", ended.endReason)
        assertTrue(ended.status.isBlank())
        assertFalse(ended.endFailed)
        assertEquals(0, routeOpens)
        assertEquals(1, media.size)
    }

    @Test fun appearance_headsetBetweenRouteOpenAndStartedKeepsTheSpeakerRoute() {
        val devices = FakeDevices()
        app.settings.useHeadset = true
        val headset = HeadsetPolicy({ app.settings.useHeadset }, devices)
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }.set(app, lazyOf(headset))
        val (alpha, _) = delegated(); hangUp(); polled()
        val openedOutputs = mutableListOf<Int?>()
        app.live.routeFactory = { object : LiveRoute {
            override fun open(): Boolean { openedOutputs += app.headset.output()?.id; return true }
            override fun valid() = true
            override fun close() {}
        } }
        val resumed = Media(startOnConnect = false)
        app.live.transportFactory = { resumed.also { media += it } }
        val answer = "시작-직전-연결된-헤드셋"
        reply(alpha, answer)
        assertTrue(await(12_000) { resumed.event != null })
        assertTrue(app.live.active)
        assertFalse(app.live.state.value.started)
        assertEquals(listOf<Int?>(null), openedOutputs)
        val call = app.live.callIdentity()

        devices.connect(Gear.a2dp); assertEquals(Gear.a2dp, app.headset.output())
        idle(1_000); settle()
        assertTrue(app.live.active)
        assertFalse(app.live.state.value.started)
        resumed.emitStarted(); woken()

        assertEquals(call, app.live.callIdentity())
        assertEquals(listOf<Int?>(null), openedOutputs)
        assertFalse(resumed.closed)
        assertTrue(said(resumed, answer))
    }

    @Test fun appearance_newHeadsetDoesNotRevokeAnActiveAutomaticLiveCall() {
        val devices = FakeDevices()
        app.settings.useHeadset = true
        val headset = HeadsetPolicy({ app.settings.useHeadset }, devices)
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }.set(app, lazyOf(headset))
        val (alpha, _) = delegated(); hangUp(); polled()
        reply(alpha, "다시-연결된-답"); woken()
        val call = app.live.callIdentity()

        devices.connect(Gear.a2dp); assertEquals(Gear.a2dp, app.headset.output())
        idle(1_000); settle()
        assertTrue(app.live.active); assertEquals(call, app.live.callIdentity())
        assertFalse(media.last().closed)
    }

    @Test fun G02_controlAHungUpCallThatDelegatedNothingStaysClosed() {
        val alpha = conversation("alpha"); fake.scripts[alpha] = { emptyList() }
        ready(); app.live.bindSession(alpha); assertTrue(await { app.live.state.value.boundSessionId == alpha })
        hangUp()
        fake.injectFinalRow(alpha, "상관없는-답", 1_800_000_000.0, "unrelated"); app.onActivityStarted(); polled()
        assertEquals(1, media.size)
    }
    @Test fun G03_controlOlderRowsAreNotReplayedOnAnything() {
        val alpha = conversation("alpha"); fake.injectFinalRow(alpha, "옛-답", 1_700_000_100.0, "old"); firstAnswer(alpha, "위임했습니다")
        val m = ready(); decide(route("alpha", "회의록을 요약해 줘")); m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(said(m, "위임했습니다")); hangUp()
        app.onActivityStarted(); polled(); assertEquals(1, media.size)
        assertEquals(0, m.told("옛-답"))
    }
    @Test fun G04_controlAnUnconfirmedSubmitIsNeverResent() {
        val alpha = conversation("alpha")
        val release = java.util.concurrent.CountDownLatch(1)
        fake.turnBehavior = { "async_hold" }
        fake.submitReplyFault = { frame -> com.rumi.hermesvoice.core.R8WireFaults.mutate(frame, "rpcGeneric"); release.await(15, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            val m = ready(); decide(route("alpha", "회의록을 요약해 줘")); m.user("alpha 에 부탁해"); m.delegate("d1")
            assertTrue(await { fake.rawPrompts.size == 1 }); release.countDown()
            assertTrue(await { !app.live.state.value.working }); hangUp(); polled()
            assertEquals(1, fake.rawPrompts.size)
        } finally { release.countDown(); fake.submitReplyFault = null; alpha.length }
    }
    @Test fun S14_aRefusedAdmissionKeepsTextWithoutAlertOrReplayOnTalk() {
        val (alpha, _) = delegated(); hangUp(); polled()
        var attempts = 0
        app.live.admission = { attempts++; throw SecurityException("synthetic foreground refusal") }
        reply(alpha, "허용-못-받은-답")
        assertTrue(await(12_000) { attempts == 1 && !app.live.active })
        assertTrue(app.live.state.value.status.isBlank())
        assertFalse(app.live.state.value.endFailed)
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.none { it.id == ReplyAlertNotifier.LIVE_NOTICE_ID })
        assertTrue(kotlinx.coroutines.runBlocking { app.wiring().core.sessions.history(alpha, 30) }.messages.any { it.text == "허용-못-받은-답" })
        app.live.onForeground(); polled()
        assertEquals(1, attempts)
        assertEquals(1, media.size); assertFalse(app.phoneMic.occupied)
        app.live.admission = { app.live.admitted(it) }
        val talk = ready()
        polled()
        assertEquals(0, talk.told("허용-못-받은-답"))
        assertEquals(2, media.size)
    }

    // The microphone is the user's choice.
    @Test fun M01_byDefaultALateReplyPlaysWithNoLiveMicrophone() {
        val (alpha, _) = delegated(); hangUp()
        app.onActivityStarted()
        reply(alpha, "소리만-답")
        woken(); assertTrue(said(media.last(), "소리만-답"))
        assertFalse("nothing took the microphone", app.phoneMic.occupied)
        assertFalse("nothing claims to listen", app.live.state.value.listening)
        assertTrue("no capture owner on this call: the transport is told to keep input off", media.last().muted)
    }
    @Test fun M02_aMissingMicrophoneIsNoReasonToDropTheReply() {
        lateMic(true)
        val (alpha, _) = delegated(); hangUp(); polled()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        reply(alpha, "권한-없이-답")
        woken(); assertTrue(said(media.last(), "권한-없이-답"))
        assertFalse(app.phoneMic.occupied)
    }
    @Test fun M03_optedInItAlsoResumesTheMicrophoneUnderCurrentAdmission() {
        lateMic(true)
        val (alpha, _) = delegated(); hangUp()
        app.onActivityStarted()
        reply(alpha, "말도-하는-답")
        woken(); assertTrue(said(media.last(), "말도-하는-답"))
        assertTrue("the Live call owns the microphone", app.phoneMic.occupied)
        assertTrue("it listens", await { app.live.state.value.listening })
    }
    @Test fun M04_turningItOffDuringPlaybackStopsOnlyTheMicrophone() {
        lateMic(true)
        val (alpha, _) = delegated(); hangUp()
        app.onActivityStarted()
        reply(alpha, "끄기-전-답")
        woken(); val m = media.last(); assertTrue(said(m, "끄기-전-답")); assertTrue(await { app.live.state.value.listening })
        lateMic(false)
        assertTrue("capture stops", await { !app.live.state.value.listening && m.muted })
        assertTrue("the call goes on", app.live.active); assertFalse(m.closed)
        reply(alpha, "끈-뒤-답")
        assertTrue("the feed and output stay", said(m, "끈-뒤-답"))
    }
    @Test fun M05_changingTheSettingStartsNothing() {
        lateMic(true); polled(); lateMic(false); polled()
        assertEquals(0, media.size); assertFalse(app.live.active); assertFalse(app.phoneMic.occupied)
    }
    @Test fun G05_controlItDoesNotTouchACallTheUserStarted() {
        lateMic(true)
        val m = ready()
        assertTrue(app.phoneMic.occupied); assertTrue(await { app.live.state.value.listening })
        lateMic(false)
        assertTrue("still listening", app.live.state.value.listening); assertFalse(m.muted); assertTrue(app.phoneMic.occupied)
    }
    @Test fun G05_controlAValidWakeCallKeepsItsMicrophone() {
        lateMic(false)
        assertTrue(app.live.start(wakeTurn = true, wakeSettingsRevision = app.settings.watchSettings().revision))
        assertTrue(await { app.live.state.value.ready })
        assertTrue(app.phoneMic.occupied); assertTrue(await { app.live.state.value.listening })
    }
    @Test fun M06_aWatchLateReplyTellsTheWatchToKeepItsInputOff() {
        app.live.watchTransportFactory = { w, node -> app.liveWatch.transport(w, node) }
        val alpha = conversation("alpha"); fake.scripts[alpha] = { emptyList() }
        // What a Watch call's hang-up saved, reopened by a later reply; the Watch's own media never answers here, so only its open is read.
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        delegatedOn(alpha); hangUp(watch)
        app.live.watchTransportFactory = { w, node -> app.liveWatch.transport(w, node) }
        reply(alpha, "워치-늦은-답")
        val open = await(12_000) { opens().isNotEmpty() }
        assertTrue("reopened", open)
        val body = JSONObject(opens().last().body)
        assertTrue("automatic", body.optBoolean("automatic")); assertTrue("input off", body.optBoolean("listen_only"))
    }
    private fun delegatedOn(alpha: String) {
        firstAnswer(alpha, "위임했습니다")
        val m = ready(watch); decide(route("alpha", "회의록을 요약해 줘")); m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(said(m, "위임했습니다")); assertTrue(await { !app.live.state.value.working })
    }
    private fun opens() = watchPackets.toList().mapNotNull { WatchLiveWire.parse(it) }.filter { it.op == "open" }

    // Live ON is the resident service.
    private fun residentIntent(): Intent? {
        var next = shadowOf(app).nextStartedService
        while (next != null) { if (next.component?.className == PhoneLiveVoiceService::class.java.name) return next; next = shadowOf(app).nextStartedService }
        return null
    }
    private fun liveOn(): org.robolectric.android.controller.ServiceController<PhoneLiveVoiceService> {
        val model = PhoneViewModel(app)
        model.setLiveMode(phone, false); settle(); while (shadowOf(app).nextStartedService != null) { }
        app.onActivityStarted()
        model.setLiveMode(phone, true); settle()
        val intent = residentIntent()
        assertNotNull("Live ON starts the resident notification service", intent)
        return Robolectric.buildService(PhoneLiveVoiceService::class.java, intent).create().startCommand(0, 1)
    }
    @Test fun R01_liveOnIsResidentAndStartsNoCallMediaOrMicrophone() {
        val service = liveOn().get()
        assertSame(service, PhoneLiveVoiceService.running)
        assertFalse(app.live.active); assertEquals(0, media.size); assertFalse(app.phoneMic.occupied)
    }
    @Test fun R02_aCallsEndLeavesTheResidentService() {
        val service = liveOn().get()
        val m = ready(); hangUp()
        assertTrue(m.closed || !app.live.active)
        assertSame("hanging up ends media only", service, PhoneLiveVoiceService.running)
    }
    @Test fun R03_liveOffEndsOnlyLivesResponsibility() {
        val service = liveOn().get()
        app.startRelay(); assertTrue(app.relay.status.running)
        PhoneViewModel(app).updateWatch(app.settings.watchSettings().copy(phoneLiveEnabled = false, watchLiveEnabled = false)); settle()
        assertNull("Live's service ended", PhoneLiveVoiceService.running); assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue("the relay is its own", app.relay.status.running)
        app.stopRelay()
    }
    @Test fun R04_watchLiveAloneKeepsTheServiceWhenPhoneLiveGoesOff() {
        val service = liveOn().get()
        PhoneViewModel(app).setLiveMode(phone, false); settle()
        assertSame(service, PhoneLiveVoiceService.running)
    }
    @Test fun R05_aResidentReplyResumesLiveOnTheDeviceThatDelegated() {
        val service = liveOn().get()
        val (alpha, _) = delegated(); hangUp()
        reply(alpha, "상주-답")
        woken(); assertTrue(said(media.last(), "상주-답"))
        assertSame(service, PhoneLiveVoiceService.running)
    }
}
