package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.audio.AudioInputVerdict
import com.rumi.hermesvoice.core.net.*
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.voice.RecipientEvent.Complete
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One real orchestrator, with independently timed gateway events, storage and speech. */
internal class RoutingScenario(val reply: String = ROUTE) : HermesConversationPort, HermesSpeechGateway, RecipientCreator, VoiceTurnListener {
    val events = CopyOnWriteArrayList<String>()
    val prompts = CopyOnWriteArrayList<String>()
    val destinations = CopyOnWriteArrayList<Pair<String, String>>()
    val creates = CopyOnWriteArrayList<Pair<CreateIntent, String>>()
    val diagnostics = CopyOnWriteArrayList<String>()
    val stages = CopyOnWriteArrayList<VoiceTurnStage>()
    val recovery = CopyOnWriteArrayList<SttRecoveryEvent>()
    val allowlist = DestinationAllowlist.create(listOf(DestinationEntry("work", DEST)), ROUTER)
    var configMs = 0L
    var sttMs = 0L
    var inboundMs = 0L
    var connectMs = 0L
    var agentMs = 5L
    var postMs = 100L
    var ackMs = 0L
    var timeoutMs = 5_000L
    var policy = SttRecoveryPolicy()
    var configFailure = false
    var duringStt: suspend () -> Unit = {}
    var sttError: (Int) -> Throwable? = { null }
    var warm: suspend () -> Unit = {}
    var ack: suspend () -> Unit = {}
    var recheck: suspend () -> Unit = {}
    var deliveryCurrent: suspend () -> Boolean = { true }
    var prior: PriorCreate? = null
    var submitReceipt = true
    var status = "streaming"
    var start = true
    var delta: String? = ROUTE
    var completion: Complete? = Complete(reply, "complete", 12, "reply")
    var collectError: Throwable? = null
    var rows: (List<HistoryMessage>) -> List<HistoryMessage> = { it }
    var probe: suspend () -> Unit = {}
    var initialRows = emptyList<HistoryMessage>()
    var completionGate: CompletableDeferred<Unit>? = null
    val collects = AtomicInteger()
    val releases = AtomicInteger()
    val probes = AtomicInteger()
    val attempts = AtomicInteger()
    val warmed = AtomicInteger()
    val lock = Mutex()
    private val connection = Mutex()
    private var connected = false
    @Volatile var destinationAt = 0L
    @Volatile private var visible = false
    @Volatile private var currentUser = 11L

    fun engine(fast: Boolean = true) = VoiceTurnOrchestrator(this, this, config = {
        events += "config"
        delay(configMs)
        if (configFailure) throw IllegalArgumentException("bad config")
        events += "configured"
        VoiceTurnConfig(if (it is TurnRouting.Direct) null else ROUTER, allowlist, ResponsePlaybackSettings())
    }, inputGate = { _, _ -> AudioInputVerdict.USABLE }, listener = this, recipientCreator = this,
        routerLock = lock, routingTimeoutMs = timeoutMs, sttPolicy = policy,
        warmGateway = fast)

    fun request(id: String = "voice", routing: TurnRouting = TurnRouting.Model, recognized: Boolean = true) =
        VoiceTurnRequest(id, VoiceOrigin.PHONE, byteArrayOf(1), "audio/wav", PlaybackSink { _, cue ->
            if (cue.role == SpokenRole.ACK) {
                events += "ack"
                delay(ackMs)
                ack()
                events += "played"
            }
        }, recognizedText = if (recognized) WORDS else null, routing = routing, deliveryCurrent = {
            events += "current"
            deliveryCurrent()
        })

    suspend fun page(id: String): HistoryPage {
        check(id == ROUTER)
        if (prompts.isEmpty()) {
            events += "preload"
            return HistoryPage(id, initialRows, initialRows.size)
        }
        probes.incrementAndGet()
        events += "probe"
        probe()
        val user = HistoryMessage(currentUser, "user", "  " + prompts.last() + "\n", 0.0)
        val final = HistoryMessage(currentUser + 1, "assistant", reply, 0.0, messageUid = "reply", finishReason = "stop")
        val actual = rows(if (visible) listOf(user, final) else listOf(user))
        return HistoryPage(id, actual, actual.size, actual.map { it.rowId })
    }

    override suspend fun transcribe(audio: ByteArray, mimeType: String): String {
        events += "stt"
        val attempt = attempts.incrementAndGet()
        try {
            duringStt()
            delay(sttMs)
            sttError(attempt)?.let { throw it }
            events += "transcribed"
            return "  $WORDS  "
        } catch (e: CancellationException) {
            events += "cancelled"
            throw e
        }
    }
    override suspend fun speak(text: String) = SpokenAudio(byteArrayOf(1), "audio/mpeg")
    private suspend fun connect() = connection.withLock {
        if (!connected) {
            delay(connectMs)
            connected = true
        }
    }
    override suspend fun prepareConnection() {
        warmed.incrementAndGet()
        warm()
        connect()
    }
    override suspend fun create(source: String, title: String, seedInstruction: String, hidden: Boolean): CreatedSession = error("unexpected create")
    override suspend fun submit(storedSessionId: String, text: String, attachments: List<OutgoingAttachment>): SubmittedTurn {
        connect()
        if (storedSessionId != ROUTER) {
            destinationAt = now()
            events += "destination"
            destinations += storedSessionId to text
            return object : SubmittedTurn {
                override val submitStatus = "streaming"
                override val attributable = true
                override suspend fun collect(timeoutMs: Long, onEvent: suspend (RecipientEvent) -> Unit) = onEvent(Complete("done", "complete"))
                override fun release() {}
            }
        }
        delay(inboundMs)
        val index = prompts.size
        val user = 11L + 2 * index
        val replyEvent = completion?.let { if (index > 0) it.copy(finalRowId = user + 1) else it }
        val gate = completionGate
        visible = false
        currentUser = user
        prompts += text
        events += "router$index"
        return object : SubmittedTurn {
            override val submitStatus = status
            override val attributable = true
            val progress = MutableStateFlow(TurnProgress(user.takeIf { submitReceipt }))
            override fun watchProgress() = progress
            override suspend fun collect(timeoutMs: Long, onEvent: suspend (RecipientEvent) -> Unit) {
                collects.incrementAndGet()
                if (start) progress.value = TurnProgress(progress.value.userRowId, true)
                events += "collect$index"
                delay(agentMs)
                visible = true
                delta?.let { progress.value = TurnProgress(progress.value.userRowId, start, it, now()) }
                delay(postMs)
                events += "pending$index"
                gate?.await()
                events += "real$index"
                collectError?.let { throw it }
                replyEvent?.let { onEvent(it) }
            }
            override fun release() {
                releases.incrementAndGet()
                events += "release$index"
            }
        }
    }

    override fun previous(turnId: String) = prior
    override suspend fun create(turnId: String, intent: CreateIntent, request: String): CreatedRecipient {
        events += "create"
        creates += intent to request
        return CreatedRecipient(DestinationEntry("garden-2", CREATED), "Garden (verified)")
    }
    override suspend fun requireDeliverable(storedSessionId: String) {
        events += "verify"
        recheck()
    }
    override suspend fun markSubmitted(turnId: String): Boolean {
        events += "mark"
        return true
    }
    override fun onRouted(route: AssembledRoute) { events += "routed" }
    override fun onStage(turnId: String, stage: VoiceTurnStage) { stages += stage }
    override fun onDiagnostic(turnId: String, stage: String, detail: String) { diagnostics += "$stage $detail" }
    override fun onSttRecovery(turnId: String, event: SttRecoveryEvent) { recovery += event }
    suspend fun awaitEvent(event: String) = withTimeout(5_000) { while (event !in events) delay(2) }
    suspend fun awaitRelease() = withTimeout(5_000) { while (lock.isLocked || releases.get() != prompts.size) delay(2) }

    companion object {
        const val ROUTER = "router_session"
        const val DEST = "work_session"
        const val CREATED = "new_session"
        const val WORDS = "my original words"
        const val ROUTE = """{"destination":"work","ack":"To work.","request":"the routed request"}"""
        const val CREATE = """{"action":"create","title":"Garden","alias":"garden","description":"Plants","request":"the new request"}"""
        fun now() = System.nanoTime() / 1_000_000
    }
}
