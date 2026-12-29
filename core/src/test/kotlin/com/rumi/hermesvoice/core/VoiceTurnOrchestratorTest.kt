package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.audio.AudioInputVerdict

import com.rumi.hermesvoice.core.auth.*
import com.rumi.hermesvoice.core.headset.BluetoothHeadset.DeviceClass
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.headset.outputKey
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.HeadsetText
import com.rumi.hermesvoice.core.headset.PrivateAudioMonitor
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.sessions.*
import com.rumi.hermesvoice.core.settings.*
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.*

import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTurnOrchestratorTest {
    private val timeline: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var routingReply = """{"destination":"work","ack":"Sending to work."}"""
    private var transcript = "move my meeting"
    private var failSpeakFor: String? = null
    private var playback = ResponsePlaybackSettings()
    private val destinationScripts = HashMap<String, Channel<RecipientEvent>>()
    private var destinationStatus = "streaming"
    private var destinationAttributable = true
    /** Per spoken words (see [request]): transcription waits until the gate completes. */
    private val transcribeGates = HashMap<String, CompletableDeferred<Unit>>()
    private val heard: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val played: MutableList<PlaybackCue> = Collections.synchronizedList(mutableListOf())
    private val playedListener = object : VoiceTurnListener {
        override fun onPlayed(cue: PlaybackCue) {
            played += cue
        }
    }

    private val allowlist = DestinationAllowlist.create(
        listOf(DestinationEntry("work", "work_session"), DestinationEntry("home", "home_session")), "router_session")

    private val speech = object : HermesSpeechGateway {
        override suspend fun transcribe(audio: ByteArray, mimeType: String): String {
            val said = String(audio).takeIf { it.startsWith(SAY) }?.removePrefix(SAY)
            said?.let { transcribeGates[it]?.await() }
            timeline += "transcribe"
            return (said ?: transcript).also { heard += it }
        }

        override suspend fun speak(text: String): SpokenAudio {
            if (text == failSpeakFor) throw HermesHttpException(500, "Speech synthesis failed")
            timeline += "speak:$text"
            return SpokenAudio("AUDIO:$text".toByteArray(), "audio/mpeg")
        }
    }

    private var laterAnswer: String? = null

    private inner class ScriptedTurn(
        private val events: Channel<RecipientEvent>,
        override val submitStatus: String,
        override val attributable: Boolean,
    ) : SubmittedTurn {
        override suspend fun collect(timeoutMs: Long, onEvent: suspend (RecipientEvent) -> Unit) {
            withTimeout(timeoutMs) {
                for (event in events) {
                    onEvent(event)
                    if (event is RecipientEvent.Complete) return@withTimeout
                }
            }
        }

        override suspend fun collectLater(windowMs: Long, onLater: suspend (RecipientEvent.Complete) -> Unit): LaterEnd {
            laterAnswer?.let { onLater(RecipientEvent.Complete(it, "complete")) }
            return LaterEnd.RELEASED
        }

        override fun release() {}
    }

    private val conversations = object : HermesConversationPort {
        override suspend fun create(source: String, title: String, seedInstruction: String, hidden: Boolean) =
            throw UnsupportedOperationException()

        override suspend fun submit(storedSessionId: String, text: String, attachments: List<OutgoingAttachment>): SubmittedTurn {
            if (storedSessionId == "router_session") {
                timeline += "route"
                assertTrue(heard.any { it.isNotBlank() && text.contains(it) })
                return ScriptedTurn(Channel<RecipientEvent>(Channel.UNLIMITED).apply {
                    trySend(RecipientEvent.Interim("thinking about routing"))
                    trySend(RecipientEvent.Complete(SyntheticRouter.routedReply(routingReply, text), "complete"))
                }, "streaming", true)
            }
            // the recipient prompt starts with the voice marker; the fixture keys on the words.
            val words = voiceWords(text)
            timeline += "submit:$storedSessionId:$words"
            val channel = destinationScripts.remove(words) ?: Channel<RecipientEvent>(Channel.UNLIMITED).apply {
                trySend(RecipientEvent.Interim("first"))
                trySend(RecipientEvent.Interim("middle"))
                trySend(RecipientEvent.Complete("final", "complete"))
            }
            return ScriptedTurn(channel, destinationStatus, destinationAttributable)
        }
    }

    /** The speaker of [device]: logs `play:<device>:<role>:<text>` for whatever turn it is handed. */
    private fun sinkFor(device: VoiceOrigin, hold: CompletableDeferred<Unit>? = null, holdRole: SpokenRole? = null) =
        PlaybackSink { audio, cue ->
            assertEquals(device, cue.device)
            timeline += "play:${device.name.lowercase()}:${cue.role}:${String(audio.bytes).removePrefix("AUDIO:")}"
            if (hold != null && cue.role == holdRole) {
                try {
                    hold.await()
                } catch (cancelled: CancellationException) {
                    timeline += "stopped:${cue.role}:${cue.text}"
                    throw cancelled
                }
            }
        }

    /** These tests carry fake transcripts inside the "audio" bytes, so the acoustic gate (AudioInputGateTest) is bypassed. */
    private val passThrough: (ByteArray, String) -> AudioInputVerdict = { _, _ -> AudioInputVerdict.USABLE }

    private fun orchestrator() = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
        config = { VoiceTurnConfig("router_session", allowlist, playback) }, listener = playedListener)

    /** [say] makes the fake transcriber return those words for this request (default: [transcript]). */
    private fun request(turnId: String, origin: VoiceOrigin, sink: PlaybackSink = sinkFor(origin), say: String? = null) =
        VoiceTurnRequest(turnId, origin, say?.let { "$SAY$it".toByteArray() } ?: byteArrayOf(1, 2, 3), "audio/wav", sink)

    private suspend fun waitFor(what: String, condition: () -> Boolean) {
        withTimeout(5_000) { while (!condition()) delay(5) }
        assertTrue(what, condition())
    }

    @Test fun playbackChoicesApplyToEveryRoleFromBothOrigins() = runBlocking {
        val devices = FakeDevices(listOf(Gear.speaker, Gear.bleSpeaker, Gear.a2dp))
        val named = VoiceOutput.Device(Gear.bleSpeaker.outputKey())
        for (origin in VoiceOrigin.values()) for (choice in listOf(VoiceOutput.None, VoiceOutput.Default, VoiceOutput.Phone,
            VoiceOutput.Watch, VoiceOutput.Headset, named)) {
            timeline.clear()
            played.clear()
            val finals = mutableListOf<com.rumi.hermesvoice.core.notify.FinalReply>()
            val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
                config = { VoiceTurnConfig("router_session", allowlist, ResponsePlaybackSettings(true,true)) }, listener = playedListener,
                headset = HeadsetPolicy({ false }, devices) { choice }, privateSink = sinkFor(VoiceOrigin.PHONE),
                watchTarget = { PlaybackTarget(VoiceOrigin.WATCH, sinkFor(VoiceOrigin.WATCH)) }, finalReply = { finals.add(it) })
            assertTrue(core.run(request("choice", origin)) is VoiceTurnOutcome.Completed)
            if (choice == VoiceOutput.None) {
                assertTrue(timeline.none { it.startsWith("speak:") || it.startsWith("play:") })
                assertFalse(finals.single().quiet)
                assertFalse(finals.single().heard)
                continue
            }
            val target = when (choice) {
                VoiceOutput.Default -> origin
                VoiceOutput.Watch -> VoiceOrigin.WATCH
                else -> VoiceOrigin.PHONE
            }
            val endpoint = when (choice) {
                VoiceOutput.Headset -> Gear.a2dp
                VoiceOutput.Phone -> Gear.speaker
                named -> Gear.bleSpeaker
                else -> null
            }
            assertEquals(listOf(SpokenRole.ACK, SpokenRole.FIRST, SpokenRole.MIDDLE, SpokenRole.FINAL), played.map { it.role })
            assertTrue(played.all { it.device == target && it.headset == endpoint })
            assertEquals(endpoint == Gear.a2dp || endpoint == Gear.bleSpeaker, finals.single().quiet)
        }
    }

    @Test fun aMissingTargetNeverSynthesizesAndReplayUnderNoneGivesAReason() = runBlocking {
        var choice: VoiceOutput = VoiceOutput.Headset
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough, laterScope = this,
            config = { VoiceTurnConfig("router_session", allowlist, playback) },
            headset = HeadsetPolicy({ true }, FakeDevices()) { choice }, privateSink = sinkFor(VoiceOrigin.PHONE))
        for (missing in listOf(VoiceOutput.Headset, VoiceOutput.Watch, VoiceOutput.Device(Gear.a2dp.outputKey()))) {
            choice = missing
            val outcome = core.run(request(missing.encode(), VoiceOrigin.PHONE))
            assertEquals(HeadsetText.OUTPUT_MISSING, (outcome as VoiceTurnOutcome.DeliveredResponseFailed).note)
        }
        choice = VoiceOutput.None
        var note = ""
        core.replayAudio(core.unplayedReplies.value.first().identity) { heard, reason -> assertFalse(heard); note = reason }
        assertEquals(HeadsetText.PLAYBACK_OFF, note)
        assertTrue(timeline.none { it.startsWith("speak:") || it.startsWith("play:") })
    }

    @Test fun mutingAnAcknowledgementStillDeliversAndStopsSynthesisOfTheAnswer() = runBlocking {
        var choice: VoiceOutput = VoiceOutput.Phone
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
            config = { VoiceTurnConfig("router_session", allowlist, playback) },
            headset = HeadsetPolicy({ true }, FakeDevices()) { choice },
            privateSink = sinkFor(VoiceOrigin.PHONE, CompletableDeferred(), SpokenRole.ACK))
        val turn = async { core.run(request("mute-ack", VoiceOrigin.WATCH)) }
        waitFor("ack started") { timeline.any { it.startsWith("play:phone:ACK") } }
        choice = VoiceOutput.None
        core.onVoiceOutputChanged()
        assertTrue(withTimeout(5000) { turn.await() } is VoiceTurnOutcome.Completed)
        assertTrue(timeline.any { it.startsWith("stopped:ACK") })
        assertEquals(1, timeline.count { it.startsWith("speak:") })
    }

    @Test fun mutingTypedAudioAndManualReplayStopsBothWithoutFallingBack() = runBlocking {
        var choice: VoiceOutput = VoiceOutput.Headset
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough, laterScope = this,
            config = { VoiceTurnConfig("router_session", allowlist, playback) },
            headset = HeadsetPolicy({ true }, FakeDevices(listOf(Gear.speaker, Gear.a2dp))) { choice },
            privateSink = sinkFor(VoiceOrigin.PHONE),
            watchTarget = { PlaybackTarget(VoiceOrigin.WATCH, sinkFor(VoiceOrigin.WATCH, CompletableDeferred(), SpokenRole.FINAL)) })
        val typed = CompletableDeferred<Boolean>()
        assertTrue(core.speakTypedFinal("typed", sinkFor(VoiceOrigin.PHONE, CompletableDeferred(), SpokenRole.FINAL), "answer") {
                heard, _, _ -> typed.complete(heard)
        })
        waitFor("typed audio") { "play:phone:FINAL:answer" in timeline }
        choice = VoiceOutput.None
        core.onVoiceOutputChanged()
        assertFalse(withTimeout(5000) { typed.await() })
        choice = VoiceOutput.Watch
        core.onVoiceOutputChanged()
        val replay = CompletableDeferred<Boolean>()
        assertTrue(core.replayAudio(core.unplayedReplies.value.single().identity) { heard, _ -> replay.complete(heard) })
        waitFor("watch replay") { "play:watch:FINAL:answer" in timeline }
        choice = VoiceOutput.None
        core.onVoiceOutputChanged()
        assertFalse(withTimeout(5000) { replay.await() })
        assertEquals(2, timeline.count { it == "stopped:FINAL:answer" })
    }

    @Test fun aChangeWhilePlayingWithdrawsTheWatchAndNoneCannotResume() = runBlocking {
        for (next in listOf(VoiceOutput.None, VoiceOutput.Phone)) {
            timeline.clear()
            var choice: VoiceOutput = VoiceOutput.Default
            val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
                config = { VoiceTurnConfig("router_session", allowlist, playback) },
                headset = HeadsetPolicy({ false }, FakeDevices()) { choice }, privateSink = sinkFor(VoiceOrigin.PHONE))
            val task = async { core.run(request("change", VoiceOrigin.WATCH, sinkFor(VoiceOrigin.WATCH, CompletableDeferred(), SpokenRole.FINAL))) }
            waitFor("final begun") { "play:watch:FINAL:final" in timeline }
            choice = next
            core.onVoiceOutputChanged()
            if (next == VoiceOutput.None) {
                choice = VoiceOutput.Phone
                core.onVoiceOutputChanged()
            }
            assertTrue(withTimeout(5000) { task.await() } is VoiceTurnOutcome.Completed)
            assertTrue("stopped:FINAL:final" in timeline)
            assertEquals(next == VoiceOutput.Phone, "play:phone:FINAL:final" in timeline)
        }
    }

    @Test fun losingANamedOutputBeforeOrDuringAReplyNeverMovesIt() = runBlocking {
        for (before in listOf(true, false)) {
            timeline.clear()
            val devices = FakeDevices(listOf(Gear.speaker, Gear.a2dp, Gear.wiredHeadset))
            val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
                config = { VoiceTurnConfig("router_session", allowlist, playback) },
                headset = HeadsetPolicy({ true }, devices) { VoiceOutput.Device(Gear.a2dp.outputKey()) },
                privateSink = PlaybackSink { _, cue ->
                    assertEquals(Gear.a2dp, cue.headset)
                    if (before || cue.role == SpokenRole.FINAL) devices.connect(Gear.wiredHeadset)
                    if (cue.role == SpokenRole.FINAL) throw HermesPlaybackException(HeadsetText.PLAYBACK_LOST)
                })
            assertTrue(core.run(request("lost", VoiceOrigin.WATCH)) is VoiceTurnOutcome.DeliveredResponseFailed)
            assertEquals(!before, "speak:final" in timeline)
            assertTrue(timeline.none { it.startsWith("play:") })
        }
    }

    @Test fun defaultWithoutAHeadsetKeepsTheSendersSinkAndOrdinaryReplyAlerts() = runBlocking {
        for (enabled in listOf(true, false)) for (origin in VoiceOrigin.values()) {
            played.clear()
            val alerts = mutableListOf<com.rumi.hermesvoice.core.notify.FinalReply>()
            val sink = sinkFor(origin)
            val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
                config = { VoiceTurnConfig("router_session", allowlist, playback) }, listener = playedListener,
                headset = HeadsetPolicy({ enabled }, FakeDevices()), privateSink = PlaybackSink { _, _ -> error("wrong sink") },
                finalReply = { alerts.add(it) })
            assertTrue(core.run(request("default", origin, sink)) is VoiceTurnOutcome.Completed)
            assertEquals(listOf(SpokenRole.ACK, SpokenRole.FINAL), played.map { it.role })
            assertTrue(played.all { it.device == origin && it.headset == null })
            assertTrue(alerts.single().sink === sink)
            assertFalse(alerts.single().quiet)
        }
    }

    @Test fun defaultChecksATypedAnswersHeadsetAfterThePhoneMicrophoneIsReleased() = runBlocking {
        val devices = FakeDevices(listOf(Gear.a2dp))
        val ownership = AudioOwnership()
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough, laterScope = this,
            config = { VoiceTurnConfig("router_session", allowlist, playback) }, ownership = ownership,
            headset = HeadsetPolicy({ true }, devices), listener = playedListener)
        val claim = ownership.claimMicrophone(VoiceOrigin.PHONE)
        val done = CompletableDeferred<Boolean>()
        try {
            assertTrue(core.speakTypedFinal("waiting", sinkFor(VoiceOrigin.PHONE), "typed") { ok, _, _ -> done.complete(ok) })
            devices.disconnectAll()
            delay(100)
            assertFalse(done.isCompleted)
            assertTrue(timeline.isEmpty())
            devices.connect(Gear.wiredHeadphones)
        } finally { claim.release() }
        assertTrue(withTimeout(5000) { done.await() })
        assertEquals(Gear.wiredHeadphones, played.single().headset)
    }

    @Test fun followupsWaitForThePlaybackDevicesMicrophoneOnly() = runBlocking {
        val ownership = AudioOwnership()
        for (choice in listOf(VoiceOutput.Phone, VoiceOutput.Watch)) {
            val output = if (choice == VoiceOutput.Phone) VoiceOrigin.PHONE else VoiceOrigin.WATCH
            val origin = VoiceOrigin.values().single { it != output }
            val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough, ownership = ownership,
                config = { VoiceTurnConfig("router_session", allowlist, playback) },
                headset = HeadsetPolicy({ false }, FakeDevices()) { choice }, privateSink = sinkFor(VoiceOrigin.PHONE),
                watchTarget = { PlaybackTarget(VoiceOrigin.WATCH, sinkFor(VoiceOrigin.WATCH)) })
            val target = PlaybackTarget(origin, sinkFor(origin))
            val blocked = ownership.claimMicrophone(output)
            try {
                assertFalse(core.speakFollowup(target, "session", 1, "blocked", startWithinMs = 50L, ownReply = true))
            } finally { blocked.release() }
            val other = ownership.claimMicrophone(origin)
            try {
                assertTrue(core.speakFollowup(target, "session", 2, "allowed", startWithinMs = 1000L, ownReply = true))
            } finally { other.release() }
            assertTrue("play:${output.name.lowercase()}:FINAL:allowed" in timeline)
        }
        assertFalse("speak:blocked" in timeline)
    }

    @Test fun laterArrivalsUseTheOutputOnlyWhenConsentedAndAvailable() = runBlocking {
        laterAnswer = "later"
        val devices = FakeDevices(listOf(Gear.speaker, Gear.a2dp))
        for (enabled in listOf(true, false)) for (optedIn in listOf(true, false)) {
            for (choice in listOf(VoiceOutput.None, VoiceOutput.Phone, VoiceOutput.Watch, VoiceOutput.Headset,
                    VoiceOutput.Device(Gear.a2dp.outputKey()), VoiceOutput.Device(Gear.bleSpeaker.outputKey()))) {
                played.clear()
                timeline.clear()
                coroutineScope {
                    val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
                        config = { VoiceTurnConfig("router_session", allowlist, playback) }, laterScope = this,
                        listener = playedListener, laterEnabled = { optedIn },
                        headset = HeadsetPolicy({ enabled }, devices) { choice }, privateSink = sinkFor(VoiceOrigin.PHONE),
                        watchTarget = { PlaybackTarget(VoiceOrigin.WATCH, sinkFor(VoiceOrigin.WATCH)) })
                    core.run(request("later", VoiceOrigin.WATCH))
                }
                val heard = when (choice) {
                    VoiceOutput.None, VoiceOutput.Device(Gear.bleSpeaker.outputKey()) -> false
                    VoiceOutput.Phone, VoiceOutput.Watch -> optedIn
                    else -> enabled || optedIn
                }
                assertEquals(heard, "speak:later" in timeline)
                val later = played.filter { it.later }
                assertEquals(if (heard) 1 else 0, later.size)
                if (heard) assertEquals(if (choice == VoiceOutput.Watch) VoiceOrigin.WATCH else VoiceOrigin.PHONE, later.single().device)
            }
        }
    }

    @Test fun selectingAnOutputDoesNotByItselfSpeakTypedOrLaterReplies() = runBlocking {
        val devices = FakeDevices(listOf(Gear.speaker, Gear.a2dp))
        for (choice in listOf(VoiceOutput.None, VoiceOutput.Phone, VoiceOutput.Watch, VoiceOutput.Headset, VoiceOutput.Device(Gear.a2dp.outputKey()))) {
            val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough, laterScope = this,
                config = { VoiceTurnConfig("router_session", allowlist, playback) },
                headset = HeadsetPolicy({ false }, devices) { choice }, privateSink = sinkFor(VoiceOrigin.PHONE))
            val target = PlaybackTarget(VoiceOrigin.PHONE, sinkFor(VoiceOrigin.PHONE))
            assertFalse(core.speakTypedFinal("typed", target.sink, "typed") { _, _, _ -> error("unexpected") })
            assertFalse(core.speakFollowup(target, "session", 1L, "later"))
        }
        assertTrue(timeline.isEmpty())
    }

    @Test fun aDuplicateOwnFinalStillHandsOffCanonicalCustody() = runBlocking {
        destinationScripts[transcript] = Channel<RecipientEvent>(1).apply {
            trySend(RecipientEvent.Complete("canonical final", "complete", 12, "same-final"))
        }
        val final = CompletableDeferred<com.rumi.hermesvoice.core.notify.FinalReply>()
        val output = object : TurnOutput {
            override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) {
                route.accept(PlaybackTarget(request.origin, request.sink))
            }
            override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean) =
                AutomaticReplyResult.DUPLICATE
        }
        val ns = "test-scope"
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
            config = { VoiceTurnConfig("router_session", allowlist, playback) }, turnOutput = output,
            finalReply = { final.complete(it) }, replyNamespace = { ns })
        assertTrue(core.run(request("duplicate-final", VoiceOrigin.PHONE)) is VoiceTurnOutcome.Completed)
        val saved = withTimeout(5_000) { final.await() }
        assertEquals(12L, saved.canonicalRowId)
        assertEquals(ns, saved.namespace)
        assertEquals("work_session", saved.storedSessionId)
        assertTrue(saved.heard)
        assertFalse(timeline.contains("speak:canonical final"))
    }

    @Test fun aMissingPlaybackRouteUsesTheRequestsOwnSinkForItsAck() = runBlocking {
        val route = PlaybackRoute()
        val output = object : TurnOutput {
            override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) { route.clear() }
            override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean) =
                AutomaticReplyResult.TEXT
        }
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
            config = { VoiceTurnConfig("router_session", allowlist, playback) }, turnOutput = output, playbackRoute = route)
        core.run(request("missing-route", VoiceOrigin.WATCH))
        assertTrue(timeline.contains("play:watch:ACK:Sending to work."))
        assertTrue(timeline.contains("submit:work_session:$transcript"))
    }

    @Test fun outputAdmissionHookIgnoresRefusalsAndDuplicates() = runBlocking {
        val admitted = mutableListOf<VoiceOrigin>()
        val output = object : TurnOutput {
            override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) {
                admitted += request.origin
                route.accept(PlaybackTarget(request.origin, request.sink))
            }
            override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean) =
                if (play(false, { true }, {})) AutomaticReplyResult.PLAYED else AutomaticReplyResult.TEXT
        }
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
            config = { VoiceTurnConfig("router_session", allowlist, playback) }, turnOutput = output,
            admission = { if (it.turnId == "refused") "busy" else null })
        val watch = VoiceOrigin.WATCH
        core.run(request("refused",watch))
        core.run(VoiceTurnRequest("targetless",watch,byteArrayOf(1),"audio/wav",sinkFor(watch),routing=TurnRouting.Direct(null)))
        assertTrue(admitted.isEmpty())
        core.run(request("accepted",VoiceOrigin.PHONE))
        core.run(request("accepted",watch))
        assertEquals(listOf(VoiceOrigin.PHONE),admitted)
    }

    @Test
    fun `full turn plays the ack before delivering the original transcript`() = runBlocking {
        val outcome = orchestrator().run(request("t1", VoiceOrigin.PHONE))
        assertEquals(
            listOf("transcribe", "route", "speak:Sending to work.", "play:phone:ACK:Sending to work.",
                "submit:work_session:move my meeting", "speak:final", "play:phone:FINAL:final"),
            timeline.toList(),
        )
        outcome as VoiceTurnOutcome.Completed
        assertEquals("move my meeting", outcome.route.originalTranscript)
        assertEquals(listOf(SpokenRole.FINAL), outcome.spoken)
    }

    @Test
    fun `a missing router ack still blocks speech and delivery`() = runBlocking {
        routingReply = """{"action":"route","destination":"work","request":"Move my meeting."}"""
        val outcome = orchestrator().run(request("missing-ack", VoiceOrigin.PHONE))
        assertEquals("routing_ack_missing", (outcome as VoiceTurnOutcome.RoutingRejected).reason)
        assertEquals(listOf("transcribe", "route"), timeline.toList())
    }

    @Test
    fun `custom Korean ack finishes on the Watch before submission and configured responses`() = runBlocking {
        val ack = "팀 일정 대화로 보냅니다. 검토만 요청할게요."
        routingReply = """{"action":"route","destination":"work","request":"Move my meeting.","ack":"$ack"}"""
        playback = ResponsePlaybackSettings(playFirstResponse = true, playMiddleResponses = true)
        val finish = CompletableDeferred<Unit>()
        val sink = sinkFor(VoiceOrigin.WATCH, finish, SpokenRole.ACK)
        val turn = async { orchestrator().run(request("ko-route", VoiceOrigin.WATCH, sink, "회의 시간 바꿔 줘")) }
        waitFor("ack started") { timeline.any { it.startsWith("play:watch:ACK:") } }
        val beforeFinish = timeline.toList()
        finish.complete(Unit)
        val outcome = turn.await() as VoiceTurnOutcome.Completed
        assertEquals(listOf("transcribe", "route", "speak:$ack", "play:watch:ACK:$ack"), beforeFinish)
        assertEquals(beforeFinish + listOf("submit:work_session:Move my meeting.", "speak:first", "play:watch:FIRST:first",
            "speak:middle", "play:watch:MIDDLE:middle", "speak:final", "play:watch:FINAL:final"), timeline.toList())
        assertEquals(AssembledRoute("ko-route", VoiceOrigin.WATCH, "회의 시간 바꿔 줘", DestinationEntry("work", "work_session"),
            ack, request = "Move my meeting."), outcome.route)
        assertEquals(PlaybackCue("ko-route", VoiceOrigin.WATCH, SpokenRole.ACK, 0, ack), played.first())
    }

    @Test
    fun `only exact repeated standard confirmations for the chosen alias collapse`() = runBlocking {
        for (standard in listOf("Sending to work.", "work 대화로 보냅니다.")) {
            for (ack in listOf(standard, "$standard $standard")) {
                timeline.clear()
                routingReply = """{"destination":"work","ack":"$ack"}"""
                val outcome = orchestrator().run(request("standard", VoiceOrigin.PHONE)) as VoiceTurnOutcome.Completed
                assertEquals(standard, outcome.route.ackText)
                assertEquals(listOf("speak:$standard", "play:phone:ACK:$standard"), timeline.subList(2, 4))
            }
        }
    }

    @Test
    fun `router language, repeated custom content and near matches survive validation`() = runBlocking {
        for (ack in listOf("On it.", "Sending to work. For review only.", "Sending to work. Sending to work. Draft only.",
            "Sending to home. Sending to home.", "Sending to work. Sending to Work.", "확인만 합니다. 확인만 합니다.",
            "I'll send your request to move your meeting to the work conversation.")) {
            timeline.clear()
            routingReply = """{"destination":"work","ack":"$ack"}"""
            val outcome = orchestrator().run(request("custom", VoiceOrigin.WATCH, say = "회의 시간 바꿔 줘")) as VoiceTurnOutcome.Completed
            assertEquals(ack, outcome.route.ackText)
            assertEquals(listOf("speak:$ack", "play:watch:ACK:$ack"), timeline.subList(2, 4))
        }
    }

    private suspend fun checkCreatedAck(words: String, title: String, expected: String) {
        routingReply = """{"action":"create","title":"Suggested","alias":"plants","request":"Plant tomatoes."}"""
        val creator = object : RecipientCreator {
            override fun previous(turnId: String) = null
            override suspend fun create(turnId: String, intent: CreateIntent, request: String): CreatedRecipient {
                timeline += "create"
                return CreatedRecipient(DestinationEntry("garden", "new_session"), title)
            }
            override suspend fun requireDeliverable(storedSessionId: String) { timeline += "verify:$storedSessionId" }
            override suspend fun markSubmitted(turnId: String) = true
        }
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough, recipientCreator = creator,
            config = { VoiceTurnConfig("router_session", allowlist, playback) })
        val outcome = core.run(request("create", VoiceOrigin.WATCH, say = words)) as VoiceTurnOutcome.Completed
        assertEquals(listOf("transcribe", "route", "create", "speak:$expected", "play:watch:ACK:$expected",
            "verify:new_session", "submit:new_session:Plant tomatoes.", "speak:final", "play:watch:FINAL:final"), timeline.toList())
        assertTrue(outcome.route.created)
        assertEquals(expected, outcome.route.ackText)
    }

    @Test
    fun `English create names the verified title and assigned alias`() = runBlocking {
        checkCreatedAck("plant tomatoes", "Garden plans", "Sending to new chat Garden plans, alias garden.")
    }

    @Test
    fun `Korean create names the verified title and assigned alias`() = runBlocking {
        checkCreatedAck("토마토 심기", "텃밭 계획", "새 대화 텃밭 계획, 별칭 garden에 보냅니다.")
    }

    @Test
    fun `create speaks a matching title or fallback alias only once after cleaning`() {
        for (title in listOf("garden", "  \"garden\"  ", "  ", "'\u202e \"")) {
            assertEquals("Sending to new chat garden.", CreateAck.compose(title, "garden", "plant tomatoes"))
            assertEquals("새 대화 garden에 보냅니다.", CreateAck.compose(title, "garden", "토마토 심기"))
        }
        assertEquals("Sending to new chat Trip.", CreateAck.compose("Trip", "trip", "pack bags"))
    }

    @Test
    fun `car Bluetooth with Use headset on leaves the Watch ack and final public`() = runBlocking {
        for (kind in listOf(DeviceClass.CAR_AUDIO, DeviceClass.HANDSFREE)) {
            played.clear()
            val settings = AppSettings(InMemoryKeyValueStore()).apply { useHeadset = true }
            val devices = FakeDevices()
            val policy = HeadsetPolicy({ settings.useHeadset }, devices.withBluetoothClasses { kind })
            val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
                config = { VoiceTurnConfig("router_session", allowlist, playback) }, listener = playedListener,
                headset = policy, privateSink = PlaybackSink { _, _ -> error("unexpected Phone playback") })
            val states = mutableListOf<Boolean>()
            PrivateAudioMonitor(policy) { active ->
                states += active
                core.onPrivateOutputChanged(active)
            }.use { monitor ->
                monitor.refresh()
                devices.connect(Gear.carA2dp, Gear.scoOut.copy(address = Gear.carA2dp.address),
                    inputs = listOf(Gear.scoIn.copy(address = Gear.carA2dp.address)))
                assertTrue(core.run(request("car-$kind", VoiceOrigin.WATCH)) is VoiceTurnOutcome.Completed)
                assertEquals(listOf(SpokenRole.ACK, SpokenRole.FINAL), played.map { it.role })
                assertTrue(played.all { it.device == VoiceOrigin.WATCH && it.headset == null })
                assertEquals(listOf(false), states)
            }
        }
    }

    @Test
    fun `a bound transient failure skips the ack and retries the final twice without Watch fallback`() = runBlocking {
        val attempts = mutableListOf<SpokenRole>()
        val policy = HeadsetPolicy({ true }, FakeDevices(listOf(Gear.a2dp)))
        val core = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
            config = { VoiceTurnConfig("router_session", allowlist, playback) }, headset = policy,
            audioPolicy = AudioRecoveryPolicy(backoffMs = listOf(0L, 0L)),
            privateSink = PlaybackSink { _, cue ->
                assertEquals(Gear.a2dp, cue.headset)
                attempts += cue.role
                throw HermesPlaybackTransientException(HeadsetText.PLAYBACK_UNROUTED)
            })
        val outcome = core.run(request("private-retry", VoiceOrigin.WATCH))
        assertTrue(outcome is VoiceTurnOutcome.DeliveredResponseFailed)
        assertEquals(listOf(SpokenRole.ACK, SpokenRole.FINAL, SpokenRole.FINAL, SpokenRole.FINAL), attempts)
        assertEquals(1, timeline.count { it == "speak:final" })
        assertTrue(timeline.none { it.startsWith("play:watch:") })
    }

    @Test
    fun `settings matrix is identical for phone and watch origins`() = runBlocking {
        val expected = mapOf(
            ResponsePlaybackSettings(false, false) to listOf(SpokenRole.FINAL),
            ResponsePlaybackSettings(true, false) to listOf(SpokenRole.FIRST, SpokenRole.FINAL),
            ResponsePlaybackSettings(false, true) to listOf(SpokenRole.MIDDLE, SpokenRole.FINAL),
            ResponsePlaybackSettings(true, true) to listOf(SpokenRole.FIRST, SpokenRole.MIDDLE, SpokenRole.FINAL),
        )
        var n = 0
        for ((settings, roles) in expected) for (origin in VoiceOrigin.values()) {
            playback = settings
            timeline.clear()
            val outcome = orchestrator().run(request("t${n++}", origin)) as VoiceTurnOutcome.Completed
            assertEquals("$settings/$origin", roles, outcome.spoken)
            val plays = timeline.filter { it.startsWith("play:") }
            assertEquals("play:${origin.name.lowercase()}:ACK:Sending to work.", plays.first())
            assertEquals(roles.size + 1, plays.size)
            assertTrue(plays.all { it.startsWith("play:${origin.name.lowercase()}:") })
        }
    }

    @Test
    fun `non-allowlisted alias fails closed with no ack and no delivery`() = runBlocking {
        routingReply = """{"destination":"finance","ack":"Sending to finance.","session_id":"finance_session"}"""
        val outcome = orchestrator().run(request("t1", VoiceOrigin.WATCH))
        assertEquals(VoiceTurnOutcome.RoutingRejected("move my meeting", "routing_destination_not_allowlisted"), outcome)
        assertEquals(listOf("transcribe", "route"), timeline.toList())
    }

    @Test
    fun `ack that cannot be spoken blocks delivery`() = runBlocking {
        failSpeakFor = "Sending to work."
        val outcome = orchestrator().run(request("t1", VoiceOrigin.PHONE))
        outcome as VoiceTurnOutcome.NotDelivered
        assertEquals(VoiceTurnStage.ACKNOWLEDGING, outcome.stage)
        assertFalse(timeline.any { it.startsWith("submit:") })
    }

    @Test
    fun `ack playback failure on the device blocks delivery`() = runBlocking {
        val sink = PlaybackSink { _, cue -> if (cue.role == SpokenRole.ACK) throw HermesPlaybackException("watch did not confirm playback") }
        val outcome = orchestrator().run(request("t1", VoiceOrigin.WATCH, sink))
        assertEquals(VoiceTurnStage.ACKNOWLEDGING, (outcome as VoiceTurnOutcome.NotDelivered).stage)
        assertFalse(timeline.any { it.startsWith("submit:") })
        assertTrue("an unconfirmed playback is never reported as played", played.isEmpty())
    }

    @Test
    fun `blank transcript never reaches the router`() = runBlocking {
        transcript = "  "
        assertEquals(VoiceTurnOutcome.NoSpeech, orchestrator().run(request("t1", VoiceOrigin.PHONE)))
        assertEquals(listOf("transcribe"), timeline.toList())
    }

    @Test
    fun `replayed turn id is processed once`() = runBlocking {
        val orchestrator = orchestrator()
        orchestrator.run(request("same", VoiceOrigin.WATCH))
        assertEquals(VoiceTurnOutcome.Duplicate("same"), orchestrator.run(request("same", VoiceOrigin.WATCH)))
        assertEquals(1, timeline.count { it.startsWith("submit:") })
    }

    @Test
    fun `unattributable delivery speaks nothing beyond the ack`() = runBlocking {
        destinationStatus = "queued"
        destinationAttributable = false
        val outcome = orchestrator().run(request("t1", VoiceOrigin.PHONE))
        assertEquals("queued", (outcome as VoiceTurnOutcome.DeliveredUnattributed).submitStatus)
        assertEquals(listOf("play:phone:ACK:Sending to work."), timeline.filter { it.startsWith("play:") })
    }

    @Test
    fun `failed middle playback does not suppress the final`() = runBlocking {
        playback = ResponsePlaybackSettings(true, true)
        failSpeakFor = "middle"
        val outcome = orchestrator().run(request("t1", VoiceOrigin.PHONE)) as VoiceTurnOutcome.Completed
        assertEquals(listOf(SpokenRole.FIRST, SpokenRole.FINAL), outcome.spoken)
    }

    @Test
    fun `failed final is reported, not hidden`() = runBlocking {
        failSpeakFor = "final"
        val outcome = orchestrator().run(request("t1", VoiceOrigin.PHONE))
        assertTrue(outcome is VoiceTurnOutcome.DeliveredResponseFailed)
    }

    // v19 migration of "a newer turn's ack interrupts the older turn's response playback": the older reply is an
    // independent request now. It is never interrupted nor superseded: the newer request is accepted at once, its
    // acknowledgement waits for the audio that is playing, goes before the older reply that is still waiting, and
    // both requests complete.
    @Test
    fun `a newer turn's ack waits for the older turn's response playback instead of interrupting it`() = runBlocking {
        playback = ResponsePlaybackSettings(playFirstResponse = true)
        val olderEvents = Channel<RecipientEvent>(Channel.UNLIMITED)
        destinationScripts["older words"] = olderEvents
        val hold = CompletableDeferred<Unit>()
        val orchestrator = orchestrator()

        transcript = "older words"
        val older = async { orchestrator.run(request("t-old", VoiceOrigin.WATCH, sinkFor(VoiceOrigin.WATCH, hold, SpokenRole.FIRST))) }
        olderEvents.send(RecipientEvent.Interim("older first"))
        while (timeline.none { it == "play:watch:FIRST:older first" }) delay(5)

        transcript = "newer words"
        val newer = async { orchestrator.run(request("t-new", VoiceOrigin.PHONE)) }
        olderEvents.send(RecipientEvent.Complete("older final", "complete"))
        delay(300)
        assertFalse("the audio that plays is not stopped", timeline.any { it.startsWith("stopped:") })
        assertFalse("the newer ack waits for it", timeline.contains("play:phone:ACK:Sending to work."))
        hold.complete(Unit)

        val olderOutcome = older.await()
        val newerOutcome = newer.await()
        assertTrue("$olderOutcome", olderOutcome is VoiceTurnOutcome.Completed)
        assertTrue("$newerOutcome", newerOutcome is VoiceTurnOutcome.Completed)
        val order = timeline.toList()
        assertFalse("never silently dropped", order.none { it.endsWith("FINAL:older final") })
        assertTrue(order.indexOf("play:watch:FIRST:older first") < order.indexOf("play:phone:ACK:Sending to work."))
        assertEquals(listOf("submit:work_session:older words", "submit:work_session:newer words"),
            order.filter { it.startsWith("submit:") })
    }

    @Test
    fun `a newer voice request from the other device takes the older turn's unplayed final, both directions`() = runBlocking {
        for ((older, newer) in listOf(VoiceOrigin.WATCH to VoiceOrigin.PHONE, VoiceOrigin.PHONE to VoiceOrigin.WATCH)) {
            timeline.clear()
            played.clear()
            val o = older.name.lowercase()
            val n = newer.name.lowercase()
            val olderEvents = Channel<RecipientEvent>(Channel.UNLIMITED)
            destinationScripts["$o words"] = olderEvents
            val newerGate = CompletableDeferred<Unit>()
            transcribeGates["$n words"] = newerGate
            val orchestrator = orchestrator()

            val olderTurn = async { orchestrator.run(request("t-$o", older, say = "$o words")) }
            waitFor("older delivered") { timeline.contains("submit:work_session:$o words") }
            // The newer request is accepted (it is the latest voice sender) while still transcribing.
            val newerTurn = async { orchestrator.run(request("t-$n", newer, say = "$n words")) }
            waitFor("newer accepted") { orchestrator.playbackRoute.current()?.device == newer }
            olderEvents.send(RecipientEvent.Complete("$o final", "complete"))
            val olderOutcome = olderTurn.await()
            newerGate.complete(Unit)
            val newerOutcome = newerTurn.await()

            assertTrue("$olderOutcome", olderOutcome is VoiceTurnOutcome.Completed)
            assertTrue("$newerOutcome", newerOutcome is VoiceTurnOutcome.Completed)
            assertEquals("$older→$newer", listOf("play:$o:ACK:Sending to work.", "play:$n:FINAL:$o final",
                "play:$n:ACK:Sending to work.", "play:$n:FINAL:final"), timeline.filter { it.startsWith("play:") })
            val retargeted = played.single { it.text == "$o final" }
            assertEquals(older, retargeted.origin)
            assertEquals(newer, retargeted.device)
        }
    }

    @Test
    fun `a voice request accepted before an older turn's ack handoff takes that ack`() = runBlocking {
        val olderGate = CompletableDeferred<Unit>()
        val newerGate = CompletableDeferred<Unit>()
        transcribeGates["watch words"] = olderGate
        transcribeGates["phone words"] = newerGate
        val orchestrator = orchestrator()

        val older = async { orchestrator.run(request("t-watch", VoiceOrigin.WATCH, say = "watch words")) }
        waitFor("watch accepted") { orchestrator.playbackRoute.current()?.device == VoiceOrigin.WATCH }
        val newer = async { orchestrator.run(request("t-phone", VoiceOrigin.PHONE, say = "phone words")) }
        waitFor("phone accepted") { orchestrator.playbackRoute.current()?.device == VoiceOrigin.PHONE }
        olderGate.complete(Unit)
        assertTrue(older.await() is VoiceTurnOutcome.Completed)
        newerGate.complete(Unit)
        assertTrue(newer.await() is VoiceTurnOutcome.Completed)

        assertFalse("nothing plays on the watch once the phone is the latest sender", timeline.any { it.startsWith("play:watch:") })
        assertEquals(listOf("t-watch:ACK", "t-watch:FINAL", "t-phone:ACK", "t-phone:FINAL"),
            played.map { "${it.turnId}:${it.role}" })
        assertTrue(played.all { it.device == VoiceOrigin.PHONE })
        assertEquals(listOf("submit:work_session:watch words", "submit:work_session:phone words"),
            timeline.filter { it.startsWith("submit:") })
    }

    @Test
    fun `a replayed voice upload does not move playback back to its device`() = runBlocking {
        val orchestrator = orchestrator()
        orchestrator.run(request("watch-turn", VoiceOrigin.WATCH))
        orchestrator.run(request("phone-turn", VoiceOrigin.PHONE))
        assertEquals(VoiceTurnOutcome.Duplicate("watch-turn"), orchestrator.run(request("watch-turn", VoiceOrigin.WATCH)))
        assertEquals(VoiceOrigin.PHONE, orchestrator.playbackRoute.current()?.device)
    }

    @Test
    fun `a voice request with no speech still becomes the playback target`() = runBlocking {
        val olderEvents = Channel<RecipientEvent>(Channel.UNLIMITED)
        destinationScripts["watch words"] = olderEvents
        val orchestrator = orchestrator()
        val older = async { orchestrator.run(request("t-watch", VoiceOrigin.WATCH, say = "watch words")) }
        waitFor("watch delivered") { timeline.contains("submit:work_session:watch words") }
        assertEquals(VoiceTurnOutcome.NoSpeech, orchestrator.run(request("t-phone", VoiceOrigin.PHONE, say = " ")))
        olderEvents.send(RecipientEvent.Complete("watch final", "complete"))
        assertTrue(older.await() is VoiceTurnOutcome.Completed)
        assertEquals("play:phone:FINAL:watch final", timeline.last { it.startsWith("play:") })
    }

    @Test
    fun `invalid configuration fails closed before any network call`() = runBlocking {
        val orchestrator = VoiceTurnOrchestrator(speech, conversations, inputGate = passThrough,
            config = { throw IllegalArgumentException("Hermes direct mode is disabled") })
        val outcome = orchestrator.run(request("t1", VoiceOrigin.PHONE))
        assertTrue(outcome is VoiceTurnOutcome.NotDelivered)
        assertTrue(timeline.isEmpty())
    }

    private companion object {
        const val SAY = "SAY:"
    }
}
