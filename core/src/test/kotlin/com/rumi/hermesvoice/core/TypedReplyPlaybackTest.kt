package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.headset.*
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.notify.FinalReply
import com.rumi.hermesvoice.core.sessions.*
import com.rumi.hermesvoice.core.settings.*
import com.rumi.hermesvoice.core.voice.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TypedReplyPlaybackTest {
    private val settings = AppSettings(InMemoryKeyValueStore())
    private val devices = FakeDevices(listOf(Gear.speaker, Gear.a2dp))
    private val attempts = CopyOnWriteArrayList<PlaybackCue>()
    private val synth = CopyOnWriteArrayList<String>()
    private val alerts = CopyOnWriteArrayList<FinalReply>()
    private val notes = CopyOnWriteArrayList<String>()
    private val delivered = CopyOnWriteArrayList<AutomaticReply>()
    private var gate: CompletableDeferred<Unit>? = null
    private var reachable = true
    private var live = false
    private var final = "Final"
    private val released = CompletableDeferred<Unit>()
    private val stream = Channel<GatewayEvent>(Channel.UNLIMITED)
    private var seq = 1L
    private var storedUser = ""

    private fun event(kind: String, text: String = "", admission: String = "mine", row: Long = 12) {
        val payload = JSONObject().put("text", text).put("message_uid", "$admission-$row")
            .put("persisted_turn", JSONObject().put("final_assistant_row_id", row))
        stream.trySend(GatewayEvent("message.$kind", "shared", payload, ++seq, admission, "epoch"))
    }

    private val gateway = object : GatewayRpc {
        override fun subscribe(sessionId: String) = GatewaySubscription(sessionId, stream) { released.complete(Unit) }
        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject = when (method) {
            "session.events.since" -> JSONObject().put("latest_seq", 1L)
            "session.resume" -> JSONObject("""{"session_id":"shared","revision":1,"execution_generation":1,"last_sequence":1,"replay_epoch":"epoch"}""")
            "file.attach" -> JSONObject("""{"attached":true,"ref_text":"@file:notes.txt"}""")
            "prompt.submit" -> {
                storedUser = "[Sam] " + params.getString("text")
                event("start", admission = "other")
                event("interim", "foreign progress", "other")
                event("complete", "foreign answer", "other", 10)
                event("start")
                event("interim", "First")
                event("interim", "Middle")
                event("complete", final)
                JSONObject("""{"status":"queued","admission_id":"mine","ref":{"session_id":"shared"},"user_row_id":11}""")
            }
            else -> error(method)
        }
    }
    private val api = object : HermesSessionsApi {
        override suspend fun listSessions(source: String?, archived: ArchivedFilter, limit: Int, offset: Int, excludeSources: List<String>): StoredSessionPage = error("unused")
        override suspend fun getSession(sessionId: String) = StoredSession(sessionId, "discord", "Shared", "", 0.0, 0.0, 0, false, AppSources.CANONICAL_CONVERSATION)
        override suspend fun getMessages(sessionId: String, limit: Int, offset: Int) =
            HistoryPage(sessionId, listOf(HistoryMessage(11, "user", storedUser, 0.0)), 1)
        override suspend fun setArchived(sessionId: String, archived: Boolean) = error("unused")
    }
    private val speech = object : HermesSpeechGateway {
        override suspend fun transcribe(audio: ByteArray, mimeType: String): String = error("unused")
        override suspend fun speak(text: String): SpokenAudio {
            synth += text
            return SpokenAudio(text.toByteArray(), "audio/mpeg")
        }
    }
    private fun sink(device: VoiceOrigin) = PlaybackSink { _, cue ->
        assertEquals(device, cue.device)
        assertEquals(VoiceOrigin.PHONE, cue.origin)
        attempts += cue
        gate?.await()
    }
    private val output = object : TurnOutput {
        override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) = error("typed must not change voice owner")
        override suspend fun reachableWatch() = if (reachable) PlaybackTarget(VoiceOrigin.WATCH, sink(VoiceOrigin.WATCH)) else null
        override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean): AutomaticReplyResult {
            delivered += reply
            if (live) return AutomaticReplyResult.OWED
            return if (play(reply.later, { true }, {})) AutomaticReplyResult.PLAYED else AutomaticReplyResult.TEXT
        }
    }

    private suspend fun runTurn(choice: VoiceOutput, first: Boolean = false, middle: Boolean = false,
                                onAccepted: () -> Unit = {}, verify: suspend (VoiceTurnOrchestrator) -> Unit) = coroutineScope {
        settings.voiceOutput = choice
        settings.saveWatchSettings(WatchSettings(phoneLiveEnabled = true))
        val registry = OwnedSessionRegistry(InMemoryKeyValueStore()).apply {
            put(OwnedSession("shared", OwnedRole.CONVERSATION, "Shared", "shared", "", false, 1, locallyCreated = true))
        }
        val port = GatewayConversationPort { gateway }
        val sessions = AppSessionRepository(api, port, registry)
        val orchestrator = VoiceTurnOrchestrator(speech, port, config = { error("no router") },
            listener = object : VoiceTurnListener {
                override fun onLaterReply(turnId: String, played: Boolean, detail: String) { if (!played) notes += detail }
            }, laterScope = this, laterWindowMs = 10_000, headset = HeadsetPolicy({ settings.useHeadset }, devices) { settings.voiceOutput },
            privateSink = sink(VoiceOrigin.PHONE), turnOutput = output, finalReply = { alerts += it })
        val chat = ChatService(sessions, orchestrator = orchestrator, finalReply = { alerts += it },
            playback = { ResponsePlaybackSettings(first, middle) }, namespace = { "account" })
        try {
            val result = withTimeout(3000) { chat.send("shared", "question", listOf(OutgoingAttachment("notes.txt", "text/plain", byteArrayOf(1))), onAccepted = onAccepted) }
            assertEquals(ChatSendResult.Replied(final, null, 12, "mine-12"), result)
            assertEquals("[Sam] @file:notes.txt\nquestion", storedUser)
            withTimeout(3000) { verify(orchestrator) }
        } finally { orchestrator.stopFollowing() }
    }
    private suspend fun until(ok: () -> Boolean) { while (!ok()) delay(5) }

    @Test fun eachExplicitOutputGetsOnlyItsOwnAnswerAndLaterTurnFromSharedSession() = runBlocking {
        for (choice in listOf(VoiceOutput.Phone, VoiceOutput.Watch, VoiceOutput.Headset, VoiceOutput.Device(Gear.a2dp.outputKey()))) {
            val rig = TypedReplyPlaybackTest()
            with(rig) {
                runTurn(choice) {
                    until { alerts.size == 1 }
                    assertFalse(released.isCompleted)
                    event("start", admission = "later")
                    event("complete", "Later", "later", 15)
                    until { alerts.size == 2 }
                    assertEquals(listOf("Final", "Later"), synth.toList())
                    assertEquals(listOf(false, true), attempts.map { it.later })
                    assertTrue(attempts.all { it.device == if (choice == VoiceOutput.Watch) VoiceOrigin.WATCH else VoiceOrigin.PHONE })
                    assertTrue(attempts.all { it.headset == when (choice) {
                        VoiceOutput.Phone -> Gear.speaker
                        VoiceOutput.Watch -> null
                        else -> Gear.a2dp
                    } })
                    assertTrue(alerts.all { it.heard && !it.cancelled })
                    assertEquals(listOf(12L, 15L), alerts.map { it.canonicalRowId })
                    assertTrue(delivered.all { !it.request.sentByVoice && it.request.namespace == "account" })
                }
                assertTrue(released.isCompleted)
            }
        }
    }

    @Test fun consentAndDeviceAreReadAtEachArrival() = runBlocking {
        runTurn(VoiceOutput.Default, onAccepted = { settings.voiceOutput = VoiceOutput.Watch }) { core ->
            until { alerts.isNotEmpty() }
            settings.voiceOutput = VoiceOutput.Phone
            core.onVoiceOutputChanged()
            event("start", admission = "later")
            event("complete", "More", "later", 15)
            until { alerts.size == 2 }
            assertEquals(listOf(VoiceOrigin.WATCH, VoiceOrigin.PHONE), attempts.map { it.device })
            assertTrue(alerts.all { it.heard })
        }
    }

    @Test fun responseSwitchesAndChunkingDoNotHoldTheSendResult() = runBlocking {
        for (first in listOf(false, true)) for (middle in listOf(false, true)) with(TypedReplyPlaybackTest()) {
            gate = CompletableDeferred()
            final = "An answer. ".repeat(350).trim()
            runTurn(VoiceOutput.Phone, first, middle) {
                until { attempts.isNotEmpty() }
                assertTrue(alerts.isEmpty())
                gate!!.complete(Unit)
                until { alerts.isNotEmpty() }
                assertTrue(alerts.single().heard)
                assertEquals(listOfNotNull("First".takeIf { first }, "Middle".takeIf { middle }) + TtsBatcher.split(final),
                    attempts.map { it.text })
            }
        }
    }

    @Test fun anInterimAndItsExtendedFinalDoNotRepeat() = runBlocking {
        final = "Middle ended"
        runTurn(VoiceOutput.Phone, first = true, middle = true) {
            until { alerts.isNotEmpty() }
            assertEquals(listOf("First", "Middle", "ended"), synth.toList())
            assertTrue(alerts.single().heard)
        }
    }

    @Test fun defaultAndNoneAreSilentEvenWithAHeadset() = runBlocking {
        for (choice in listOf(VoiceOutput.Default, VoiceOutput.None)) with(TypedReplyPlaybackTest()) {
            settings.useHeadset = true
            runTurn(choice, true, true) {
                assertTrue(released.isCompleted)
                assertTrue(synth.isEmpty())
                assertFalse(alerts.single().heard)
            }
        }
    }

    @Test fun blockedDeviceOrUnreachableWatchKeepsOneAlertNoteAndReplay() = runBlocking {
        for (choice in listOf(VoiceOutput.Watch, VoiceOutput.Headset, VoiceOutput.Device(Gear.a2dp.outputKey()))) with(TypedReplyPlaybackTest()) {
            reachable = false
            devices.disconnectAll()
            runTurn(choice) { core ->
                until { alerts.isNotEmpty() }
                assertFalse(alerts.single().heard)
                assertEquals(12L, delivered.single().rowId)
                assertTrue(synth.isEmpty())
                assertEquals(HeadsetText.OUTPUT_MISSING, notes.single())
                assertEquals(alerts.single().identity, core.unplayedReplies.value.single().identity)
            }
        }
    }

    @Test fun anUnreachableFollowupKeepsReplayWithoutAnotherAlert() = runBlocking {
        runTurn(VoiceOutput.Watch) { core ->
            until { alerts.isNotEmpty() }
            reachable = false
            assertFalse(core.speakFollowup(PlaybackTarget(VoiceOrigin.PHONE, sink(VoiceOrigin.PHONE)), "shared", 42, "Work result"))
            assertEquals(HeadsetText.OUTPUT_MISSING, notes.single())
            assertEquals("shared", core.unplayedReplies.value.single().storedSessionId)
            assertEquals(1, alerts.size)
            assertEquals(listOf("Final"), synth.toList())
        }
    }

    @Test fun losingAnEndpointBetweenChunksLeavesTheAnswerForReplay() = runBlocking {
        gate = CompletableDeferred()
        final = "Long answer. ".repeat(350).trim()
        runTurn(VoiceOutput.Headset) { core ->
            until { attempts.isNotEmpty() }
            devices.connect()
            gate!!.complete(Unit)
            until { alerts.isNotEmpty() }
            assertFalse(alerts.single().heard)
            assertEquals(Gear.a2dp, attempts.single().headset)
            assertEquals(HeadsetText.OUTPUT_MISSING, notes.single())
            assertEquals(alerts.single().identity, core.unplayedReplies.value.single().identity)
        }
    }

    @Test fun activeLiveReceiptExcludesTtsAndReplay() = runBlocking {
        live = true
        runTurn(VoiceOutput.Phone) { core ->
            until { alerts.isNotEmpty() }
            assertTrue(alerts.single().quiet)
            assertTrue(core.unplayedReplies.value.isEmpty())
            assertTrue(synth.isEmpty())
            assertEquals(12L, delivered.single().rowId)
        }
    }

    @Test fun changingOutputMovesTheUnconfirmedClipAndStopReleasesTheSubscription() = runBlocking {
        gate = CompletableDeferred()
        runTurn(VoiceOutput.Phone) { core ->
            until { attempts.isNotEmpty() }
            settings.voiceOutput = VoiceOutput.Watch
            core.onVoiceOutputChanged()
            until { attempts.size == 2 }
            assertEquals(listOf(VoiceOrigin.PHONE, VoiceOrigin.WATCH), attempts.map { it.device })
            core.stopFollowing()
            released.await()
            assertTrue(alerts.single().cancelled)
            assertFalse(alerts.single().heard)
        }
    }
}
