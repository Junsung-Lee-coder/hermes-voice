package com.rumi.hermesvoice.phone

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceController
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.Collections
import kotlinx.coroutines.launch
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
 * The resident as the normal operating condition, and the account leaving it. A fresh process is stood in for by re-running the real Application.onCreate with the saved settings and account, a new
 * controller where debts must be restored and no Live service running; a null intent stands for Android's sticky restart. Simulated: OS answers, the provider peer, the routing agent and the Data Layer.
 * This shows the app's own requests and words, not that any device keeps the process alive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class R22ResidentRestoreRoboTest : PhoneRoboBase() {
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
        fun told(words: String) = sends.map { JSONObject(it) }.filter { it.optString("type") == "session.commentary.append" }.count { it.getString("content").contains(words) }
    }
    private val media = ArrayList<Media>()
    private val intents = ArrayList<Intent>()
    private val published: MutableList<Pair<String, JSONObject>> = Collections.synchronizedList(mutableListOf())
    private fun ref(prompt: String) = Regex("(?m)^reference: (\\S+)$").find(prompt)?.groupValues?.get(1).orEmpty()
    private fun wire(c: PhoneLiveVoiceController) {
        c.transportFactory = { Media().also { media += it } }
        c.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
    }
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        wire(app.live)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true, liveIdleSeconds = 60))
        val data = mockk<DataClient>(relaxed = true)
        every { data.putDataItem(any<PutDataRequest>()) } answers {
            val request = firstArg<PutDataRequest>()
            runCatching { published += request.uri.path.orEmpty() to JSONObject(DataMap.fromByteArray(request.data!!).getString("json")!!) }
            Tasks.forResult(mockk<DataItem>(relaxed = true))
        }
        every { Wearable.getDataClient(any<Context>()) } returns data
        drain(); intents.clear()
    }
    @After fun tearDown() { fake.turnBehavior = { "start_first" }; runCatching { app.live.end() }; settle(); PhoneLiveVoiceService.running?.finish(); baseTearDown() }
    private fun drain() { var next = shadowOf(app).nextStartedService; while (next != null) { intents += next; next = shadowOf(app).nextStartedService } }
    private fun residentIntent(): Intent? { drain(); return intents.firstOrNull { it.component?.className == PhoneLiveVoiceService::class.java.name && it.action?.endsWith("LIVE_RESIDENT") == true }?.also { intents -= it } }
    private fun resident(microphone: Boolean = false) = Robolectric.buildService(PhoneLiveVoiceService::class.java, PhoneLiveVoiceService.resident(app, microphone)).create().startCommand(0, 1).get()
    private fun service() = Robolectric.buildService(PhoneLiveVoiceService::class.java).create().get()
    private fun becomeLive(c: PhoneLiveVoiceController) { for (f in PhoneApp::class.java.declaredFields) if (f.name == "liveLazy" || f.name == "live\$delegate") { f.isAccessible = true; f.set(app, lazyOf(c)) } }
    private fun recover() { val done = java.util.concurrent.atomic.AtomicBoolean(false); app.appScope.launch { try { app.finalRecovery.reconcile() } finally { done.set(true) } }; await { done.get() } }

    // R22-03: a process created with Live on asks for the resident, without a microphone while hidden, and starts no call.
    @Test fun R2203_aNewProcessWithLiveOnAsksForTheNonMicrophoneResident() {
        app.onCreate(); settle()
        val intent = residentIntent()
        assertNotNull("a new process with Live on asks for the resident", intent)
        assertFalse("hidden: no microphone type", intent!!.getBooleanExtra("microphone", true))
        assertFalse("no call", app.live.active); assertEquals("no paid connection", 0, media.size); assertFalse(app.phoneMic.occupied)
    }
    @Test fun R2203_aRefusalInANewProcessIsSaidNotHidden() {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.startForegroundService(any(), any()) } throws IllegalStateException("synthetic background refusal")
        app.onCreate()
        assertTrue("stated: ${app.live.state.value.status}", await { app.live.state.value.status.contains("notification service") })
        assertNull(PhoneLiveVoiceService.running); assertEquals(0, media.size)
    }
    private fun refusedInANewProcess() {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.startForegroundService(any(), any()) } throws IllegalStateException("synthetic background refusal")
        app.onCreate()
        assertTrue("stated: ${app.live.state.value.status}", await { app.live.state.value.status.contains("notification service") })
        unmockkStatic(ContextCompat::class); drain(); intents.clear()
    }
    /** Seen on a phone with v100: refused in Application.onCreate, allowed 0.7 s later. */
    @Test fun aRefusalEndsWhenTheRetryBringsTheResidentUp() {
        refusedInANewProcess()
        app.live.syncResident(); settle()
        val retry = residentIntent()
        assertNotNull("asked again", retry)
        assertTrue("asking alone is not a start", app.live.state.value.status.contains("notification service"))
        val service = Robolectric.buildService(PhoneLiveVoiceService::class.java, retry!!).create().startCommand(0, 1).get()
        assertTrue(service.resident)
        assertEquals("", app.live.state.value.status)
    }
    @Test fun aRefusalEndsWhenLiveIsSwitchedOff() {
        refusedInANewProcess()
        app.settings.saveWatchSettings(WatchSettings(liveIdleSeconds = 60))
        app.live.settingsChanged(); settle()
        assertEquals("", app.live.state.value.status)
    }
    @Test fun aResidentStartLeavesOtherWordsAlone() {
        val words = "Wake request is too long; open Live and restate the full request"
        app.live.continuationPending(words)
        assertTrue(resident().resident); app.live.syncResident(); settle()
        assertEquals(words, app.live.state.value.status)
    }
    @Test fun G_aNewProcessWithLiveOffAsksForNothing() {
        app.settings.saveWatchSettings(WatchSettings(liveIdleSeconds = 60))
        app.onCreate(); settle()
        assertNull(residentIntent()); assertEquals(0, media.size)
    }
    @Test fun G_aNewProcessSignedOutAsksForNothing() {
        app.tokens.clear()
        app.onCreate(); settle()
        assertNull(residentIntent()); assertEquals(0, media.size)
    }
    @Test fun R2203_aNewProcessRestoresItsReturnAndAReplyReopensLiveWithNoResend() {
        val alpha = conversation("alpha"); fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("alpha-done")) }; fake.turnBehavior = { if (it == alpha) "hold" else "start_first" }
        fake.liveRouter = { prompt -> JSONObject().put("ref", ref(prompt)).put("action", "route").put("destination", "alpha").put("request", "회의록을 요약해 줘").toString() }
        app.live.admission = { app.live.admitted(it) }
        app.live.toggle()
        assertTrue(await(12_000) { app.live.state.value.ready })
        val m = media.last()
        m.user("alpha 에 회의록 요약 부탁해"); m.delegate("d1")
        assertTrue(await(12_000) { m.told("accepted") == 1 })
        app.live.toggle()
        assertTrue(await { !app.live.active })
        val saved = app.localStore.getString("live_returns_v1")!!
        // The old process goes: its follow and feed go with it, and what it saved stays.
        app.live.end(); settle()
        val c = PhoneLiveVoiceController(app); wire(c); c.admission = { c.admitted(it) }
        app.localStore.putString("live_returns_v1", saved)
        becomeLive(c); drain(); intents.clear()
        app.onCreate(); settle()
        val intent = residentIntent()
        assertNotNull("the new process asks for its resident", intent)
        Robolectric.buildService(PhoneLiveVoiceService::class.java, intent).create().startCommand(0, 1)
        fake.injectFinalRow(alpha, "재시작-뒤-답", 1_800_000_000.0, "restart-row")
        assertTrue("the restored return reopens Live: ${media.size}", await(20_000) { media.size == 2 && media.last().told("재시작-뒤-답") == 1 })
        assertEquals("nothing resent", 1, fake.rawPrompts.size)
    }
    @Test fun R2203_theResidentRoleAsksAndroidToRestartIt() {
        val s = service()
        assertEquals(Service.START_STICKY, s.onStartCommand(PhoneLiveVoiceService.resident(app, false), 0, 1))
    }
    @Test fun R2203_aStickyRestartWithLiveOnBecomesTheNonMicrophoneResident() {
        val s = service()
        s.onStartCommand(null, 0, 1); settle()
        assertTrue("restarted without an intent, the resident role comes back", s.resident)
        assertFalse("with no microphone type", s.microphoneHeld)
        assertSame(s, PhoneLiveVoiceService.running); assertFalse(shadowOf(s).isStoppedBySelf); assertEquals(0, media.size)
    }
    @Test fun G_aStickyRestartWithLiveOffStopsItself() {
        app.settings.saveWatchSettings(WatchSettings(liveIdleSeconds = 60))
        val s = service()
        assertEquals(Service.START_NOT_STICKY, s.onStartCommand(null, 0, 1)); settle()
        assertFalse(s.resident); assertTrue(shadowOf(s).isStoppedBySelf); assertNull(PhoneLiveVoiceService.running)
    }
    /** Its role decides, not the last start: a stale call request reaching the resident does not take away its restart. */
    @Test fun R2203_aLaterRequestToTheResidentKeepsItRestartable() {
        val s = resident()
        assertEquals(Service.START_STICKY, s.onStartCommand(Intent(app, PhoneLiveVoiceService::class.java).putExtra("generation", 999_999L), 0, 2))
    }
    @Test fun G_aCallRequestIsNotSticky() {
        val s = service()
        assertEquals(Service.START_NOT_STICKY, s.onStartCommand(Intent(app, PhoneLiveVoiceService::class.java).putExtra("generation", 999_999L), 0, 1))
    }

    // R22-05: the account's scope going away takes the ready words down and tells the Watch.
    private fun accountGone(act: () -> Unit) {
        val s = resident()
        assertTrue(s.resident)
        act()
        assertTrue("the ready notification is gone: running=${PhoneLiveVoiceService.running}", await(12_000) { PhoneLiveVoiceService.running == null })
        assertTrue(shadowOf(s).isStoppedBySelf); assertFalse(s.resident)
    }
    @Test fun R2205_aChangedConnectionTakesTheResidentDown() = accountGone { PhoneViewModel(app).saveConnection("http://other.invalid/", "other") }
    @Test fun R2205_aLostTokenInRecoveryTakesTheResidentDown() {
        conversation("alpha")
        accountGone {
            fake.refreshAccepted = false; fake.rejectAccessTokens = setOf(fake.accessToken)
            recover()
        }
    }
    @Test fun R2205_aLostTokenInAScreenActionTakesTheResidentDown() {
        val alpha = conversation("alpha")
        val owned = app.wiring().core.sessions.activeConversation(alpha)!!
        val model = PhoneViewModel(app)
        accountGone {
            fake.refreshAccepted = false; fake.rejectAccessTokens = setOf(fake.accessToken)
            model.open(owned)
        }
    }
    @Test fun R2205_signingOutTellsTheWatchThroughARetainedItem() {
        resident()
        PhoneViewModel(app).signOut(); settle()
        val told = published.lastOrNull { it.first == "/hv/v1/live/account" }
        assertNotNull("retained, so a hidden or unreachable Watch hears it: $published", told)
        assertFalse(told!!.second.getBoolean("signed_in"))
    }
    @Test fun R2205_signingInTellsTheWatchTheAccountIsBack() {
        val session = app.tokens.load()!!
        val model = PhoneViewModel(app)
        model.signOut(); settle()
        mockkStatic("com.rumi.hermesvoice.phone.SignInKt")
        coEvery { runNativeSignIn(any(), any()) } coAnswers { app.tokens.save(session); "Signed in (synthetic browser completion)" }
        model.signIn()
        assertTrue("the newest retained item says signed in: $published", await { published.lastOrNull { it.first == "/hv/v1/live/account" }?.second?.optBoolean("signed_in") == true })
    }
    @Test fun G_aFailureThatIsNotAuthKeepsTheResident() {
        val alpha = conversation("alpha")
        val owned = app.wiring().core.sessions.activeConversation(alpha)!!
        val s = resident()
        fake.readFault = { kind, _ -> if (kind == "detail") okhttp3.mockwebserver.MockResponse().setResponseCode(500) else null }
        PhoneViewModel(app).open(owned); settle(); recover()
        fake.readFault = null
        assertSame(s, PhoneLiveVoiceService.running); assertTrue(s.resident)
    }
    @Test fun G_aCallUpIsNotCutByASyncWithTheAccountStillHere() {
        conversation("alpha")
        val s = resident(true)
        app.live.admission = { s.admitCall(it) }
        app.live.toggle()
        assertTrue(await(12_000) { app.live.state.value.ready })
        app.live.syncResident(); settle()
        assertTrue(app.live.active); assertSame(s, PhoneLiveVoiceService.running)
    }
}
