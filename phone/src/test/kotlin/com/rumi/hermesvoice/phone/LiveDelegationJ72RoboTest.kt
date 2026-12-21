package com.rumi.hermesvoice.phone

import android.Manifest
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.FakeHermesDashboard
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.phone.live.LiveRoute
import com.rumi.hermesvoice.phone.live.LiveTransport
import com.rumi.hermesvoice.phone.live.PhoneLiveVoiceService
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Real Phone controller and submit/follow code with synthetic media, a loopback dashboard and mocked Wear Data Layer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveDelegationJ72RoboTest : PhoneRoboBase() {
    private class Peer : LiveTransport {
        private lateinit var receive: (String) -> Unit
        private val sent = ConcurrentLinkedQueue<JSONObject>()
        var closed = false
            private set

        override suspend fun connect(history: JSONArray, event: (String) -> Unit) {
            receive = event
            event("""{"type":"session.started","session":{"id":"fixture-provider"}}""")
        }

        override fun send(json: String): Boolean {
            val packet = JSONObject(json)
            sent += packet
            val type = packet.getString("type")
            if (type.endsWith(".append")) {
                receive(JSONObject().put("type", type.removeSuffix(".append") + ".appended")
                    .put("event_id", "ack-" + packet.getString("event_id"))
                    .put("client_event_id", packet.getString("event_id")).toString())
            } else if (type == "session.close") {
                receive("""{"type":"session.closed"}""")
            }
            return true
        }

        override fun mute(muted: Boolean) = Unit
        override fun output(enabled: Boolean) = Unit
        override fun silence() = Unit
        override fun close() { closed = true }

        fun delta(input: Boolean, text: String, start: Long, id: String) {
            receive(JSONObject()
                .put("type", if (input) "session.input_transcript.delta" else "session.output_transcript.delta")
                .put("delta", text).put("start_ms", start).put("end_ms", start + 100)
                .put("event_id", id).toString())
        }

        fun delegate(id: String, offset: Long) {
            receive(JSONObject().put("type", "session.delegation.created").put("offset_ms", offset)
                .put("delegation", JSONObject().put("id", id).put("type", "delegation").put("target", "client"))
                .toString())
        }

        fun comments(text: String) = sent.filter {
            it.optString("type") == "session.commentary.append" && it.optString("content").contains(text)
        }

        fun instructions(text: String) = sent.any {
            it.optString("type") == "session.instructions.append" && it.optString("content").contains(text)
        }
    }

    private val peers = mutableListOf<Peer>()

    @Before fun setUp() {
        baseSetUp()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        app.settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true, liveIdleSeconds = 60))
        app.live.transportFactory = { Peer().also { peers += it } }
        app.live.routeFactory = {
            object : LiveRoute {
                override fun open() = true
                override fun valid() = true
                override fun close() = Unit
            }
        }
        app.live.admission = { app.live.admitted(it) }
    }

    @After fun tearDown() {
        app.live.end()
        settle()
        PhoneLiveVoiceService.running?.finish()
        baseTearDown()
    }

    private fun start(): Peer {
        assertTrue(app.live.start())
        assertTrue("Live ready", await { app.live.state.value.ready })
        return peers.last()
    }

    @Test fun duplicateAdmissionStartsOneUnselectedLiveSession() {
        app.live.admission = { token ->
            app.live.admitted(token)
            app.live.admitted(token)
        }
        start()
        assertEquals(1, peers.size)
    }

    private fun submit() = fake.rpcLog.toList().filter { it.optString("method") == "prompt.submit" }
        .map { it.getJSONObject("params") }.single { it.optString("surface") == "voice-live" }

    @Test fun selectedChatSubmitsOneCurrentTurnWithPriorVoiceAndDeliversTheResultAfterHangup() {
        val chat = conversation("public-notes")
        app.selectedConversationId = chat
        val prior = start()
        prior.delta(true, "What color is the public sample?", 100, "prior-user")
        prior.delta(false, "The sample is blue.", 250, "prior-assistant")
        assertTrue(await { app.live.state.value.output == "The sample is blue." })
        app.live.toggle()
        assertTrue(await { prior.closed && !app.live.active })

        val final = "The public summary is ready."
        val uid = "fixture-summary"
        fake.turnBehavior = { if (it == chat) "hold" else "start_first" }
        fake.scripts[chat] = {
            val (kind, payload) = FakeHermesDashboard.complete(final)
            listOf(kind to payload.put("message_uid", uid))
        }
        val current = start()
        val words = "Summarize the public sample."
        repeat(2) { current.delta(true, words, 100, "current-user") }
        assertTrue(await { app.live.state.value.input == words })
        assertEquals(listOf(words), app.live.visibleCaptions(app.live.state.value.chatCaptions, chat).map { it.text })
        assertTrue("captions alone leave the worker conversation empty", fake.rawPrompts.isEmpty())

        repeat(2) { current.delegate("summarize", 210) }
        assertTrue("accepted progress and a still-running worker", await {
            current.comments("Hermes accepted").isNotEmpty() && fake.heldTurns.containsKey(chat)
        })
        assertEquals("summarize", current.comments("Hermes accepted").single().getString("delegation_id"))
        assertTrue(current.comments(final).isEmpty())
        assertEquals(listOf(chat to words), fake.rawPrompts.toList())
        val submitted = submit()
        assertEquals(words, submitted.getString("text"))
        assertEquals("User: What color is the public sample?\nVoice assistant: The sample is blue.",
            submitted.getString("voice_context"))
        assertTrue(submitted.getBoolean("voice_turn"))

        app.live.toggle()
        assertTrue(await { current.closed && !app.live.active })
        assertTrue("accepted work survives hangup", fake.heldTurns.containsKey(chat))
        fake.finishHeldTurn(chat, uid, finalTimestamp = 1_800_000_000.0)
        assertTrue("one result returns on a fresh Live connection", await(15_000) {
            peers.size == 3 && app.live.state.value.ready && peers.last().comments(final).isNotEmpty()
        })
        assertTrue(peers.last().comments(final).single().isNull("delegation_id"))
        assertTrue(peers.last().comments("Hermes accepted").isEmpty())
        assertTrue(current.comments(final).isEmpty())

        val history = runBlocking { app.wiring().core.sessions.history(chat) }.messages
        assertEquals(listOf(words), history.filter { it.role == "user" }.map { it.text })
        assertEquals(listOf(final), history.filter { it.role == "assistant" }.map { it.text })
        assertEquals(listOf(chat to words), fake.rawPrompts.toList())
        assertTrue(fake.liveRouterPrompts.isEmpty())
        assertNull(app.wiring().core.sessions.registry.router())
    }

    @Test fun selectedChatRefusesReplayOnlyDelegation() {
        val chat = conversation("public-notes")
        app.selectedConversationId = chat
        var now = 1_000L
        app.live.monotonicMs = { now }
        start().delta(true, "Save the public sample.", 100, "previous-user")
        assertTrue(await { app.live.state.value.input == "Save the public sample." })
        app.live.toggle()
        assertTrue(await { !app.live.active })
        assertEquals(listOf("Save the public sample."),
            app.liveTextHistory.preview(requireNotNull(app.bodyScope()), chat).map { it.text })

        val current = start()
        current.delegate("without-current-words", 210)
        settle()
        app.live.checkLifetime()
        now += 31_000
        app.live.checkLifetime()
        assertTrue(await { current.instructions("current words of the request were unavailable") })
        assertTrue(fake.rawPrompts.isEmpty())
        assertTrue(fake.liveRouterPrompts.isEmpty())
    }

    @Test fun unselectedCallUsesRouterBeforeWorkerAndSharesTranscriptWithWatchReader() {
        val chat = conversation("public-notes")
        val spoken = "Could you check the public notes?"
        val cleaned = "Check the public notes."
        val speech = "I will ask Hermes."
        fake.liveRouter = { prompt ->
            val reference = Regex("(?m)^reference: (\\S+)$").find(prompt)!!.groupValues[1]
            JSONObject().put("ref", reference).put("action", "route")
                .put("destination", "public-notes").put("request", cleaned).toString()
        }
        assertNull(app.selectedConversationId)
        val current = start()
        current.delta(true, spoken, 100, "unselected-user")
        current.delta(false, speech, 250, "unselected-assistant")
        assertTrue(await { app.live.state.value.output == speech })
        current.delegate("route-public-notes", 360)
        assertTrue("worker receives the router decision", await { current.comments("Hermes accepted").isNotEmpty() })

        val (router, routerPrompt) = fake.liveRouterPrompts.toList().single()
        assertTrue(routerPrompt.contains(spoken))
        val timeline = fake.timeline.toList()
        assertTrue(timeline.indexOf("submit:$router") in 0 until timeline.indexOf("submit:$chat"))
        assertEquals(listOf(chat to "🎙 $cleaned"), fake.rawPrompts.toList())
        assertTrue(submit().getString("voice_context").contains(spoken))

        val phonePage = runBlocking {
            app.liveTranscript.flush()
            requireNotNull(app.liveTranscript.page(requireNotNull(app.bodyScope()), 0, 20))
        }
        assertEquals(listOf(spoken, speech), phonePage.rows.map { it.text })
        val watch = watchTranscript()
        assertTrue(watch.getBoolean("ok"))
        assertEquals(app.sessionListScope(), watch.getString("scope"))
        val messages = watch.getJSONArray("messages")
        val watchRows = (0 until messages.length()).map { messages.getJSONObject(it) }
        assertEquals(phonePage.rows.map { it.rowId to it.text },
            watchRows.map { it.getLong("row_id") to it.getString("text") })
        assertFalse(watch.toString().contains(cleaned))
    }

    private fun watchTranscript(): JSONObject {
        val replies = ConcurrentLinkedQueue<JSONObject>()
        every { Wearable.getMessageClient(app).sendMessage("watch-node", WatchLinkPaths.READER_RESPONSE, any()) } answers {
            replies += JSONObject(thirdArg<ByteArray>().toString(Charsets.UTF_8))
            Tasks.forResult(1)
        }
        val listener = Robolectric.buildService(PhoneWatchListenerService::class.java).create()
        try {
            val request = mockk<MessageEvent>()
            every { request.sourceNodeId } returns "watch-node"
            every { request.path } returns WatchLinkPaths.READER_REQUEST
            every { request.data } returns """{"v":1,"req_id":"public-live","kind":"live","offset":0,"limit":20}"""
                .toByteArray(Charsets.UTF_8)
            listener.get().onMessageReceived(request)
            assertTrue("Phone answers the Watch transcript read", await { replies.isNotEmpty() })
            return replies.single().also { assertEquals("public-live", it.getString("req_id")) }
        } finally {
            listener.destroy()
        }
    }
}
