package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.sessions.AppSources
import com.rumi.hermesvoice.core.sessions.ReceivedConversations
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.*
import io.mockk.*
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * C138 (review137 F1/F2, owner126 N01-N03, owner127): the application-owned recovery against the dashboard contract double, timed by real
 * elapsed time (the product's own 5 s tick and its delays are not edited), with every HTTP body measured where the app's own client
 * consumes it. Replies are taken into custody through the product's own path (a typed request's final event, its canonical row address,
 * the reply alerts' canonical intake). Synthetic data only; no provider media, no device.
 * - O01: awaited reply addresses the server's history shows hidden or as a tool step, and one it never returns, do not keep a ten-minute
 *   idle Live resident reading conversations every tick: the N03 data bound holds; a genuinely new reply still arrives and is alerted soon.
 * - O02: a final whose events are lost across a gateway reconnect (the replay no longer holds them) is durably received and alerted within
 *   two ticks of the reconnect, while the background loop had been idling for minutes.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34])
class RecoveryOwedWakeC138RoboTest : PhoneRoboBase() {
    /** A precondition of the scenario that did not hold: a setup failure, never a behavioural result. */
    class C138Setup(message: String) : IllegalStateException(message)

    private data class Rx(val route: String, val path: String, val bytes: Long)
    private val served = CopyOnWriteArrayList<Rx>()
    private val consumed = CopyOnWriteArrayList<Rx>()
    private val failed = CopyOnWriteArrayList<String>()
    private val captures = CopyOnWriteArrayList<Pair<String, Long?>>()
    private lateinit var original: Dispatcher
    private lateinit var http: okhttp3.OkHttpClient
    private var resident: PhoneLiveVoiceService? = null
    private var clockReady = false
    private var uptimeBase = 0L
    private var realBase = 0L

    /** PAUSED Robolectric: the looper clock mirrors elapsed wall time 1:1 (as the C130 fixture); product clocks are not injected. */
    override fun pump() {
        val main = shadowOf(android.os.Looper.getMainLooper())
        if (!clockReady) { main.idle(); return }
        val target = uptimeBase + (System.nanoTime() - realBase) / 1_000_000L
        val advance = target - android.os.SystemClock.uptimeMillis()
        if (advance > 0) main.idleFor(java.time.Duration.ofMillis(advance)) else main.idle()
    }

    private fun route(path: String): String = when {
        path == "/api/sessions" -> "list"
        path.startsWith("/api/sessions/") && path.endsWith("/messages") -> "history"
        path.startsWith("/api/sessions/") -> "detail"
        path == "/api/audio/voice-live/session" -> "provider"
        else -> "other"
    }

    @Before fun setup() {
        baseSetUp()
        uptimeBase = android.os.SystemClock.uptimeMillis(); realBase = System.nanoTime(); clockReady = true
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_MOBILE, 0, true, true))
        if (!cm.isActiveNetworkMetered) throw C138Setup("fixture network is not actually metered")
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        // The app's own HTTP client, measured at its body consumer; nothing of the graph, product or protocol is replaced.
        http = app.http
        val measured = http.newBuilder().eventListenerFactory {
            object : EventListener() {
                override fun responseBodyEnd(call: Call, byteCount: Long) { val u = call.request().url; consumed += Rx(route(u.encodedPath), u.encodedPath, byteCount) }
                override fun callFailed(call: Call, ioe: IOException) { failed += call.request().url.encodedPath }
            }
        }.build()
        mockkObject(http)
        every { http.newCall(any()) } answers { measured.newCall(firstArg()) }
        original = fake.server.dispatcher
        fake.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response = original.dispatch(request); val url = request.requestUrl ?: return response
                served += Rx(route(url.encodedPath), url.encodedPath, response.getBody()?.clone()?.readByteArray()?.size?.toLong() ?: 0L)
                return response
            }
        }
        // Live is on (its resident keeps the recovery loop running in the background); no call, so no media may ever be made.
        app.live.transportFactory = { throw C138Setup("no provider media may be opened") }
        app.live.watchTransportFactory = { _, _ -> throw C138Setup("no provider media may be opened") }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
    }

    @After fun cleanup() {
        try { fake.beforeResumeReply = null; closeFixture130(app) { pump() } } finally {
            fake.server.dispatcher = original
            unmockkObject(http)
            baseTearDown()
        }
    }

    private fun until(why: String, ms: Long = 20_000, done: () -> Boolean) { if (!await(ms, done)) throw C138Setup(why) }
    private fun reconcile() = runBlocking { withTimeout(60_000) { app.finalRecovery.reconcile() } }
    private fun realInterval(ms: Long) { val end = System.nanoTime() + ms * 1_000_000; while (System.nanoTime() < end) { pump(); Thread.sleep(25) } }
    private fun idleRuns(): Int = FinalRecovery::class.java.getDeclaredField("idleRuns").also { it.isAccessible = true }.getInt(app.finalRecovery)
    private fun cold() = ReceivedConversations(app.localStore) { app.bodyScope() }
    private fun alerted(identity: String) = app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.replyIdentity == identity && it.id == ReplyAlertNotifier.NOTIFICATION_ID }
    private fun history(items: List<Rx>, id: String? = null) = items.filter { it.route == "history" && (id == null || it.path == "/api/sessions/$id/messages") }

    private fun cohort(n: Int, pad: Int = 256): List<String> = (0 until n).map { i ->
        fake.addStoredSession(AppSources.CONVERSATION, "c138 cohort $i", false) { emptyList() }.also { id -> repeat(49) { j -> fake.injectRow(id, "user", "cohort-$i-$j|" + "x".repeat(pad)) } }
    }
    private fun owned(alias: String, pad: Int = 256): String = conversation(alias).also { id -> repeat(49) { j -> fake.injectRow(id, "user", "$alias-$j|" + "x".repeat(pad)) } }
    private fun warm(ids: List<String>): List<Rx> {
        runBlocking { app.wiring().core.sessions.listConversations(false) }; reconcile()
        if (ids.any { app.received.cursor(it) == null }) throw C138Setup("warm cohort incomplete")
        val warm = history(consumed)
        if (warm.size < ids.size || warm.sumOf { it.bytes } == 0L) throw C138Setup("the app's own HTTP body consumer did not see the warm reads")
        return warm
    }
    /** Every canonical final the reply alerts take into custody, through the product's own intake (recorded, then handed on unchanged). */
    private fun observeCaptures() {
        val intake = app.replyAlerts.canonicalFinal ?: throw C138Setup("no canonical final intake")
        app.replyAlerts.canonicalFinal = { reply -> intake(reply).also { saved -> if (saved) captures += reply.storedSessionId to reply.canonicalRowId } }
    }
    /** A typed request whose final event names [address] as its canonical row (the server's persisted turn). */
    private fun script(id: String, uid: String, text: String, address: () -> Long) {
        fake.scripts[id] = { listOf(FakeHermesDashboard.complete(text).let { (kind, payload) ->
            kind to payload.put("message_uid", uid).put("persisted_turn", JSONObject().put("final_assistant_row_id", address()).put("complete", true)) }) }
    }
    private fun residentServices(): PhoneLiveVoiceService {
        val intents = ArrayList<Intent>(); var next = shadowOf(app).nextStartedService
        while (next != null) { intents += next; next = shadowOf(app).nextStartedService }
        val intent = intents.firstOrNull { it.component?.className == PhoneLiveVoiceService::class.java.name } ?: throw C138Setup("resident service was not requested")
        return Robolectric.buildService(PhoneLiveVoiceService::class.java, intent).create().startCommand(0, 1).get()
    }
    private fun log(name: String, items: List<Rx>, server: List<Rx>) =
        println("C138_TRAFFIC $name consumed_routes=${items.groupingBy { it.route }.eachCount()} consumed_bytes=${items.sumOf { it.bytes }} fixture_routes=${server.groupingBy { it.route }.eachCount()} failed_calls=${failed.size}")

    @Test fun O01_unresolvedHiddenOrNonReceivedCaptureKeepsTheTenMinuteIdleDataBoundAndANewReplyStillArrives() {
        val hidden = owned("c138-hidden"); val tool = owned("c138-tool"); val absent = owned("c138-absent"); val control = owned("c138-control")
        // The server's history holds the addressed rows as its own internal row and as a tool step; the third address it never returns.
        fake.injectRow(hidden, "assistant", "c138 internal delivery summary", hiddenKind = true)
        val hiddenRow = fake.rows.getValue(hidden).messages.last().getLong("id")
        fake.injectRow(tool, "assistant", "c138 calling a tool")
        val toolRow = fake.rows.getValue(tool).messages.last().also { it.put("finish_reason", "tool_calls").put("tool_calls", JSONArray().put(JSONObject().put("id", "c138-call").put("type", "function"))) }.getLong("id")
        val absentRow = 9_999L
        // One reconcile run reads at most 100 conversations: the N03 cohort size, with the four owned ones among them.
        val ids = cohort(96) + listOf(hidden, tool, absent, control)
        val warm = warm(ids)
        observeCaptures()
        script(hidden, "c138-hidden-final", "c138 hidden-addressed answer") { hiddenRow }
        script(tool, "c138-tool-final", "c138 tool-addressed answer") { toolRow }
        script(absent, "c138-absent-final", "c138 absent-addressed answer") { absentRow }
        for (t in listOf(hidden, tool, absent)) {
            val result = runBlocking { withTimeout(60_000) { app.wiring().core.chat.send(t, "c138 ask $t") } }
            if (result !is ChatSendResult.Replied) throw C138Setup("the typed request was not answered: $result")
        }
        until("the three canonical addresses were taken into custody") {
            captures.containsAll(listOf(hidden to hiddenRow, tool to toolRow, absent to absentRow))
        }
        reconcile() // a completed run after custody, before the measured interval
        app.onActivityStarted(); settle()
        resident = residentServices()
        app.onActivityStopped(); settle()
        if (resident?.resident != true || app.activityVisible) throw C138Setup("not a real cold resident-only interval")
        val start = consumed.size; val serverStart = served.size; val revision = app.finalRecovery.revision.value
        realInterval(600_000) // actual elapsed 10 min; the product's 5 s loop is untouched
        reconcile()
        val actual = consumed.drop(start); val server = served.drop(serverStart); log("owed600s", actual, server)
        if (app.finalRecovery.revision.value <= revision || server.none { it.route == "list" }) throw C138Setup("resident recovery did not genuinely keep running")
        if (failed.isNotEmpty()) throw C138Setup("HTTP transport failed; not an efficiency result")
        assertTrue("resident preserved", resident?.resident == true)
        assertTrue("Live ON unchanged", app.settings.watchSettings().let { it.phoneLiveEnabled && it.watchLiveEnabled })
        assertTrue("at most one additional full-cohort history pass over idle 10 min, actual=${history(actual).size}", history(actual).size <= 100)
        assertTrue("consumed history payload at most one warm pass", history(actual).sumOf { it.bytes } <= warm.sumOf { it.bytes })
        assertTrue("the never-returned address is re-read on a bounded schedule, actual=${history(actual, absent).size}", history(actual, absent).size <= 12)
        assertTrue("addresses the server shows hidden or as a tool step are no longer awaited", app.received.expected(hidden).isEmpty() && app.received.expected(tool).isEmpty())
        assertEquals("an address the server never returned is not silently dropped", setOf(absentRow), app.received.expected(absent))
        assertEquals("resident itself never creates paid media", 0, served.count { it.route == "provider" })
        // Positive control: a genuinely new reply after the long idle interval is durably received and alerted soon.
        val uid = "c138-control-final"; val words = "c138 genuinely new reply after the idle interval"
        script(control, uid, words) { fake.rows.getValue(control).messages.size + 1L }
        val replied = runBlocking { withTimeout(60_000) { app.wiring().core.chat.send(control, "c138 control ask") } }
        if (replied !is ChatSendResult.Replied || replied.rowId == null) throw C138Setup("the control request was not answered with its row: $replied")
        val identity = ReceivedConversations.identity(app.bodyScope()!!, control, replied.rowId!!, uid)
        assertTrue("a genuinely new reply is durably received and alerted within two ticks", await(2 * FinalRecovery.TICK_MS + 5_000) {
            cold().canonicalRow(control, replied.rowId!!)?.let { it.optBoolean("final") && it.optBoolean("phone") } == true && alerted(identity)
        })
        assertEquals("nothing was submitted again", 4, fake.rawPrompts.size)
    }

    @Test fun O02_aFinalLostAcrossAGatewayReconnectIsReceivedAndAlertedWithinTwoTicks() {
        val target = owned("c138-alpha", pad = 64)
        val ids = cohort(20, pad = 64) + target
        warm(ids)
        val uid = "c138-lost-final"; val words = "c138 final whose events were lost across the reconnect"
        fake.turnBehavior = { if (it == target) "hold" else "start_first" }
        val finalRow = AtomicLong(-1)
        script(target, uid, words) { (fake.rows.getValue(target).messages.size + 1L).also { finalRow.set(it) } }
        app.onActivityStarted(); settle()
        resident = residentServices()
        val result = AtomicReference<ChatSendResult?>()
        app.appScope.launch { result.set(app.wiring().core.chat.send(target, "c138 please finish later")) }
        until("the request is accepted and its turn is still running") { fake.heldTurns.containsKey(target) }
        // In front of the user, nothing new arrives: the runs count themselves idle.
        realInterval(40_000)
        // Counted from the stop itself: the loop's next run is due within a tick of it, and that can be while the app settles.
        app.onActivityStopped(); var lists = served.count { it.route == "list" }; settle()
        if (resident?.resident != true || app.activityVisible) throw C138Setup("not a resident-only background interval")
        until("the first background run", 20_000) { served.count { it.route == "list" } > lists }
        // A whole tick without a run: the loop is in its idle wait, and the run seen above was not a last one from the foreground.
        val quietBy = System.nanoTime() + 30_000 * 1_000_000L
        do {
            if (System.nanoTime() > quietBy) throw C138Setup("the background loop still runs every tick")
            lists = served.count { it.route == "list" }; realInterval(FinalRecovery.TICK_MS + 1_000)
        } while (served.count { it.route == "list" } > lists)
        if (idleRuns() < 6) throw C138Setup("the background loop is not in its long idle wait: idleRuns=${idleRuns()}")
        // The adversary: when the request's own reattach resumes the session, the turn finishes on the server (its row is committed) while
        // the new socket has no subscriber yet, and the server's replay no longer holds those events.
        val lostAt = AtomicLong(0); val armed = AtomicBoolean(true)
        fake.beforeResumeReply = { r ->
            if (r.optString("stored_session_id") == target && armed.compareAndSet(true, false)) {
                fake.finishHeldTurn(target, finalUid = uid, finalTimestamp = 1_800_000_100.0)
                fake.evictRing(r.optString("session_id"))
                lostAt.set(System.nanoTime())
            }
        }
        val resumes = fake.rpcLog.count { it.optString("method") == "session.resume" }
        fake.dropGateway()
        until("the request's own reconnect and resume did not occur", 30_000) { lostAt.get() != 0L && fake.rpcLog.count { it.optString("method") == "session.resume" } > resumes }
        until("the request's wait did not end", 30_000) { result.get() != null }
        if (result.get() is ChatSendResult.Replied) throw C138Setup("the final event was not lost: ${result.get()}")
        val row = finalRow.get().takeIf { it > 0 } ?: throw C138Setup("the final row address is unknown")
        if (fake.rows.getValue(target).messages.none { it.optString("message_uid") == uid }) throw C138Setup("the server did not commit the final row")
        val identity = ReceivedConversations.identity(app.bodyScope()!!, target, row, uid)
        val stable = app.sessionListScope() ?: throw C138Setup("stable scope missing")
        val deadline = lostAt.get() + (2 * FinalRecovery.TICK_MS + 2_500) * 1_000_000
        var received = false
        while (System.nanoTime() < deadline && !received) {
            pump(); Thread.sleep(25)
            received = cold().canonicalRow(target, row)?.let { it.optBoolean("final") && it.optBoolean("phone") } == true && alerted(identity) &&
                app.messageArchive.window(stable, target, Long.MAX_VALUE, 50)?.messages?.any { it.messageUid == uid && it.text == words } == true
        }
        log("reconnect-lost-final", consumed, served)
        assertTrue("the lost final is durably received and alerted within two ticks of the reconnect", received)
        assertEquals("no automatic resubmission", 1, fake.rawPrompts.count { it.first == target })
        assertTrue("resident kept", resident?.resident == true)
        assertEquals("no paid media", 0, served.count { it.route == "provider" })
    }
}
