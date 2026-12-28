package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.diag.DiagCode
import com.rumi.hermesvoice.core.diag.LiveBound
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.HeadsetDevices
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.RecordingCommand
import com.rumi.hermesvoice.core.settings.WakeLocation
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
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
import org.robolectric.shadows.ShadowSpeechRecognizer

/**
 * The resident and call lifecycle on the real Live service, the bounded reply rule and the optional microphone, through their real callers: settings, the default admission, the service, the follow, recovery, Talk and the
 * headset. Simulated: the OS's answers to foreground requests, the producer's rows, the provider peer, the routing agent and the Data Layer. Nothing here shows a device, a provider, background survival or audibility.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R10ResidentBoundaryRoboTest : PhoneRoboBase() {
    private class Setup(message: String) : IllegalStateException(message)
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            speakTestReport(j, event)
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun user(text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun comments() = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }.map { it.getString("content") }
        fun told(words: String) = comments().count { it.contains(words) }
    }
    private val media = ArrayList<Media>()
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private val decisions = ArrayDeque<(String) -> String>()
    private val intents = ArrayList<Intent>()
    private var controls = 0
    private var uid = 0
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun route(alias: String, request: String): (String) -> String = { r -> JSONObject().put("ref", r).put("action", "route").put("destination", alias).put("request", request).toString() }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        fake.liveRouter = { prompt -> (synchronized(decisions) { decisions.removeFirstOrNull() } ?: error("no scripted decision"))(ref(prompt)) }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
        val messages = mockk<MessageClient>(); every { messages.sendMessage(any(), any(), any()) } returns Tasks.forResult(1)
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() { fake.refuseGatewayUpgrades = false; fake.turnBehavior = { "start_first" }; app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); runCatching { app.phoneWake.stop() }; PhoneWakeService.running?.finish(); baseTearDown() }

    private fun drain() { var next = shadowOf(app).nextStartedService; while (next != null) { intents += next; next = shadowOf(app).nextStartedService } }
    private fun takeIntent(match: (Intent) -> Boolean): Intent? { drain(); return intents.firstOrNull(match)?.also { intents -= it } }
    private fun isLive(i: Intent) = i.component?.className == PhoneLiveVoiceService::class.java.name
    private fun residentIntent() = takeIntent { isLive(it) && it.action?.endsWith("LIVE_RESIDENT") == true }
    private fun generationIntent() = takeIntent { isLive(it) && it.action == null && it.hasExtra("generation") }
    private fun awaitGenerationIntent(): Intent { var found: Intent? = null; assertTrue("the default admission asks for the service", await { found = generationIntent(); found != null }); return found!! }
    private fun resident(microphone: Boolean): PhoneLiveVoiceService = Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, microphone)).create().startCommand(0, 1).get()
    private fun notification(): Notification { val n = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(48); assertNotNull("the service's notification", n); return n }
    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    private fun actions(n: Notification) = n.actions.orEmpty().map { it.title.toString() }
    private fun ready(origin: VoiceOrigin): Media {
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-${++controls}").put("op", "start").put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the call is up", await(12_000) { app.live.state.value.ready })
        return media.last()
    }
    private fun hangUp(origin: VoiceOrigin = app.live.state.value.origin) {
        val call = app.live.callIdentity()
        if (origin == watch) app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-$controls").put("op", "end").put("hangup", true).put("probe", "p").toString().toByteArray())
        else app.live.toggle()
        assertTrue("the media call ended", await { !app.live.active || app.live.callIdentity() != call })
    }
    private fun answered(id: String, answer: String) {
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete(answer).let { (kind, payload) -> kind to payload.put("message_uid", "first-${++uid}").put("persisted_turn", JSONObject().put("final_assistant_row_id", fake.rows.getValue(id).messages.size + 1).put("complete", true)) }) }
    }
    private fun delegate(m: Media, notice: String = "d1") { synchronized(decisions) { decisions.add(route("alpha", "일을 해 줘 $notice")) }; m.user("alpha 에 부탁해 $notice"); m.delegate(notice) }
    private fun woken(count: Int) = assertTrue("Live was reopened: ${media.size} connections", await(15_000) { media.size == count && app.live.state.value.ready })
    private fun total(words: String) = media.sumOf { it.told(words) }
    private fun polled() { await(5_000) { false } }
    private fun longBody() = "맨-앞-말 " + "가운데 말이 길게 이어집니다. ".repeat(200) + "맨-뒤-말"
    private fun assertWhole(m: Media, body: String) {
        assertTrue("the whole reply, start to end, in its acknowledged pieces: ${m.comments().map { it.take(60) }}", await(12_000) { m.comments().joinToString("").contains(body) })
        assertEquals("once", 2, m.comments().joinToString("").split("맨-앞-말").size)
    }
    private fun lateMicOn() = app.settings.saveWatchSettings(app.settings.watchSettings().copy(lateReplyLiveMic = true))
    private fun wakeMicRunning() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        app.settings.saveWatchSettings(WatchSettings(WakeLocation.PHONE, "루미", phoneBackgroundWakeEnabled = true, phoneLiveEnabled = true, liveIdleSeconds = 60, lateReplyLiveMic = true))
        app.onActivityStarted(); settle()
        val intent = takeIntent { it.component?.className == PhoneWakeService::class.java.name } ?: throw Setup("no wake service request")
        Robolectric.buildService(PhoneWakeService::class.java, intent).create().startCommand(0, 1)
        settle(); app.onActivityStopped(); settle()
        if (!PhoneWakeService.foregroundActive || !app.phoneWake.background.status.session.microphone) throw Setup("the wake session does not hold the microphone type")
    }
    private fun refuseMicrophoneType() {
        mockkStatic(ServiceCompat::class)
        every { ServiceCompat.startForeground(any(), any(), any(), any()) } answers { if (arg<Int>(3) and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) throw SecurityException("synthetic microphone refusal"); Unit }
    }

    @Test fun residentIsLocalAndHasNoActionButLiveRequestNoticeStillBridges() {
        resident(false)
        val n = notification()
        assertTrue(actions(n).isEmpty())
        assertTrue(n.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertNotNull(n.contentIntent)
        assertTrue(ReplyAlertNotifier(app).showRequestNotice("fixture", ReplyAlertNotifier.NOT_SUBMITTED, false))
        val notice = app.getSystemService(NotificationManager::class.java).activeNotifications.single { it.tag == "request-fixture" }.notification
        assertEquals("Live request", notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(0, notice.flags and Notification.FLAG_LOCAL_ONLY)
        assertNotNull(notice.contentIntent)
    }

    // R10-01: Live ON is the resident, also from a hidden caller; the microphone type alone waits for the screen.
    @Test fun R01_hiddenLiveOnAttemptsTheNonMicrophoneResidentAndStartsNoMedia() {
        app.settings.saveWatchSettings(WatchSettings(liveIdleSeconds = 60))
        PhoneViewModel(app).setLiveMode(phone, true); settle()
        val intent = residentIntent()
        assertNotNull("a hidden Live ON still asks for its resident service", intent)
        assertFalse("the microphone type waits for the screen", intent!!.getBooleanExtra("microphone", true))
        assertEquals(0, media.size); assertFalse(app.live.active); assertFalse(app.phoneMic.occupied)
    }
    @Test fun R01_aHiddenRefusalIsSaidAndTheNextVisitTriesAgain() {
        app.settings.saveWatchSettings(WatchSettings(liveIdleSeconds = 60))
        mockkStatic(ContextCompat::class)
        every { ContextCompat.startForegroundService(any(), any()) } throws IllegalStateException("synthetic background refusal")
        PhoneViewModel(app).setLiveMode(phone, true); settle()
        assertTrue("not pretended: ${app.live.state.value.status}", await { app.live.state.value.status.contains("notification service") })
        assertNull(PhoneLiveVoiceService.running)
        unmockkStatic(ContextCompat::class)
        app.onActivityStarted(); settle()
        val intent = residentIntent()
        assertNotNull("the next visit tries again", intent)
        assertTrue(Robolectric.buildService(PhoneLiveVoiceService::class.java, intent!!).create().startCommand(0, 1).get().resident)
        assertEquals("the retry worked, so the refusal is over", "", app.live.state.value.status)
    }

    // R10-02: a service an ordinary call admitted takes up the enabled resident role.
    @Test fun R02_anOrdinaryCallsHangupLeavesTheEnabledResident() {
        conversation("alpha")
        app.live.toggle()
        val service = Robolectric.buildService(PhoneLiveVoiceService::class.java, awaitGenerationIntent()).create().startCommand(0, 1).get()
        assertTrue(await(12_000) { app.live.state.value.ready })
        hangUp(phone)
        assertFalse("a hang-up ends media only", shadowOf(service).isStoppedBySelf)
        assertSame(service, PhoneLiveVoiceService.running)
    }
    @Test fun G_liveOffAfterAnOrdinaryCallEndsTheService() {
        conversation("alpha")
        app.live.toggle()
        val service = Robolectric.buildService(PhoneLiveVoiceService::class.java, awaitGenerationIntent()).create().startCommand(0, 1).get()
        assertTrue(await(12_000) { app.live.state.value.ready })
        hangUp(phone)
        PhoneViewModel(app).updateWatch(app.settings.watchSettings().copy(phoneLiveEnabled = false, watchLiveEnabled = false)); settle()
        assertTrue(shadowOf(service).isStoppedBySelf); assertNull(PhoneLiveVoiceService.running)
    }

    // R10-03: what the notification says and offers is the call that is up.
    @Test fun R03_aMicrophoneCallUnderTheResidentSaysSoAndOffersEnd() {
        resident(true)
        conversation("alpha"); ready(phone)
        val n = notification()
        assertFalse("not the idle words: ${text(n)}", text(n).contains("no call or microphone"))
        assertTrue(text(n), text(n).contains("microphone")); assertTrue("End Live: ${actions(n)}", "End Live" in actions(n))
    }
    @Test fun R03_anOutputOnlyCallUnderTheResidentSaysMicrophoneOff() {
        resident(false)
        conversation("alpha")
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue(await(12_000) { app.live.state.value.ready })
        assertTrue("output only", app.live.state.value.listenOnly)
        val n = notification()
        assertTrue(text(n), text(n).contains("microphone off")); assertTrue("End Live: ${actions(n)}", "End Live" in actions(n))
    }
    @Test fun R03_theNotificationsEndEndsMediaAndKeepsTheReturn() {
        val service = resident(true)
        val alpha = conversation("alpha"); answered(alpha, "첫-답")
        val m = ready(phone); delegate(m)
        assertTrue(await(12_000) { m.told("첫-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        val end = notification().actions.orEmpty().firstOrNull { it.title.toString() == "End Live" }
        assertNotNull("End Live is offered", end)
        service.onStartCommand(shadowOf(end!!.actionIntent).savedIntent, 0, 7)
        assertTrue(await { !app.live.active }); assertSame(service, PhoneLiveVoiceService.running); assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue("idle words again: ${text(notification())}", await { text(notification()).contains("Ready for replies") })
        fake.pushLaterTurn(alpha, "message.complete" to FakeHermesDashboard.complete("다음-답").second.put("message_uid", "next"))
        woken(2); assertTrue(await(12_000) { media.last().told("다음-답") == 1 })
    }
    @Test fun R03_aRepeatedResidentStartDoesNotOverwriteTheCallsNotification() {
        conversation("alpha")
        app.live.toggle()
        val service = Robolectric.buildService(PhoneLiveVoiceService::class.java, awaitGenerationIntent()).create().startCommand(0, 1).get()
        assertTrue(await(12_000) { app.live.state.value.ready })
        assertTrue("End Live: ${actions(notification())}", "End Live" in actions(notification()))
        service.onStartCommand(PhoneLiveVoiceService.resident(app, false), 0, 2); settle()
        assertTrue("still the call's: ${text(notification())}", "End Live" in actions(notification()))
    }

    // R10-09: a late or failed request cannot stop what is already valid.
    @Test fun R09_aStaleCallRequestDoesNotStopTheResident() {
        val service = resident(false)
        service.onStartCommand(Intent(app, PhoneLiveVoiceService::class.java).putExtra("generation", 999_999L), 0, 2)
        assertFalse(shadowOf(service).isStoppedBySelf); assertSame(service, PhoneLiveVoiceService.running)
    }
    @Test fun R09_aStaleOutputRequestDoesNotStopTheResident() {
        val service = resident(false)
        service.onStartCommand(Intent(app, PhoneLiveVoiceService::class.java).putExtra("generation", 999_999L).putExtra("output_only", true), 0, 2)
        assertFalse(shadowOf(service).isStoppedBySelf); assertSame(service, PhoneLiveVoiceService.running)
    }
    @Test fun staleAdmissionCannotClaimTheNextCallsTimeoutAndEachCallRecordsOnce() {
        conversation("alpha")
        var token = -1L
        app.live.admission = { token = it }
        val rows = capturePhoneTrace {
            assertTrue(app.live.start())
            val stale = token
            app.live.end()
            assertTrue(app.live.start())
            assertTrue(app.live.isCurrent(token))
            assertFalse(app.live.isCurrent(stale))
            app.live.observeAdmissionFailure(stale, SecurityException())
            assertTrue(app.diagnostics.log.snapshot().none { it.code == DiagCode.LIVE_SETUP_FAILED })
            idle(30_001)
            assertFalse(app.live.active)
            app.live.observeAdmissionFailure(token, SecurityException())
            // The callback and the enclosing admission can report the same exception.
            app.live.admission = {
                val refusal = SecurityException()
                app.live.observeAdmissionFailure(it, refusal)
                throw refusal
            }
            assertFalse(app.live.start())
        }.filter { it.getString("ev") == "live_setup_failed" }
        val events = app.diagnostics.log.snapshot().filter { it.code == DiagCode.LIVE_SETUP_FAILED }
        assertEquals(listOf("timeout", "auth"), events.map { it.fail?.wire })
        assertEquals(listOf("timeout", "auth"), events.map { it.cause?.wire })
        assertEquals(listOf(LiveBound.PHONE_ADMISSION.id, null), events.map { it.n })
        assertEquals(listOf("phone_admission", "none"), rows.map { it.getString("bound") })
        assertTrue(rows.all { it.getString("stage") == "live_input" })
    }
    @Test fun R09_aRefusedCallAdmissionDoesNotStopTheResident() {
        val service = resident(false)
        conversation("alpha")
        var token = -1L
        app.live.admission = { token = it }
        app.live.toggle()
        assertTrue(token >= 0)
        mockkStatic(ServiceCompat::class)
        every { ServiceCompat.startForeground(any(), any(), any(), any()) } throws SecurityException("synthetic refusal")
        service.onStartCommand(Intent(app, PhoneLiveVoiceService::class.java).putExtra("generation", token), 0, 9)
        val failure = app.diagnostics.log.snapshot().single { it.code == DiagCode.LIVE_SETUP_FAILED }
        assertEquals("auth", failure.fail?.wire)
        assertEquals("auth", failure.cause?.wire)
        assertNull(failure.n)
        assertFalse("that call failed", app.live.active)
        assertFalse(shadowOf(service).isStoppedBySelf); assertSame(service, PhoneLiveVoiceService.running); assertTrue(service.resident)
    }
    @Test fun G_anUnadmittedFailedServiceStillStops() {
        conversation("alpha")
        var token = -1L
        app.live.admission = { token = it }
        app.live.toggle()
        mockkStatic(ServiceCompat::class)
        every { ServiceCompat.startForeground(any(), any(), any(), any()) } throws SecurityException("synthetic refusal")
        val service = Robolectric.buildService(PhoneLiveVoiceService::class.java).create().get()
        service.onStartCommand(Intent(app, PhoneLiveVoiceService::class.java).putExtra("generation", token), 0, 1)
        assertTrue(shadowOf(service).isStoppedBySelf); assertNull(PhoneLiveVoiceService.running); assertFalse(app.live.active)
    }

    // R10-08: with only Live's resident running, a row with no event is still found, without bringing the app back.
    @Test fun R08_aHiddenResidentFindsARowWithNoEvent() {
        resident(true)
        val alpha = conversation("alpha"); answered(alpha, "첫-답")
        val m = ready(phone); delegate(m)
        assertTrue(await(12_000) { m.told("첫-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        hangUp(phone)
        app.onActivityStarted(); settle(); app.onActivityStopped(); await(2_000) { false }
        fake.injectFinalRow(alpha, "숨김-행-답", 1_800_000_000.0, "hidden-row")
        woken(2); assertEquals("on its original target", phone, app.live.state.value.origin)
        assertTrue(await(12_000) { media.last().told("숨김-행-답") == 1 })
        assertEquals("nothing resent", 1, fake.rawPrompts.size)
    }
    @Test fun G_aHiddenAppWithLiveOffReadsNothing() {
        resident(true)
        val alpha = conversation("alpha"); answered(alpha, "첫-답")
        val m = ready(phone); delegate(m)
        assertTrue(await(12_000) { m.told("첫-답") == 1 }); assertTrue(await { !app.live.state.value.working })
        hangUp(phone)
        app.onActivityStarted(); settle(); app.onActivityStopped(); settle()
        PhoneViewModel(app).updateWatch(app.settings.watchSettings().copy(phoneLiveEnabled = false, watchLiveEnabled = false)); settle()
        fake.injectFinalRow(alpha, "꺼진-뒤-답", 1_800_000_000.0, "off-row")
        await(8_000) { false }
        assertEquals(1, media.size); assertFalse(app.live.active)
    }

    // R10-04: whichever way a reply comes, its whole supported body is played.
    private fun ownCompletionFirst(origin: VoiceOrigin) {
        app.live.admission = { app.live.admitted(it) }
        val alpha = conversation("alpha"); val body = longBody()
        assertTrue("between 4001 and 12000 bytes", body.toByteArray(Charsets.UTF_8).size in 4001..12000)
        answered(alpha, body); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready(origin); delegate(m)
        assertTrue(await(12_000) { m.told("Hermes accepted") == 1 })
        hangUp(origin)
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.finishHeldTurn(alpha, "own-final", finalTimestamp = 1_800_000_000.0)
        woken(2); assertEquals(origin, app.live.state.value.origin)
        assertWhole(media.last(), body)
        polled(); assertEquals("once", 1, media.last().told("맨-앞-말")); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun R04_aLongOwnCompletionAfterAHangupIsPlayedWholeOnPhone() = ownCompletionFirst(phone)
    @Test fun R04_aLongOwnCompletionAfterAHangupIsPlayedWholeOnWatch() = ownCompletionFirst(watch)
    @Test fun R04_aLongReplyTheReconcilerFindsIsPlayedWhole() {
        app.live.admission = { app.live.admitted(it) }
        val alpha = conversation("alpha"); val body = longBody()
        answered(alpha, body); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready(phone); delegate(m)
        assertTrue(await(12_000) { m.told("Hermes accepted") == 1 })
        hangUp(phone)
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.refuseGatewayUpgrades = true; fake.dropGateway()
        assertTrue("the reader gave up and told so", await(20_000) { media.size == 2 && app.live.state.value.ready && media.last().told("sent, but") > 0 })
        fake.finishHeldTurn(alpha, "own-final", finalTimestamp = 1_800_000_000.0)
        fake.refuseGatewayUpgrades = false
        assertTrue("reconciled", await(15_000) { app.onActivityStarted(); com.rumi.hermesvoice.core.net.AcceptedTurnStore(app.localStore).pending().isEmpty() })
        assertWhole(media.last(), body)
        assertEquals(1, fake.rawPrompts.size)
    }

    // R10-05: a row the feed already told and checkpointed is not told again by a late reconcile.
    @Test fun R05_aLateReconcileAfterTheFeedsCheckpointOpensNothingAndSaysNothing() {
        app.live.admission = { app.live.admitted(it) }
        val alpha = conversation("alpha")
        answered(alpha, "한-번만-말"); fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        val m = ready(phone); delegate(m)
        assertTrue(await(12_000) { m.told("Hermes accepted") == 1 })
        hangUp(phone)
        assertTrue(await { fake.heldTurns.containsKey(alpha) })
        fake.refuseGatewayUpgrades = true; fake.dropGateway()
        assertTrue("the reader gave up and told so", await(20_000) { media.size == 2 && app.live.state.value.ready && media.last().told("sent, but") > 0 })
        fake.finishHeldTurn(alpha, "own-final", finalTimestamp = 1_800_000_000.0)
        assertTrue("the connected call's history read tells it", await(15_000) { media.last().told("한-번만-말") == 1 })
        polled() // acknowledged and checkpointed by the next polls
        hangUp()
        fake.refuseGatewayUpgrades = false
        assertTrue("reconciled", await(15_000) { app.onActivityStarted(); com.rumi.hermesvoice.core.net.AcceptedTurnStore(app.localStore).pending().isEmpty() })
        polled()
        assertEquals("the same row once", 1, total("한-번만-말")); assertEquals("no second paid connection", 2, media.size); assertEquals(1, fake.rawPrompts.size)
    }

    @Test fun R02_anOrdinaryPhoneCallAcquiresTheActualResidentTypes() {
        conversation("alpha");app.live.toggle()
        val service=Robolectric.buildService(PhoneLiveVoiceService::class.java,awaitGenerationIntent()).create().startCommand(0,1).get()
        assertTrue(await(12_000){app.live.state.value.ready})
        val required=ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        assertEquals("resident role must reflect types actually admitted by Android",required,service.foregroundServiceType and required)
    }
    @Test fun R02_anOrdinaryWatchCallAcquiresPlaybackBeforeAdoptingTheResident() {
        conversation("alpha")
        app.liveWatch.receive("watch-node",JSONObject().put("v",1).put("id","control-types").put("op","start").put("probe","p").toString().toByteArray())
        val service=Robolectric.buildService(PhoneLiveVoiceService::class.java,awaitGenerationIntent()).create().startCommand(0,1).get()
        assertTrue(await(12_000){app.live.state.value.ready})
        val required=ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        assertEquals("private playback shortcut needs a genuinely held playback type",required,service.foregroundServiceType and required)
        assertEquals("Watch relay never acquires Phone microphone merely to reside",0,service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }
    @Test fun R05_aDelayedReconcileAfterMoreThan64AcknowledgedRowsStillNeverRetells() {
        app.live.admission={app.live.admitted(it)}
        val alpha=conversation("alpha")
        answered(alpha,"오래-기다린-행");fake.turnBehavior={if(it==alpha)"hold" else "start_first"}
        val m=ready(phone);delegate(m)
        assertTrue(await(12_000){m.told("Hermes accepted")==1});hangUp(phone)
        assertTrue(await{fake.heldTurns.containsKey(alpha)})
        fake.refuseGatewayUpgrades=true;fake.dropGateway()
        assertTrue("reader interruption reached the new call",await(20_000){media.size==2&&app.live.state.value.ready&&media.last().told("sent, but")>0})
        fake.finishHeldTurn(alpha,"own-final",finalTimestamp=1_800_000_000.0)
        assertTrue(await(15_000){media.last().told("오래-기다린-행")==1});polled()
        repeat(70){fake.injectFinalRow(alpha,"이후-행-$it-끝",1_800_000_001.0+it,"later-$it")}
        // 70 rows, one acknowledged after another: about 18 s on the build machine.
        assertTrue("all later exact rows acknowledged",await(60_000){(0 until 70).all{media.last().told("이후-행-$it-끝")==1}})
        polled();hangUp();fake.refuseGatewayUpgrades=false
        assertTrue("reconciled",await(15_000){app.onActivityStarted();com.rumi.hermesvoice.core.net.AcceptedTurnStore(app.localStore).pending().isEmpty()})
        polled()
        assertEquals("the old row remains deduplicated while its accepted work is unresolved",1,total("오래-기다린-행"))
        assertEquals("no duplicate paid connection",2,media.size);assertEquals(1,fake.rawPrompts.size)
    }

    // R10-11: a microphone admission refused to the opt-in leaves the reply: one output-only attempt.
    @Test fun R11_aServiceRefusingTheMicrophoneTypeDowngradesOnceToOutputOnly() {
        wakeMicRunning(); val service = resident(false)
        conversation("alpha")
        assertTrue(app.live.resumeFromIdle(null)); settle()
        assertFalse("the opt-in asked for the microphone", app.live.state.value.listenOnly)
        val intent = awaitGenerationIntent()
        refuseMicrophoneType()
        service.onStartCommand(intent, 0, 5)
        assertTrue("the call goes on: ${app.live.state.value.status}", await(12_000) { app.live.active && app.live.state.value.ready })
        assertTrue(app.live.state.value.listenOnly); assertEquals("one media", 1, media.size); assertFalse("no Live microphone", app.phoneMic.recordingOwned)
        assertFalse(shadowOf(service).isStoppedBySelf)
    }
    @Test fun R11_aRefusedServiceStartDowngradesOnceToOutputOnly() {
        wakeMicRunning(); resident(false)
        conversation("alpha")
        mockkStatic(ContextCompat::class)
        every { ContextCompat.startForegroundService(any(), any()) } throws IllegalStateException("synthetic background refusal")
        app.live.resumeFromIdle(null)
        assertTrue("the call goes on: ${app.live.state.value.status}", await(12_000) { app.live.active && app.live.state.value.ready })
        assertTrue(app.live.state.value.listenOnly); assertEquals("one media", 1, media.size); assertFalse("no Live microphone", app.phoneMic.recordingOwned)
    }
    @Test fun G_outputRefusedTooEndsTheCallWithoutAnotherTry() {
        wakeMicRunning()
        conversation("alpha")
        mockkStatic(ContextCompat::class)
        every { ContextCompat.startForegroundService(any(), any()) } throws IllegalStateException("synthetic background refusal")
        app.live.resumeFromIdle(null); settle()
        assertFalse(app.live.active); assertEquals(0, media.size); assertFalse(app.phoneMic.recordingOwned)
    }
    @Test fun G_aDeliberateTalkIsNeverDowngraded() {
        conversation("alpha")
        mockkStatic(ContextCompat::class)
        every { ContextCompat.startForegroundService(any(), any()) } throws IllegalStateException("synthetic background refusal")
        app.live.toggle(); settle()
        assertFalse(app.live.active); assertFalse(app.live.state.value.listenOnly); assertEquals(0, media.size)
    }

    // R10-06: Talk and the headset against an output-only playback.
    private fun outputOnlyPlaying(origin: VoiceOrigin) {
        app.live.admission = { app.live.admitted(it) }
        conversation("alpha")
        assertTrue(app.live.resumeFromIdle(null, origin, if (origin == watch) "watch-node" else null))
        assertTrue(await(12_000) { app.live.state.value.ready }); assertTrue(app.live.state.value.listenOnly); assertEquals(origin, app.live.state.value.origin)
    }
    private fun headsetConnected() {
        val devices = object : HeadsetDevices {
            override fun outputs() = listOf(AudioEndpoint(901, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "earbud"))
            override fun inputs() = emptyList<AudioEndpoint>()
            override fun watch(onChange: () -> Unit) = AutoCloseable { }
        }
        app.settings.useHeadset = true
        PhoneApp::class.java.getDeclaredField("headset\$delegate").apply { isAccessible = true }.set(app, lazyOf(HeadsetPolicy({ app.settings.useHeadset }, devices)))
    }
    @Test fun R06_phoneTalkDuringAWatchOutputOnlyPlaybackStartsThePhonesOwnCall() {
        outputOnlyPlaying(watch)
        assertNull("no refusal", app.manualCapture.toggle())
        assertTrue(await(12_000) { app.live.state.value.ready && app.live.state.value.origin == phone && !app.live.state.value.listenOnly })
        assertTrue("its own microphone", app.phoneMic.occupied); assertEquals(2, media.size)
    }
    @Test fun G_phoneTalkDuringAWatchCallWithItsMicrophoneIsStillRefused() {
        app.live.admission = { app.live.admitted(it) }
        conversation("alpha"); ready(watch)
        assertFalse(app.live.state.value.listenOnly)
        assertNotNull("not this call to end", app.manualCapture.toggle())
        assertEquals(watch, app.live.state.value.origin); assertTrue(app.live.active); assertFalse(app.phoneMic.occupied)
    }
    @Test fun G_talkOnTheSameDeviceEndsTheOutputOnlyPlaybackAndTheNextTalkHasTheMicrophone() {
        outputOnlyPlaying(phone)
        assertNull(app.manualCapture.toggle()); assertTrue(await { !app.live.active }); assertFalse(app.phoneMic.occupied)
        assertNull(app.manualCapture.toggle())
        assertTrue(await(12_000) { app.live.state.value.ready && !app.live.state.value.listenOnly }); assertTrue(app.phoneMic.occupied)
    }
    @Test fun R06_theHeadsetStartDuringAWatchOutputOnlyPlaybackStartsThePhonesCall() {
        headsetConnected(); outputOnlyPlaying(watch)
        assertEquals(HeadsetOutcome.STARTED, app.manualCapture.onHeadsetCommand(RecordingCommand.START))
        assertTrue(await(12_000) { app.live.state.value.ready && app.live.state.value.origin == phone && !app.live.state.value.listenOnly })
    }
    @Test fun R06_theHeadsetStartDuringOutputOnlyHereStartsADeliberateCall() {
        headsetConnected(); outputOnlyPlaying(phone)
        assertEquals(HeadsetOutcome.STARTED, app.manualCapture.onHeadsetCommand(RecordingCommand.START))
        assertTrue(await(12_000) { app.live.state.value.ready && !app.live.state.value.listenOnly }); assertTrue(app.phoneMic.occupied)
    }
    @Test fun G_theHeadsetStopEndsTheOutputOnlyPlaybackHere() {
        headsetConnected(); outputOnlyPlaying(phone)
        assertEquals(HeadsetOutcome.STOPPED, app.manualCapture.onHeadsetCommand(RecordingCommand.STOP))
        assertTrue(await { !app.live.active })
    }
    @Test fun G_aValidWakeTakesOverAnOutputOnlyPlaybackWithItsMicrophone() {
        outputOnlyPlaying(phone)
        assertTrue(app.live.start(wakeTurn = true, wakeSettingsRevision = app.settings.watchSettings().revision))
        assertTrue(await(12_000) { app.live.state.value.ready && !app.live.state.value.listenOnly }); assertTrue(app.phoneMic.occupied)
    }

    // R10-07: the app's own wake window treats an output-only playback as the speaker: a pending episode is not cancelled.
    @Test fun R07_theForegroundWakeTreatsOutputOnlyAsTheSpeaker() {
        app.live.admission = { app.live.admitted(it) }
        conversation("alpha")
        controller = Robolectric.buildActivity(MainActivity::class.java).create()
        idle(300)
        val foreground = MainActivity::class.java.getDeclaredField("phoneWake").apply { isAccessible = true }.get(controller!!.get()) as PhoneWakeController
        mockkObject(foreground.wake)
        assertTrue(app.live.resumeFromIdle(null))
        assertTrue(await(12_000) { app.live.state.value.ready }); assertTrue(app.live.state.value.listenOnly); settle()
        verify(exactly = 0) { foreground.wake.onBusy() }
        verify(atLeast = 1) { foreground.wake.onPlaybackBusy() }
    }

    // R10-12: an output-only Watch-origin call does not claim the Watch's microphone.
    @Test fun R12_aWatchOutputOnlyNotificationClaimsNoMicrophone() {
        conversation("alpha")
        assertTrue(app.live.resumeFromIdle(null, watch, "watch-node"))
        Robolectric.buildService(PhoneLiveVoiceService::class.java, awaitGenerationIntent()).create().startCommand(0, 1)
        assertTrue(app.live.state.value.listenOnly)
        assertFalse(text(notification()), text(notification()).contains("Watch microphone"))
    }
}
