package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.audio.AudioInputVerdict
import com.rumi.hermesvoice.core.net.HermesConversationPort
import com.rumi.hermesvoice.core.net.HermesSpeechGateway
import com.rumi.hermesvoice.core.net.LaterEnd
import com.rumi.hermesvoice.core.net.OutgoingAttachment
import com.rumi.hermesvoice.core.net.SubmittedTurn
import com.rumi.hermesvoice.core.notify.FinalReply
import com.rumi.hermesvoice.core.notify.FinalReplySource
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.EndpointType
import com.rumi.hermesvoice.core.headset.HeadsetDevices
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.voice.AutomaticReply
import com.rumi.hermesvoice.core.voice.AutomaticReplyResult
import com.rumi.hermesvoice.core.voice.PlaybackCue
import com.rumi.hermesvoice.core.voice.PlaybackRoute
import com.rumi.hermesvoice.core.voice.PlaybackTarget
import com.rumi.hermesvoice.core.voice.TurnOutput
import com.rumi.hermesvoice.core.voice.UnplayedReplyStore
import com.rumi.hermesvoice.core.voice.DestinationAllowlist
import com.rumi.hermesvoice.core.voice.DestinationEntry
import com.rumi.hermesvoice.core.voice.PlaybackSink
import com.rumi.hermesvoice.core.voice.RecipientEvent
import com.rumi.hermesvoice.core.voice.TurnRouting
import com.rumi.hermesvoice.core.voice.VoiceTurnConfig
import com.rumi.hermesvoice.core.voice.VoiceTurnListener
import com.rumi.hermesvoice.core.voice.VoiceTurnOrchestrator
import com.rumi.hermesvoice.core.voice.VoiceTurnOutcome
import com.rumi.hermesvoice.core.voice.VoiceTurnRequest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The later-reply window through the real orchestrator's follow: the value a delivered turn is followed with is a SNAPSHOT of the
 * Phone's setting read when its follow starts; the opt-in, Stop, supersession and disconnect keep ending follows as before.
 * The destination is a double that records the window it is asked to follow for.
 */
class LaterReplyWindowFollowTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ended: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val windows: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    private val released = AtomicInteger()
    private val spoken = Collections.synchronizedList(mutableListOf<String>())
    private val arrivals = kotlinx.coroutines.channels.Channel<RecipientEvent.Complete>(1)
    private val providerReads = AtomicInteger()
    private val ends = Collections.synchronizedMap(mutableMapOf<String, CompletableDeferred<LaterEnd>>())

    @After
    fun stop() = scope.cancel()

    private val listener = object : VoiceTurnListener {
        override fun onLaterFollowEnded(turnId: String, reason: String) { ended += "$turnId:$reason" }
    }

    private val speech = object : HermesSpeechGateway {
        override suspend fun transcribe(audio: ByteArray, mimeType: String) = "hello"
        override suspend fun speak(text: String) = SpokenAudio(text.toByteArray(), "audio/mpeg").also { spoken += text }
    }

    private inner class FollowedTurn(private val turnId: String) : SubmittedTurn {
        override val submitStatus = "streaming"
        override val attributable = true
        override suspend fun collect(timeoutMs: Long, onEvent: suspend (RecipientEvent) -> Unit) {
            onEvent(RecipientEvent.Complete("answer", "complete"))
        }

        override suspend fun collectLater(windowMs: Long, onLater: suspend (RecipientEvent.Complete) -> Unit): LaterEnd {
            windows += windowMs
            val end = CompletableDeferred<LaterEnd>().also { ends[turnId] = it }
            return try {
                kotlinx.coroutines.selects.select {
                    end.onAwait { it }
                    arrivals.onReceive { onLater(it); LaterEnd.WINDOW }
                }
            } finally {
                release()
            }
        }

        override fun release() { released.incrementAndGet() }
    }

    private val conversations = object : HermesConversationPort {
        var currentTurnId = ""
        override suspend fun create(source: String, title: String, seedInstruction: String, hidden: Boolean) = throw UnsupportedOperationException()
        override suspend fun submit(storedSessionId: String, text: String, attachments: List<OutgoingAttachment>): SubmittedTurn =
            FollowedTurn(currentTurnId)
    }

    private val entries = listOf(DestinationEntry("work", "work_session"))

    private fun orchestrator(
        enabled: () -> Boolean = { true },
        provider: (() -> Long)? = null,
        fixed: Long = VoiceTurnOrchestrator.LATER_WINDOW_MS,
        output: TurnOutput? = null, headset: HeadsetPolicy? = null, privateSink: PlaybackSink? = null,
        finalReply: (FinalReply) -> Unit = {}, unplayedStore: UnplayedReplyStore? = null,
    ) = VoiceTurnOrchestrator(speech, conversations,
        config = { VoiceTurnConfig(null, DestinationAllowlist.create(entries, null), ResponsePlaybackSettings()) },
        listener = listener, inputGate = { _, _ -> AudioInputVerdict.USABLE }, laterScope = scope, laterWindowMs = fixed,
        laterWindowProvider = provider?.let { read -> { providerReads.incrementAndGet(); read() } }, laterEnabled = enabled, turnOutput = output,
        headset = headset, privateSink = privateSink, finalReply = finalReply, unplayedStore = unplayedStore)

    private fun deliver(orchestrator: VoiceTurnOrchestrator, turnId: String): VoiceTurnOutcome {
        conversations.currentTurnId = turnId
        return runBlocking {
            orchestrator.run(VoiceTurnRequest(turnId, VoiceOrigin.PHONE, byteArrayOf(1, 2, 3), "audio/wav", PlaybackSink { _, _ -> },
                routing = TurnRouting.Direct("work_session")))
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!condition()) delay(5) }
        } catch (_: Exception) {
            throw AssertionError("timed out waiting for $what")
        }
    }

    @Test fun aLaterReplyGoesToTheLiveCallbackWithoutSynthesis() {
        val live = CompletableDeferred<AutomaticReply>()
        val queued = CompletableDeferred<FinalReply>()
        val liveOwner = java.util.concurrent.atomic.AtomicBoolean(false)
        val output = object : TurnOutput {
            override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) {
                route.accept(PlaybackTarget(request.origin, request.sink))
            }
            override fun canOweLaterReplyToLive(request: VoiceTurnRequest) = liveOwner.get()
            override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean): AutomaticReplyResult =
                if (reply.later) { live.complete(reply); AutomaticReplyResult.OWED }
                else if (play(false, { true }, {})) AutomaticReplyResult.PLAYED else AutomaticReplyResult.TEXT
        }
        val core = orchestrator(enabled = { false }, output = output,
            finalReply = { if (it.source == FinalReplySource.LATER) queued.complete(it) })
        deliver(core, "live-later")
        liveOwner.set(true)
        arrivals.trySend(RecipientEvent.Complete("late", "complete", 22, "canonical"))
        runBlocking {
            val item = withTimeout(5_000) { live.await() }
            assertEquals(22L, item.rowId)
            assertEquals("canonical", item.messageUid)
            assertEquals("work_session", item.session)
            assertTrue(withTimeout(5_000) { queued.await() }.quiet)
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
        assertTrue("late" !in spoken)
        assertTrue(core.unplayedReplies.value.isEmpty())
        assertTrue(ended.isEmpty())
    }

    @Test fun aBoundLaterReplyStaysPrivateWhenTheHeadsetIsLostDuringPlayback() {
        val gear = AudioEndpoint(5, EndpointType.WIRED_HEADPHONES)
        val connected = java.util.concurrent.atomic.AtomicBoolean(true)
        val headset = HeadsetPolicy({ true }, object : HeadsetDevices {
            override fun outputs() = if (connected.get()) listOf(gear) else emptyList()
            override fun inputs() = emptyList<AudioEndpoint>()
            override fun watch(onChange: () -> Unit) = AutoCloseable {}
        })
        val store = UnplayedReplyStore(InMemoryKeyValueStore())
        val arrival = CompletableDeferred<FinalReply>()
        val privateSink = PlaybackSink { _, cue ->
            assertEquals(gear, cue.headset)
            if (cue.later) {
                connected.set(false)
                throw HermesPlaybackException("Headset lost during playback")
            }
        }
        val output = object : TurnOutput {
            override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) {
                route.accept(PlaybackTarget(request.origin, request.sink))
            }
            override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean) =
                if (play(reply.later, { true }, {})) AutomaticReplyResult.PLAYED else AutomaticReplyResult.TEXT
        }
        val core = orchestrator(output = output, headset = headset, privateSink = privateSink, unplayedStore = store,
            finalReply = { if (it.source == FinalReplySource.LATER) arrival.complete(it) })
        deliver(core, "private-later")
        arrivals.trySend(RecipientEvent.Complete("private answer", "complete", 22))
        val reply = runBlocking { withTimeout(5_000) { arrival.await() } }
        assertTrue(reply.quiet)
        assertFalse(reply.heard)
        assertNull(reply.sink)
        assertTrue(store.get(reply.identity)!!.private)
        val replay = CompletableDeferred<Boolean>()
        assertTrue(core.replayAudio(reply.identity) { heard, _ -> replay.complete(heard) })
        assertFalse(runBlocking { withTimeout(5_000) { replay.await() } })
        assertEquals(reply.identity, core.unplayedReplies.value.single().identity)
    }

    @Test fun aLiveOnlyLaterReplyThatFallsBackToTextSettlesSilently() = runBlocking {
        val attempted = CompletableDeferred<AutomaticReply>()
        val finals = java.util.concurrent.ConcurrentLinkedQueue<FinalReply>()
        val output = object : TurnOutput {
            override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) {
                route.accept(PlaybackTarget(request.origin, request.sink))
            }
            override fun canOweLaterReplyToLive(request: VoiceTurnRequest) = true
            override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean): AutomaticReplyResult {
                if (!reply.later) return if (play(false, { true }, {})) AutomaticReplyResult.PLAYED else AutomaticReplyResult.TEXT
                attempted.complete(reply)
                return AutomaticReplyResult.TEXT
            }
        }
        val core = orchestrator(enabled = { false }, output = output, finalReply = { finals += it })
        deliver(core, "live-only-later")
        val jobs = scope.coroutineContext[kotlinx.coroutines.Job]!!.children
        // The connection warm-up of the turn shares this scope and can end after the turn. The follow waits for the arrival below.
        withTimeout(5_000) { while (jobs.count() > 1) delay(5) }
        val follow = jobs.single()
        arrivals.send(RecipientEvent.Complete("late", "complete", 22))
        assertTrue(withTimeout(5_000) { attempted.await() }.later)
        withTimeout(5_000) { follow.join() }
        assertEquals(listOf(FinalReplySource.OWN), finals.map { it.source })
        assertTrue(core.unplayedReplies.value.isEmpty())
        assertTrue(ended.isEmpty())
    }

    @Test fun aRetriedOwnFinalKeepsItsOriginalHeadsetBinding() {
        val gear = AudioEndpoint(5, EndpointType.WIRED_HEADPHONES)
        val connected = java.util.concurrent.atomic.AtomicBoolean(true)
        val headset = HeadsetPolicy({ true }, object : HeadsetDevices {
            override fun outputs() = if (connected.get()) listOf(gear) else emptyList()
            override fun inputs() = emptyList<AudioEndpoint>()
            override fun watch(onChange: () -> Unit) = AutoCloseable {}
        })
        val privateStarted = CompletableDeferred<Unit>()
        val watchClips = java.util.concurrent.ConcurrentLinkedQueue<PlaybackCue>()
        val final = CompletableDeferred<FinalReply>()
        lateinit var playbackRoute: PlaybackRoute
        val output = object : TurnOutput {
            override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) {
                playbackRoute = route
                route.accept(PlaybackTarget(request.origin, request.sink))
            }
            override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean): AutomaticReplyResult =
                kotlinx.coroutines.coroutineScope {
                    val first = launch { play(false, { true }, {}) }
                    withTimeout(5_000) { privateStarted.await() }
                    connected.set(false)
                    playbackRoute.accept(PlaybackTarget(VoiceOrigin.WATCH, PlaybackSink { _, cue -> watchClips.add(cue) }))
                    first.cancelAndJoin()
                    assertFalse(reply.liveOutputAllowed())
                    try {
                        if (play(true, { true }, {})) AutomaticReplyResult.PLAYED else AutomaticReplyResult.TEXT
                    } catch (_: HermesPlaybackException) {
                        AutomaticReplyResult.TEXT
                    }
                }
        }
        val core = orchestrator(output = output, headset = headset, privateSink = PlaybackSink { _, cue ->
            if (cue.role == SpokenRole.FINAL) {
                assertEquals(gear, cue.headset)
                privateStarted.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }, finalReply = { final.complete(it) })
        deliver(core, "private-own")
        val saved = runBlocking { withTimeout(5_000) { final.await() } }
        assertTrue(saved.quiet)
        assertFalse(saved.heard)
        assertTrue(watchClips.isEmpty())
    }

    @Test fun invalidFollowupRequestsDoNotFillTheLaterReplyQueue() = runBlocking {
        val core = orchestrator()
        val target = PlaybackTarget(VoiceOrigin.PHONE, PlaybackSink { _, _ -> })
        repeat(VoiceTurnOrchestrator.LATER_PENDING_MAX) {
            val invalid = runCatching { core.speakFollowup(target, "work_session", -1, "invalid") }
            assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(core.speakFollowup(target, "work_session", 1, "valid"))
    }

    @Test fun withoutTheCallbackTheLaterReplyUsesTheCurrentRoute() {
        val heard = CompletableDeferred<VoiceOrigin>()
        val core = orchestrator()
        deliver(core, "legacy-later")
        core.playbackRoute.accept(PlaybackTarget(VoiceOrigin.WATCH, PlaybackSink { _, cue -> heard.complete(cue.device) }))
        arrivals.trySend(RecipientEvent.Complete("late", "complete", 22))
        runBlocking { assertEquals(VoiceOrigin.WATCH, withTimeout(5_000) { heard.await() }) }
        assertEquals(VoiceOrigin.WATCH, core.playbackRoute.device.value)
        assertEquals(1, spoken.count { it == "late" })
    }

    @Test fun followupSpeechHonorsConsentPrivateOutputAndTheBusySpeaker() = runBlocking {
        var consent = false
        var outputs = emptyList<AudioEndpoint>()
        val privateOutput = AudioEndpoint(5, EndpointType.WIRED_HEADPHONES)
        val headset = HeadsetPolicy({ true }, object : HeadsetDevices {
            override fun outputs() = outputs
            override fun inputs() = emptyList<AudioEndpoint>()
            override fun watch(onChange: () -> Unit) = AutoCloseable {}
        })
        val heard = Collections.synchronizedList(mutableListOf<VoiceOrigin>())
        val sink = PlaybackSink { _, cue ->
            heard += cue.device
            assertEquals(SpokenRole.FINAL, cue.role)
            assertEquals(cue.text != "returned final", cue.later)
        }
        val orchestrator = orchestrator(enabled = { consent }, headset = headset, privateSink = sink)
        val watch = PlaybackTarget(VoiceOrigin.WATCH, sink)
        assertTrue(!orchestrator.speakFollowup(watch, "work_session", 1, "consent off"))
        consent = true
        val claim = orchestrator.ownership.claimMicrophone(VoiceOrigin.WATCH)
        val speech = async { orchestrator.speakFollowup(watch, "work_session", 2, "wait") }
        try { delay(200); assertTrue(heard.isEmpty()) } finally { claim.release() }
        assertTrue(withTimeout(5_000) { speech.await() })
        consent = false; outputs = listOf(privateOutput)
        assertTrue(orchestrator.speakFollowup(watch, "work_session", 3, "private"))
        outputs = emptyList()
        assertTrue(orchestrator.speakFollowup(watch, "work_session", 4, "returned final", ownReply = true))
        assertEquals(listOf(VoiceOrigin.WATCH, VoiceOrigin.PHONE, VoiceOrigin.WATCH), heard)
    }

    @Test fun aFollowupSaysWhenPartOfItCouldHaveBeenHeard() = runBlocking {
        val told = Collections.synchronizedList(mutableListOf<String>())
        var refusals = 1
        val sink = PlaybackSink { _, cue ->
            told += "clip ${cue.part}"
            if (refusals-- > 0) throw HermesPlaybackBusyException("busy")
        }
        val orchestrator = orchestrator()
        val target = PlaybackTarget(VoiceOrigin.PHONE, sink)
        val long = (1..60).joinToString(" ") { "Sentence number $it of a longer answer that needs more than one clip." }
        assertTrue(withTimeout(20_000) { orchestrator.speakFollowup(target, "work_session", 1, long, playing = { told += "playing $it" }) })
        assertEquals("a refused first clip takes it back", listOf("playing true", "clip 0", "playing false", "playing true", "clip 0", "clip 1"), told.take(6))
        assertEquals("only the first clip announces it", 2, told.count { it == "playing true" })
        told.clear()
        assertFalse(orchestrator.speakFollowup(target, "work_session", 2, "not current", current = { false }, playing = { told += "playing $it" }))
        assertTrue(told.isEmpty())
    }

    @Test
    fun `a follow uses the stored minutes as exact milliseconds - 1, 30 and 4320 minutes`() {
        val settings = AppSettings(InMemoryKeyValueStore())
        val orchestrator = orchestrator(provider = { settings.laterReplyWindowMillis })
        for ((index, pair) in listOf(1 to 60_000L, 30 to 1_800_000L, 4320 to 259_200_000L).withIndex()) {
            settings.laterReplyWindowMinutes = pair.first
            assertTrue(deliver(orchestrator, "bound-turn-$index") is VoiceTurnOutcome.Completed)
            waitFor("follow ${pair.first}") { windows.size == index + 1 }
            assertEquals(pair.second, windows[index])
        }
    }

    @Test
    fun `the window is a snapshot taken when a delivered turn's follow starts - a change never touches a follow already running`() {
        val settings = AppSettings(InMemoryKeyValueStore())
        val orchestrator = orchestrator(provider = { settings.laterReplyWindowMillis })
        settings.laterReplyWindowMinutes = 45
        deliver(orchestrator, "snap-turn-A")
        waitFor("A follows") { windows.size == 1 }
        settings.laterReplyWindowMinutes = 4320
        assertEquals("A is not restarted or extended", 1, windows.size)
        assertEquals(45 * 60_000L, windows[0])
        assertTrue("A is still being followed", ended.isEmpty())
        settings.laterReplyWindowMinutes = 2
        deliver(orchestrator, "snap-turn-B")
        waitFor("B follows") { windows.size == 2 }
        assertEquals("a NEW delivered turn uses the value as of its own follow start", 2 * 60_000L, windows[1])
        assertEquals("the setting was read once per follow", 2, providerReads.get())
        assertTrue(ended.isEmpty())
    }

    @Test
    fun `a turn that is not delivered reads no window and starts no follow`() {
        val orchestrator = orchestrator(provider = { 4320 * 60_000L })
        val outcome = deliver(orchestrator, "no-deliver-1")
        assertTrue(outcome is VoiceTurnOutcome.Completed)
        // refused before delivery: nothing was selected, so the router-less direct turn has no target
        val refused = runBlocking {
            orchestrator.run(VoiceTurnRequest("no-deliver-2", VoiceOrigin.PHONE, byteArrayOf(1, 2, 3), "audio/wav", PlaybackSink { _, _ -> },
                routing = TurnRouting.Direct(null)))
        }
        assertTrue(refused is VoiceTurnOutcome.NotAdmitted)
        waitFor("only the delivered turn follows") { windows.size == 1 }
        assertEquals(1, providerReads.get())
    }

    @Test
    fun `with the opt-in off nothing is followed whatever the duration, and the duration is not even read`() {
        var enabled = false
        val orchestrator = orchestrator(enabled = { enabled }, provider = { 4320 * 60_000L })
        assertTrue(deliver(orchestrator, "off-turn-001") is VoiceTurnOutcome.Completed)
        waitFor("the turn is released") { released.get() >= 1 }
        assertTrue(windows.isEmpty())
        assertEquals(0, providerReads.get())
        enabled = true
        deliver(orchestrator, "off-turn-002")
        waitFor("followed once on") { windows.size == 1 }
        assertEquals(259_200_000L, windows[0])
    }

    @Test
    fun `an out-of-range or missing answer falls back to 30 minutes and the limits themselves are accepted`() {
        val answers = listOf(0L, -1L, 59_999L, 259_200_001L, Long.MAX_VALUE, Long.MIN_VALUE, 60_000L, 259_200_000L)
        var next = 0
        val orchestrator = orchestrator(provider = { answers[next++] })
        for ((index, answer) in answers.withIndex()) {
            deliver(orchestrator, "fallback-t-$index")
            waitFor("follow $index") { windows.size == index + 1 }
            val expected = if (answer in 60_000L..259_200_000L) answer else 1_800_000L
            assertEquals("answer $answer", expected, windows[index])
        }
    }

    @Test
    fun `without a provider every follow uses the fixed window, as the older tests do`() {
        val orchestrator = orchestrator(fixed = 1_500)
        deliver(orchestrator, "fixed-turn-1")
        waitFor("follow") { windows.size == 1 }
        assertEquals(1_500L, windows[0])
    }

    @Test
    fun `Stop, supersession and a dropped connection each still end a long follow and say why`() {
        val orchestrator = orchestrator(provider = { 259_200_000L })
        deliver(orchestrator, "end-stopped-1")
        deliver(orchestrator, "end-super-0001")
        deliver(orchestrator, "end-drop-00001")
        waitFor("three follows") { windows.size == 3 && ends.size == 3 }
        assertTrue("three days is long, none ended by itself", ended.isEmpty())
        ends.getValue("end-super-0001").complete(LaterEnd.SUPERSEDED)
        ends.getValue("end-drop-00001").complete(LaterEnd.DISCONNECTED)
        waitFor("those two ended") { ended.size == 2 }
        assertTrue(ended.contains("end-super-0001:superseded"))
        assertTrue(ended.contains("end-drop-00001:disconnected"))
        orchestrator.stopFollowing()
        waitFor("stopped") { ended.contains("end-stopped-1:stopped") }
        assertEquals(3, ended.size)
        assertEquals(3, windows.size)
    }

    @Test
    fun `switching the opt-in off ends a follow that has a long window`() {
        var enabled = true
        val orchestrator = orchestrator(enabled = { enabled }, provider = { 259_200_000L })
        deliver(orchestrator, "off-live-0001")
        waitFor("following") { windows.size == 1 }
        enabled = false
        orchestrator.stopFollowing()
        waitFor("ended off") { ended.contains("off-live-0001:off") }
    }
}
