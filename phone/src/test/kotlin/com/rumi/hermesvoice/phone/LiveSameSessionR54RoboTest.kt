package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.ServiceCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * A session's reply does not wait for any task's completion, and a whole reply is played. Also what the Live service's foreground state grants for audio focus. Real controller, follow, history projection and service
 * over a socket to the dashboard double. Simulated: the producer's rows, the provider peer, the routing agent, OS admission and the Data Layer. Nothing here shows a device, a provider or audibility.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveSameSessionR54RoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val output: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
        private var ids = 0
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean {
            sends += json
            val j = JSONObject(json); val type = j.optString("type")
            if (type.endsWith(".append")) event?.invoke(JSONObject().put("type", type.removeSuffix(".append") + ".appended").put("event_id", "ack-" + j.getString("event_id")).put("client_event_id", j.getString("event_id")).toString())
            speakTestReport(j) { raw ->
                output += JSONObject(raw).getString("delta")
                event?.invoke(raw)
            }
            return true
        }
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        fun user(text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1)
            .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun told(words: String) = synchronized(sends) {
            sends.map { JSONObject(it) }.count { it.optString("type") == "session.commentary.append" && it.getString("content").contains(words) }
        }
        fun spoken(words: String) = synchronized(output) { output.count { it.contains(words) } }
        fun exactReadRequested(words: String) = synchronized(sends) {
            sends.map { JSONObject(it) }.any {
                it.optString("type") == "session.instructions.append" &&
                    it.optString("content").startsWith("Read the following exactly") && it.optString("content").contains(words)
            }
        }
    }
    private val media = ArrayList<Media>()
    private val phone = VoiceOrigin.PHONE
    private val watch = VoiceOrigin.WATCH
    private val decisions = ArrayDeque<(String) -> String>()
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
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        fake.liveRouter = { prompt -> (synchronized(decisions) { decisions.removeFirstOrNull() } ?: error("no scripted decision"))(ref(prompt)) }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
        val messages = mockk<MessageClient>(); every { messages.sendMessage(any(), any(), any()) } returns Tasks.forResult(1)
        every { Wearable.getMessageClient(any<Context>()) } returns messages
    }
    @After fun tearDown() { fake.turnBehavior = { "start_first" }; ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 34); app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); baseTearDown() }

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
    /** Accepted by Hermes, and its completion held: the work is out for as long as the test says. */
    private fun heldWork(alpha: String, origin: VoiceOrigin, answer: String, notice: String, completionUid: String? = null): Media {
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete(answer).let { (kind, payload) ->
            kind to payload.apply { completionUid?.let { put("message_uid", it) } }
        }) }
        val m = ready(origin)
        synchronized(decisions) { decisions.add(route("alpha", "일을 해 줘 $notice")) }
        m.user("alpha 에 부탁해 $notice"); m.delegate(notice)
        assertTrue("accepted", await(12_000) { m.told("Hermes accepted") > 0 })
        return m
    }
    private fun held(id: String) { fake.turnBehavior = { if (it == id) "hold" else "start_first" } }
    private fun woken(count: Int) = assertTrue("Live was reopened: ${media.size} connections", await(15_000) { media.size == count && app.live.state.value.ready })
    private fun total(words: String) = media.sumOf { it.told(words) }
    private fun polled() { await(5_000) { false } }
    /** The session gained a final row, read by the app's own look at the session: no completion event, so no work is released by it. */
    private fun rowRead(id: String, text: String): String {
        val rowUid = "row-${++uid}"
        fake.injectFinalRow(id, text, 1_800_000_000.0, rowUid)
        app.onActivityStarted()
        return rowUid
    }
    private fun finishNext(id: String, completionUid: String? = null) { assertTrue(await { fake.heldTurns.containsKey(id) }); fake.finishHeldTurn(id, completionUid ?: "own-${++uid}", finalTimestamp = 1_800_000_000.0) }

    private fun exactReportSpoken(session: String, uid: String, words: String): Boolean {
        val identity = app.outputHandoff.identity(app.liveBodyScope(), session, null, uid)
        return total(words) == 1 && media.sumOf { it.spoken(words) } == 1 && app.outputHandoff.told(identity)
    }

    private fun bothOut(first: VoiceOrigin, second: VoiceOrigin, earlyHangup: Boolean = false) {
        val alpha = conversation("alpha"); held(alpha)
        heldWork(alpha, first, "첫-작업-답", "d1", completionUid = "first-own-uid"); hangUp(first)
        heldWork(alpha, second, "둘째-작업-답", "d2", completionUid = "second-own-uid"); hangUp(second)
        assertEquals("both sent", 2, fake.rawPrompts.size)
        val rowUid = rowRead(alpha, "세션-새-답")
        woken(3)
        assertEquals("the device that delegated last", second, app.live.state.value.origin)
        // Settle these two reports before exercising the second UID's hangup
        // ordering, so an earlier retry cannot mask the in95d reproduction.
        assertTrue("told with both works still out", await(12_000) { media.last().told("세션-새-답") == 1 && exactReportSpoken(alpha, rowUid, "세션-새-답") })
        assertTrue(fake.heldTurns.containsKey(alpha))
        hangUp()
        polled(); assertEquals("no other device plays it", 3, media.size); assertEquals(1, total("세션-새-답"))
        finishNext(alpha, "first-own-uid"); assertTrue("the first work's own answer", await(15_000) { exactReportSpoken(alpha, "first-own-uid", "첫-작업-답") && app.live.state.value.ready }); hangUp()
        finishNext(alpha, "second-own-uid")
        assertTrue("the second work's own answer", await(15_000) {
            app.live.state.value.ready && if (earlyHangup) {
                // End as soon as the undelimited delta is observed, inside the quiet interval.
                total("둘째-작업-답") == 1 && media.sumOf { it.spoken("둘째-작업-답") } == 1 &&
                    app.live.state.value.output.contains("둘째-작업-답")
            } else exactReportSpoken(alpha, "second-own-uid", "둘째-작업-답")
        })
        hangUp()
        polled()
        assertEquals("session-new exact row", 1, total("세션-새-답")); assertEquals("first exact UID", 1, total("첫-작업-답")); assertEquals("second exact UID", 1, total("둘째-작업-답"))
        assertTrue("the session-new row was spoken once", exactReportSpoken(alpha, rowUid, "세션-새-답"))
        assertTrue("the first exact UID was spoken once", exactReportSpoken(alpha, "first-own-uid", "첫-작업-답"))
        assertTrue("the second exact UID was spoken once", exactReportSpoken(alpha, "second-own-uid", "둘째-작업-답"))
        for (words in listOf("세션-새-답", "첫-작업-답", "둘째-작업-답")) {
            assertFalse("no unnecessary exact read of $words", media.any { it.exactReadRequested(words) })
        }
        assertTrue(app.getSystemService(NotificationManager::class.java).activeNotifications.none {
            it.tag?.contains("-unplayed-") == true
        })
        assertEquals("never resent", 2, fake.rawPrompts.size)
    }
    @Test fun X1_aReplyDoesNotWaitForAnyWorkPhoneThenWatchBeforeQuiet() = bothOut(phone, watch, earlyHangup = true)
    @Test fun X1_aReplyDoesNotWaitForAnyWorkPhoneThenWatch() = bothOut(phone, watch)
    @Test fun X1_aReplyDoesNotWaitForAnyWorkWatchThenPhone() = bothOut(watch, phone)
    @Test fun X2_aConnectedCallHearsItsSessionWhileAnotherDevicesWorkIsOut() {
        val alpha = conversation("alpha"); held(alpha)
        heldWork(alpha, watch, "워치-작업-답", "d1"); hangUp(watch)
        val m = heldWork(alpha, phone, "폰-작업-답", "d2")
        rowRead(alpha, "연결-중-새-답")
        assertTrue("on the call that is up", await(12_000) { m.told("연결-중-새-답") == 1 })
        assertEquals("no other connection", 2, media.size); assertEquals(phone, app.live.state.value.origin)
    }
    @Test fun X3_aLongLaterReplyIsPlayedWholeNotItsLastWords() {
        val alpha = conversation("alpha"); held(alpha)
        // R146 R1: the short completion and its committed row carry one explicit identity, as every other completion in this double does.
        heldWork(alpha, phone, "짧은-답", "d1", completionUid = "short-own-uid"); finishNext(alpha, "short-own-uid"); assertTrue(await(12_000) { media.last().told("짧은-답") == 1 })
        hangUp()
        val body = "맨-앞-말 " + "가운데 말이 길게 이어집니다. ".repeat(200) + "맨-뒤-말"
        rowRead(alpha, body)
        woken(2)
        assertTrue("the start of the reply is played", await(12_000) { media.last().told("맨-앞-말") == 1 })
        assertTrue("and its end", await(12_000) { media.last().sends.any { it.contains("맨-뒤-말") } })
        polled(); assertEquals("the short answer once, by its exact identity", 1, total("짧은-답"))
    }
    /** R146 R1 control: the documented lossless policy (locateRow, LiveSessionContext.ownFinal). A completion without message_uid and a committed
     *  row with its own uid share no exact identity, so both observations are told; neither is matched by text or time, dropped or resent. */
    @Test fun G03_controlAnIdLessCompletionBesideItsOwnUidRowIsToldAsTwoObservations() {
        val alpha = conversation("alpha"); held(alpha)
        heldWork(alpha, phone, "아이디-없는-답", "d1"); finishNext(alpha, "row-own-uid")
        var lastSample: Int? = null
        assertTrue("an ID-less completion and its uid row are both told", await(15_000) { total("아이디-없는-답").also { lastSample = it } == 2 })
        polled(); assertEquals("and no more (last sample $lastSample)", 2, total("아이디-없는-답")); assertEquals("never resent", 1, fake.rawPrompts.size)
    }
    private fun equalRows(order: (String) -> Unit) {
        val alpha = conversation("alpha"); held(alpha)
        heldWork(alpha, phone, "같은-말", "d1", completionUid = "own-rowless"); hangUp()
        order(alpha)
        val message = "two rows, two plays: ${total("같은-말")}"
        var lastSample: Int? = null
        val matched = await(15_000) { total("같은-말").also { lastSample = it } == 2 }
        if (!matched) println("R37_EQUAL_ROWS_FAILURE last_sample=$lastSample (test-local non-atomic packet count; original predicate/deadline)")
        assertTrue(message, matched)
        polled(); assertEquals("and no more", 2, total("같은-말")); assertEquals(1, fake.rawPrompts.size)
    }
    @Test fun G01_controlARowlessCompletionBesideAnEqualRowToldFirst() = equalRows { alpha ->
        rowRead(alpha, "같은-말"); woken(2); assertTrue(await(12_000) { total("같은-말") == 1 }); fake.finishHeldTurn(alpha, "own-rowless", finalTimestamp = 1_800_000_000.0)
    }
    @Test fun G01_controlARowlessCompletionBeforeAnEqualRow() = equalRows { alpha ->
        fake.finishHeldTurn(alpha, "own-rowless", finalTimestamp = 1_800_000_000.0); woken(2); assertTrue(await(12_000) { total("같은-말") == 1 }); rowRead(alpha, "같은-말")
    }
    @Test fun G01_controlARowlessCompletionWithAnUnreadEqualRowBesideIt() = equalRows { alpha ->
        fake.injectFinalRow(alpha, "같은-말", 1_800_000_000.0, "unread"); fake.finishHeldTurn(alpha, "own-rowless", finalTimestamp = 1_800_000_000.0)
    }

    // What the Live service's foreground state grants for audio focus on Android 15. Controls: the service publishes itself only after the platform accepted it.
    private fun focusEligible(): Boolean = PhoneApp::class.java.getDeclaredMethod("playbackFocusEligible").apply { isAccessible = true }.invoke(app) as Boolean
    private fun android15() = ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 35)
    @Test fun G02_controlACreatedLiveServiceGrantsNoFocus() {
        android15()
        Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, false)).create()
        assertFalse(focusEligible())
    }
    @Test fun G02_controlAStartForegroundThePlatformRefusedGrantsNoFocus() {
        android15(); mockkStatic(ServiceCompat::class)
        every { ServiceCompat.startForeground(any(), any(), any(), any()) } throws SecurityException("synthetic refusal")
        Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, false)).create().startCommand(0, 1)
        assertFalse(focusEligible())
    }
    @Test fun G02_controlAnAdmittedResidentGrantsFocusUntilItFinishes() {
        android15()
        val service = Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, false)).create().startCommand(0, 1).get()
        assertTrue(focusEligible())
        service.finish(); assertFalse(focusEligible())
    }
    @Test fun G02_controlADestroyedServiceGrantsNoFocus() {
        android15()
        val controller = Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, false)).create().startCommand(0, 1)
        assertTrue(focusEligible())
        controller.destroy(); assertFalse(focusEligible())
    }
}
