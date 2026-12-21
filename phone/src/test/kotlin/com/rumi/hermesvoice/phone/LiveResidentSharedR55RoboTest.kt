package com.rumi.hermesvoice.phone

import android.Manifest
import android.content.Context
import android.content.Intent
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.mockk.every
import io.mockk.mockk
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.VoiceOrigin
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

/** Live's resident service beside the wake session, and a Watch-origin reply under it. Real services, controller and settings callers. Simulated: the provider peer, OS admission and the Data Layer. Nothing here shows a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveResidentSharedR55RoboTest : PhoneRoboBase() {
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        val sends: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private var clock = 0L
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
        fun user(text: String) { val start = clock; clock += 100; event?.invoke(JSONObject().put("type", "session.input_transcript.delta").put("event_id", "t-$start").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString()) }
        fun delegate(id: String) = event?.invoke(JSONObject().put("type", "session.delegation.created").put("event_id", "notice-$id").put("offset_ms", clock + 1).put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString())
        fun told(words: String) = sends.map { JSONObject(it) }.count { it.optString("type") == "session.commentary.append" && it.getString("content").contains(words) }
    }
    private val media = ArrayList<Media>()
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.live.transportFactory = { Media().also { media += it } }
        app.live.watchTransportFactory = { _, _ -> Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.watchRouteFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        val node = mockk<Node>(); every { node.id } returns "watch-node"
        val caps = mockk<CapabilityInfo>(); every { caps.nodes } returns setOf(node)
        val client = mockk<CapabilityClient>(); every { client.getCapability(any(), any()) } returns Tasks.forResult(caps)
        every { Wearable.getCapabilityClient(any<Context>()) } returns client
    }
    @After fun tearDown() { app.live.end(); settle(); PhoneLiveVoiceService.running?.finish(); PhoneWakeService.running?.finish(); baseTearDown() }
    private val startedIntents = ArrayList<Intent>()
    private fun started(service: Class<*>): Intent? {
        var next = shadowOf(app).nextStartedService
        while (next != null) { startedIntents += next; next = shadowOf(app).nextStartedService }
        return startedIntents.firstOrNull { it.component?.className == service.name }?.also { startedIntents -= it }
    }
    private fun residentUp(): PhoneLiveVoiceService {
        app.onActivityStarted(); settle()
        val intent = started(PhoneLiveVoiceService::class.java)
        assertNotNull("the visible app starts Live's resident service", intent)
        return Robolectric.buildService(PhoneLiveVoiceService::class.java, intent).create().startCommand(0, 1).get()
    }
    @Test fun aResidentReplyResumesLiveOnTheWatchThatDelegatedWithNoPhoneMicrophone() {
        app.settings.saveWatchSettings(WatchSettings(watchLiveEnabled = true, liveIdleSeconds = 60))
        val service = residentUp()
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(FakeHermesDashboard.complete("위임했습니다")) }
        fake.liveRouter = { prompt -> JSONObject().put("ref", Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1]).put("action", "route").put("destination", "alpha").put("request", "일을 해 줘").toString() }
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-1").put("op", "start").put("probe", "p").toString().toByteArray())
        assertTrue(await(12_000) { app.live.state.value.ready })
        val m = media.last(); m.user("alpha 에 부탁해"); m.delegate("d1")
        assertTrue(await(12_000) { m.told("위임했습니다") == 1 }); assertTrue(await { !app.live.state.value.working })
        app.liveWatch.receive("watch-node", JSONObject().put("v", 1).put("id", "control-1").put("op", "end").put("hangup", true).put("probe", "p").toString().toByteArray())
        assertTrue(await { !app.live.active }); assertSame("the call's end leaves the resident service", service, PhoneLiveVoiceService.running)
        fake.pushLaterTurn(alpha, "message.complete" to FakeHermesDashboard.complete("다음-답").second.put("message_uid", "next"))
        assertTrue(await(15_000) { media.size == 2 && app.live.state.value.ready })
        assertEquals(VoiceOrigin.WATCH, app.live.state.value.origin); assertFalse(app.phoneMic.occupied)
        assertTrue(await(12_000) { media.last().told("다음-답") == 1 })
    }
    @Test fun liveOffLeavesAnIndependentlyEnabledWakeSessionAndItsService() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        app.settings.saveWatchSettings(WatchSettings(WakeLocation.PHONE, "루미", phoneBackgroundWakeEnabled = true, phoneLiveEnabled = true, liveIdleSeconds = 60))
        val model = PhoneViewModel(app)
        val resident = residentUp()
        app.phoneWake.onAppShown(); settle()
        val wakeIntent = started(PhoneWakeService::class.java)
        assertNotNull("the visible app starts the wake service too", wakeIntent)
        val wake = Robolectric.buildService(PhoneWakeService::class.java, wakeIntent).create().startCommand(0, 1).get()
        assertTrue(app.phoneWake.background.status.session.running); assertSame(resident, PhoneLiveVoiceService.running)
        model.setLiveMode(VoiceOrigin.PHONE, false); settle()
        assertNull("Live's own service ended", PhoneLiveVoiceService.running)
        assertSame("the wake service is not Live's to stop", wake, PhoneWakeService.running)
        assertTrue(wake.foregroundActive); assertTrue(app.phoneWake.background.status.session.running)
    }
}
