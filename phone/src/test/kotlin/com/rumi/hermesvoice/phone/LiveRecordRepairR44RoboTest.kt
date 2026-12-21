package com.rumi.hermesvoice.phone

import android.Manifest
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTextHistory
import com.rumi.hermesvoice.phone.live.LiveTransport
import io.mockk.every
import io.mockk.mockk
import java.io.File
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

/**
 * Independent-review F3 and F5 through the real controller, the Phone's transcript record and PhoneWatchListenerService's reader answer. Simulated: the provider peer and the Data Layer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveRecordRepairR44RoboTest : PhoneRoboBase() {
    private var now = 1000L
    private class Media : LiveTransport {
        @Volatile var event: ((String) -> Unit)? = null
        var mic: ((Boolean) -> Unit)? = null
        private var clock = 0L
        private var ids = 0
        override fun observeMicrophone(listener: (Boolean) -> Unit) { mic = listener }
        override suspend fun connect(history: JSONArray, event: (String) -> Unit) { this.event = event; mic?.invoke(true); event("{\"type\":\"session.started\",\"session\":{\"id\":\"provider\"}}") }
        override fun send(json: String): Boolean = true
        override fun mute(muted: Boolean) {}
        override fun output(enabled: Boolean) {}
        override fun silence() {}
        override fun close() {}
        private fun next(input: Boolean, text: String) {
            val start = clock; clock += 100
            event?.invoke(JSONObject().put("type", if (input) "session.input_transcript.delta" else "session.output_transcript.delta").put("event_id", "transcript-${ids++}").put("delta", text).put("start_ms", start).put("end_ms", start + 100).toString())
        }
        fun user(text: String) = next(true, text)
        fun assistant(text: String) = next(false, text)
        fun delegate(id: String) { event?.invoke(JSONObject().put("type", "session.delegation.created").put("offset_ms", clock + 1).put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client")).toString()) }
    }
    private val media = ArrayList<Media>()
    private val sent: MutableList<Triple<String, String, ByteArray>> = Collections.synchronizedList(mutableListOf())
    @Before fun setUp() {
        baseSetUp(); shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.live.monotonicMs = { now }
        app.live.transportFactory = { Media().also { media += it } }
        app.live.routeFactory = { object : LiveRoute { override fun open() = true; override fun valid() = true; override fun close() {} } }
        app.live.admission = { app.live.admitted(it) }
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, watchLiveEnabled = true))
        settle() // the sign-in's own clearing of an earlier record has finished
    }
    @After fun tearDown() { app.live.end(); settle(); baseTearDown() }
    private fun ready(): Media {
        assertTrue(app.live.start())
        assertTrue(await { app.live.state.value.ready })
        return media.last()
    }
    private fun record() = File(app.noBackupFilesDir, "live_transcripts_v1")
    private fun answer(request: JSONObject): JSONObject {
        every { Wearable.getMessageClient(app).sendMessage(any(), any(), any()) } answers {
            sent += Triple(firstArg<String>(), secondArg<String>(), thirdArg<ByteArray>()); Tasks.forResult(1)
        }
        val service = Robolectric.buildService(PhoneWatchListenerService::class.java).create()
        val event = mockk<MessageEvent>()
        every { event.path } returns WatchLinkPaths.READER_REQUEST
        every { event.sourceNodeId } returns "watch-node"
        every { event.data } returns request.toString().toByteArray()
        service.get().onMessageReceived(event)
        var found: JSONObject? = null
        assertTrue("the Phone answers the Watch's read", await {
            found = sent.toList().filter { it.second == WatchLinkPaths.READER_RESPONSE && it.first == "watch-node" }.map { JSONObject(String(it.third)) }.lastOrNull { it.getString("req_id") == request.getString("req_id") }
            found != null
        })
        return found!!
    }
    private fun readLive(reqId: String) = answer(JSONObject().put("v", 1).put("req_id", reqId).put("kind", "live").put("offset", 0).put("limit", 20))
    private fun texts(response: JSONObject): List<String> = response.getJSONArray("messages").let { rows -> (0 until rows.length()).map { rows.getJSONObject(it).getString("text") } }

    @Test fun F3_01_aTotalRecordReadFailureIsATypedFailureNotAnEmptyHistory() {
        record().deleteRecursively()
        assertTrue(record().createNewFile())
        val response = readLive("rd-record-failed")
        assertFalse("an unreadable record is not an empty one", response.getBoolean("ok"))
        assertEquals("unavailable", response.getString("error"))
    }

    @Test fun F3_02_aPartiallyReadableRecordSaysSoOnTheWire() {
        val m = ready()
        m.user("kept-words")
        app.live.end(); settle()
        assertTrue("saved", await(10_000) { record().walkTopDown().any { it.isFile && it.readText().contains("kept-words") } })
        // R146 (C145 whole wp1 triage): since R124 a login's record lives under its stable account directory (LiveTranscriptArchive.stableOf),
        // not under the login namespace; the unreadable call goes beside the saved call in that actual directory.
        val dir = record().walkTopDown().first { it.isFile && it.readText().contains("kept-words") }.parentFile
        File(dir, "call-0000000000000001.jsonl").writeText("not a call record\n")
        val response = readLive("rd-record-partial")
        assertTrue(response.getBoolean("ok"))
        assertEquals(listOf("kept-words"), texts(response))
        assertTrue("the Watch is told the record is partial", response.optBoolean("partial"))
    }

    @Test fun F3_03_aWholeRecordIsNotCalledPartial() {
        val m = ready()
        m.user("whole-words")
        val response = readLive("rd-record-whole")
        assertEquals(listOf("whole-words"), texts(response))
        assertFalse(response.optBoolean("partial"))
    }

    @Test fun F5_01_aGenuineFragmentLikeSilentSurvivesTheExactRecord() {
        val m = ready()
        m.assistant("It stays"); m.assistant(" silent.")
        settle()
        assertEquals(listOf("It stays silent."), texts(readLive("rd-silent-frag")))
    }

    @Test fun F5_02_aFragmentLikeNoReplyStartingALongerBubbleSurvives() {
        val m = ready()
        m.assistant("No reply"); m.assistant(" was needed")
        settle()
        assertEquals(listOf("No reply was needed"), texts(readLive("rd-noreply-frag")))
    }

    @Test fun F5_03_aDeltaShapedLikeAControlIsShownBecauseAGroupedBubbleProvesNoControl() {
        val m = ready()
        m.assistant("NO_REPLY")
        settle()
        assertEquals(listOf("NO_REPLY"), texts(readLive("rd-noreply-whole")))
    }

    @Test fun F5_04_aHumanSayingTheMarkerIsShown() {
        val m = ready()
        m.user("NO_REPLY")
        settle()
        assertEquals(listOf("NO_REPLY"), texts(readLive("rd-noreply-human")))
    }

    @Test fun F5_05_aControlLikeFragmentStaysOutOfVoiceContextAndReplay() {
        val alpha = conversation("alpha")
        fake.scripts[alpha] = { listOf(com.rumi.hermesvoice.core.FakeHermesDashboard.complete("done")) }
        app.selectedConversationId = alpha
        val m = ready()
        m.assistant("It stays"); m.assistant(" silent."); m.user("alpha 에 요약 부탁해"); m.delegate("d1")
        assertTrue(await { fake.rawPrompts.size == 1 })
        val context = fake.rpcLog.toList().single { it.optString("method") == "prompt.submit" && it.getJSONObject("params").optString("surface") == "voice-live" }.getJSONObject("params").getString("voice_context")
        assertTrue(context.contains("It stays")); assertFalse("authority and context handling are unchanged", context.contains("silent."))
        val replay = File(app.noBackupFilesDir, LiveTextHistory.NAME).readText()
        assertTrue(replay.contains("It stays")); assertFalse("replay handling is unchanged", replay.contains("silent."))
    }

    @Test fun F5_06_aControlLikeFragmentIsNotDialogueForTheIdlePolicy() {
        val m = ready()
        m.assistant("hello")
        settle()
        val idle = app.settings.watchSettings().liveIdleSeconds * 1000L
        now += idle - 1; m.assistant("NO_REPLY"); settle()
        now += 1; app.live.checkLifetime()
        assertFalse("a marker never extends the idle policy", app.live.active)
        assertEquals("idle", app.live.state.value.endReason)
    }

    @Test fun M_03_theTranscriptRecordOfMarkedSpeechIsByteIdentical() {
        val m = ready()
        m.user("🎙 그대로")
        settle()
        assertEquals(listOf("🎙 그대로"), texts(readLive("rd-marked-record")))
    }
}
