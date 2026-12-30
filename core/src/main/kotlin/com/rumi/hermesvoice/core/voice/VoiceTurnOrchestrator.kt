package com.rumi.hermesvoice.core.voice

import com.rumi.hermesvoice.core.diag.FieldTrace
import com.rumi.hermesvoice.core.notify.FinalReply
import com.rumi.hermesvoice.core.notify.FinalReplySource
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.HermesAuthRequiredException
import com.rumi.hermesvoice.core.HermesException
import com.rumi.hermesvoice.core.HermesPlaybackBusyException
import com.rumi.hermesvoice.core.HermesPlaybackException
import com.rumi.hermesvoice.core.HermesProtocolException
import com.rumi.hermesvoice.core.replyMayStillArrive
import com.rumi.hermesvoice.core.HermesHttpException
import com.rumi.hermesvoice.core.net.LaterEnd
import com.rumi.hermesvoice.core.ResponsePlaybackSettings
import com.rumi.hermesvoice.core.SpokenAudio
import com.rumi.hermesvoice.core.headset.AudioEndpoint
import com.rumi.hermesvoice.core.headset.EndpointType
import com.rumi.hermesvoice.core.headset.HeadsetText
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.headset.VoiceRoute
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.audio.AudioInputGate
import com.rumi.hermesvoice.core.audio.AudioInputVerdict
import com.rumi.hermesvoice.core.net.HermesConversationPort
import com.rumi.hermesvoice.core.net.HermesSpeechGateway
import com.rumi.hermesvoice.core.net.HermesSttTransportException
import com.rumi.hermesvoice.core.net.SubmittedTurn
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Everything a turn needs, snapshotted once when the turn starts. */
data class VoiceTurnConfig(
    /** The router session; null for a routing-off turn, which never uses it. */
    val routingStoredSessionId: String?,
    val allowlist: DestinationAllowlist,
    val playback: ResponsePlaybackSettings,
)

data class PlaybackCue(
    val turnId: String,
    /** The device that submitted the turn. */
    val origin: VoiceOrigin,
    val role: SpokenRole,
    /** 0 is the acknowledgement; recipient responses count up from 1 in play order. */
    val sequence: Int,
    val text: String,
    /** The device it plays on: the [PlaybackRoute] target at handoff, which may differ from [origin]. */
    val device: VoiceOrigin = origin,
    /** A later reply (after the turn was answered): a recording device refuses it rather than play over the recording. */
    val later: Boolean = false,
    /**
     * The turn's own reply, which may arrive while another request is being recorded: like a later
     * reply it is refused by a recording device rather than played over the recording (the Watch
     * receives the same wire flag as for [later]); it is still not a later reply.
     */
    val deferrable: Boolean = false,
    /** Which chunk of a long reply this is (0 for the first or only one; see [TtsBatcher]); [text] is then that chunk's text. */
    val part: Int = 0,
    /**
     * The exact Phone endpoint this clip was admitted to, including a pinned built-in speaker.
     * If it disappears the sink must fail without moving the clip. Null allows Android's ordinary route.
     */
    val headset: AudioEndpoint? = null,
    /** Optional final authorization at the sink's first actual audio offer. */
    val beforeOffer: (() -> Boolean)? = null,
    val proactiveBodyScope: String? = null,
    val proactiveGeneration: Long? = null,
    val noEffect: (() -> Unit)? = null,
)

/**
 * Plays on one device. Returns only after that device confirmed playback finished, throws
 * [HermesPlaybackException] on failure, and stops playback when cancelled.
 */
fun interface PlaybackSink {
    suspend fun play(audio: SpokenAudio, cue: PlaybackCue)

    /**
     * As [play], and calls [finished] at the device's own "played to the end" signal (the Phone
     * player's completion, the Watch's accepted PLAYED confirmation): from inside the sink, BEFORE it
     * resumes its caller (whose resumption is cancellable), at most once, and never for a failure,
     * refusal, stop or cancellation. A sink without such a signal (the default) never calls it: its
     * normal return is its only confirmation, which a cancellation landing just before that return
     * can still turn into "not played".
     */
    suspend fun playConfirmed(audio: SpokenAudio, cue: PlaybackCue, finished: () -> Unit) {
        if (cue.beforeOffer?.invoke() == false) throw HermesPlaybackException("audio offer revoked")
        play(audio, cue)
    }

    /**
     * Hands a reply-arrival alert to the device this sink plays on, for that device to show itself. True only when the link took
     * it. The Phone's own sink (and any sink without a separate device) returns false: the Phone shows its own alerts.
     */
    suspend fun deliverReplyAlert(alert: com.rumi.hermesvoice.core.notify.ReplyAlert): Boolean = false
}

class VoiceTurnRequest(
    val turnId: String,
    val origin: VoiceOrigin,
    val audio: ByteArray,
    val mimeType: String,
    /** Plays on the [origin] device; it becomes the [PlaybackRoute] target when this request is accepted. */
    val sink: PlaybackSink,
    /** Per-turn observer (e.g. the Watch talk-state projection), called after the orchestrator-wide one. */
    val listener: VoiceTurnListener? = null,
    /**
     * A request the Watch's speech recognizer already heard with the wake phrase. It replaces
     * transcription and is treated exactly like a transcript (untrusted data for the router).
     */
    val recognizedText: String? = null,
    /** The turn came from the wake phrase (hands-free), not push-to-talk. */
    val wakeTurn: Boolean = false,
    /** The wake claim the turn was made under when both devices listen (see WakeAdmission). */
    val wakeClaimId: String? = null,
    /** The Watch node the turn came from; empty for the Phone. */
    val originNodeId: String = "",
    /** The Phone's routing switch for this turn, frozen when the request was made (see [TurnRouting]). */
    val routing: TurnRouting = TurnRouting.Model,
    /**
     * The microphone claim of the recording this request was made from ([AudioOwnership]). The
     * orchestrator takes it over the moment it starts the request, under the same lock, so later
     * replies keep waiting, without a gap, until this request has been answered (or refused).
     */
    val microphone: MicrophoneClaim? = null,
    /**
     * Only requests made by voice get the leading voice marker ([VoiceTurnPrompt]).
     * Frozen with the request: never read from the selected conversation, the playback device or a global flag.
     */
    val sentByVoice: Boolean = true,
    /**
     * The latest moment (in the orchestrator's recovery clock, see [VoiceTurnOrchestrator]) by which the caller needs the
     * transcript; speech-server recovery never waits past it. Null: only the recovery budget applies.
     */
    val callerDeadlineMs: Long? = null,
    /** Revalidates the initiating device and capture identity immediately before delivery. */
    val deliveryCurrent: suspend () -> Boolean = { true },
) {
    @Volatile var namespace: String? = null
        private set
    private var namespaceFrozen = false
    internal fun freezeNamespace(value:String?) = synchronized(this) {
        if (!namespaceFrozen) { namespace = value; namespaceFrozen = true }
    }
}

enum class VoiceTurnStage {
    TRANSCRIBING, ROUTING, CREATING, ACKNOWLEDGING,

    /** No longer entered (a request to a busy conversation is sent at once); kept for the Phone/Watch wire format. */
    QUEUED,
    DELIVERING, RESPONDING,

    /** The speech server was temporarily unavailable; the recording is waiting to be transcribed again (Phone/Watch wire name "stt_recovering"). */
    STT_RECOVERING,

    /** The reply's speech could not be played yet and is being tried again (Phone/Watch wire name "audio_recovering"). */
    AUDIO_RECOVERING,
}

/** What is durably known about a turn that asked for a new conversation (see [RecipientCreator]). */
data class PriorCreate(val intent: CreateIntent, val submitted: Boolean, val request: String = "")

/** A conversation the Phone created and registered for a turn: the destination and its actual title. */
data class CreatedRecipient(val destination: DestinationEntry, val title: String)

/**
 * Creates the conversation a router asked for. The Phone implements it over its session
 * repository (existing authenticated API, registry and source checks); the orchestrator never
 * creates sessions itself and never takes a session id from the model.
 */
interface RecipientCreator {
    /** Non-null when [turnId] already asked for a new conversation, even before a restart. */
    fun previous(turnId: String): PriorCreate?

    /**
     * The created (or, for the same [turnId], previously created) destination, verified on the
     * dashboard and saved durably in the registry; throws on failure, a failed save, or ambiguity.
     */
    suspend fun create(turnId: String, intent: CreateIntent, request: String = ""): CreatedRecipient

    /**
     * Called after the acknowledgement played and right before any transcript is submitted: throws
     * unless [storedSessionId] is still this app's unarchived conversation.
     */
    suspend fun requireDeliverable(storedSessionId: String)

    /**
     * Called right before a created turn's transcript is submitted. It saves "submitted" durably
     * first: false when it already was (never submit twice); throws when it could not be saved
     * (then nothing may be submitted).
     */
    suspend fun markSubmitted(turnId: String): Boolean
}

interface VoiceTurnListener {
    /** A recording was refused before acceptance because it had no usable audio ([verdict]); nothing else happens. */
    fun onInputRejected(turnId: String, origin: VoiceOrigin, verdict: AudioInputVerdict) {}

    /** A turn was refused before acceptance ([reason]); nothing else happens. */
    fun onNotAdmitted(turnId: String, origin: VoiceOrigin, reason: String) {}

    /** A new voice request was accepted; its [origin] device is now the playback target. */
    fun onAccepted(turnId: String, origin: VoiceOrigin) {}
    fun onStage(turnId: String, stage: VoiceTurnStage) {}
    fun onRouted(route: AssembledRoute) {}
    fun onTranscribed(turnId: String, text: String) {}
    fun onResponse(turnId: String, decision: ResponseDecision) {}

    /** [cue] finished playing on [PlaybackCue.device], as confirmed by that device's sink. */
    fun onPlayed(cue: PlaybackCue) {}

    /** Positive destination admission, BEFORE any awaited accepted-turn persistence. Local
     * acceptance and the later onDelivered callback do not establish this input's order. */
    fun onSubmitted(route: AssembledRoute) {}

    /** The destination accepted [route]'s original transcript (after the acknowledgement played). */
    fun onDelivered(route: AssembledRoute) {}

    /**
     * Turn [turnId] left the transmitting phase (transcribe, route, acknowledge, send): it was delivered and now only waits for
     * its reply, or it ended or was refused. From here nothing is held on the device for it. Called at most once per turn.
     */
    fun onTransmitted(turnId: String) {}

    /**
     * A later reply of delivered turn [turnId] (see [VoiceTurnOrchestrator]) was [played] on the
     * device named in [detail], or not, with the reason in [detail]. Every later reply that arrived
     * while the turn was followed is reported here exactly once.
     */
    fun onLaterReply(turnId: String, played: Boolean, detail: String) {}

    /**
     * Following turn [turnId]'s conversation for later replies ended (no more arrivals): [reason] is
     * "window" (the configured follow window ran out), "superseded" (the app sent that conversation something new),
     * "disconnected" (the gateway connection dropped; nothing re-subscribes), "stopped" (a Stop),
     * "off" (the option was switched off) or "released". Replies that arrived before a window,
     * superseded or disconnected end are still spoken or reported; a Stop or "off" ends them too.
     */
    fun onLaterFollowEnded(turnId: String, reason: String) {}

    /**
     * Metadata-only stage diagnostics of turn [turnId] ("" when not about one turn): what a stage
     * did and how long it took, never any text, audio, address, session, device or node id.
     */
    fun onDiagnostic(turnId: String, stage: String, detail: String) {}

    /** Turn [turnId] ended with [outcome] (not called when [run] itself is cancelled by its caller). */
    fun onOutcome(turnId: String, outcome: VoiceTurnOutcome) {}

    /** Transcription of turn [turnId]: an attempt, a wait before the next one, recovery, exhaustion or a cancel ([event]). */
    fun onSttRecovery(turnId: String, event: SttRecoveryEvent) {}

    /** The audio of turn [turnId]'s reply: an attempt failed and is retried, recovered, or ran out ([event]). */
    fun onAudioRecovery(turnId: String, event: AudioRecoveryEvent) {}

    /** The user's Stop for exactly this turn was accepted ([VoiceTurnOrchestrator.stopTurn]). */
    fun onStopRequested(turnId: String) {}

    /** One speech-synthesis chunk of turn [turnId] finished ([failure] is the exception's class name, never its message). */
    fun onSpeechChunk(turnId: String, index: Int, count: Int, ms: Long, failure: String?) {}
}

sealed class VoiceTurnOutcome {
    data class Duplicate(val turnId: String) : VoiceTurnOutcome()

    /** Refused before acceptance (e.g. the other device answered this wake phrase): nothing happened, the playback target is unchanged. */
    data class NotAdmitted(val reason: String) : VoiceTurnOutcome()
    object NoSpeech : VoiceTurnOutcome()
    data class RoutingRejected(val transcript: String, val reason: String) : VoiceTurnOutcome()

    /** Failed before the destination accepted the transcript: nothing was delivered. */
    data class NotDelivered(val stage: VoiceTurnStage, val reason: String, val authRequired: Boolean = false, val possiblySent: Boolean = false) :
        VoiceTurnOutcome() {
        /** Typed diagnostics only (not part of equality): the category and phase observed, never read from [reason]. */
        var diagCause: com.rumi.hermesvoice.core.diag.DiagCause? = null
        var diagStage: com.rumi.hermesvoice.core.diag.DiagStage? = null
        var diagStatus: Int? = null

        internal fun typed(error: Throwable?, at: com.rumi.hermesvoice.core.diag.DiagStage): NotDelivered {
            val c = com.rumi.hermesvoice.core.diag.DiagClassify.of(error)
            diagCause = c.cause
            diagStatus = c.status
            diagStage = if (error is HermesPlaybackException) com.rumi.hermesvoice.core.diag.DiagStage.PLAYBACK else at
            return this
        }
    }

    /** Delivered, but Hermes's reply could not be attributed to this turn, so nothing beyond the ack is spoken. */
    data class DeliveredUnattributed(val route: AssembledRoute, val submitStatus: String) : VoiceTurnOutcome()

    /** Delivered; listening for or playing the recipient's responses failed. */
    data class DeliveredResponseFailed(val route: AssembledRoute, val spoken: List<SpokenRole>, val reason: String) :
        VoiceTurnOutcome() {
        var diagCause: com.rumi.hermesvoice.core.diag.DiagCause? = null
        var diagStage: com.rumi.hermesvoice.core.diag.DiagStage? = null
        var diagStatus: Int? = null

        /** A fixed, content-free phrase saying why the audio did not play (see [com.rumi.hermesvoice.core.headset.HeadsetText.fixedNote]), when there is one. */
        var note: String? = null
    }

    /** The user stopped this turn ([VoiceTurnOrchestrator.stopTurn]): nothing more is sent, waited for or played for it. */
    object Stopped : VoiceTurnOutcome()

    data class Completed(val route: AssembledRoute, val spoken: List<SpokenRole>) : VoiceTurnOutcome()
}

private class TurnSupersededException : CancellationException("superseded by a newer voice turn")

/** The user stopped one turn. */
private class TurnStopped : CancellationException("turn stopped")

/** Following later replies was stopped (a Stop, or the option switched off). */
private class LaterStopped : CancellationException("later replies stopped")

private fun monotonicMs(): Long = System.nanoTime() / 1_000_000

/**
 * One voice turn, identical for Phone and Watch origins:
 * transcribe (Phone-owned transcript) → routing session → validated alias + ack, or a validated
 * request for a NEW conversation that the [RecipientCreator] creates, verifies and registers →
 * acknowledgement finished or skipped → ORIGINAL transcript submitted to that destination → recipient
 * responses spoken per [ResponsePlaybackSettings] and the current output. A failed or ambiguous creation
 * ends the turn: nothing is acknowledged and nothing is delivered anywhere else.
 *
 * Ordering: capture→delivery is serialized, so destinations receive turns in capture order.
 * Under Default, each utterance uses the [PlaybackRoute] target at handoff unless a connected headset
 * takes over. The target follows the most recently accepted request, which may have a different origin.
 * [PlaybackRoute] retains this last sender while an explicit output overrides it.
 *
 * Waiting: a delivered turn only WAITS for its reply; nothing is held for it meanwhile, so new
 * requests are accepted from either device and every turn awaits its own reply independently. A
 * newer turn never cancels or supersedes an older one: replies are spoken one at a time, in
 * arrival order, by the speaker arbiter below (a reply that is ready while another request is
 * recorded, or another reply plays, waits, and is never played over a recording nor dropped
 * silently); an acknowledgement waits for the reply that is playing and stops only a LATER reply.
 * Requests to the same destination session are NOT held back: each is sent at once and Hermes' own busy-input
 * policy decides whether it steers, queues or interrupts the running turn (the app never picks one). A finite
 * per-session count ([SESSION_QUEUE_MAX]) only refuses overload visibly. Only a user's Stop
 * ([stopTurn], or cancelling [run]) ends a pending turn early.
 * Deduplication: a replayed turn id is ignored; duplicate responses are filtered by
 * [RecipientResponseTracker].
 */
class VoiceTurnOrchestrator(
    private val speech: HermesSpeechGateway,
    private val conversations: HermesConversationPort,
    private val config: suspend (TurnRouting) -> VoiceTurnConfig,
    private val listener: VoiceTurnListener = object : VoiceTurnListener {},
    private val routingTimeoutMs: Long = 300_000,
    /** Held across one turn of the routing session, shared with Live's routing passes: its events carry no per-prompt id, so turns there never overlap. */
    private val routerLock: Mutex = Mutex(),
    /**
     * How long the destination may stay SILENT (no gateway event at all) while a turn waits for its reply. It is an
     * inactivity bound: every event restarts it, and the synthesis and playback of replies are not counted in it.
     */
    private val responseTimeoutMs: Long = 30 * 60_000,
    val playbackRoute: PlaybackRoute = PlaybackRoute(),
    private val inputGate: (ByteArray, String) -> AudioInputVerdict = AudioInputGate::assess,
    private val recipientCreator: RecipientCreator? = null,
    /** Asked once per turn after the input check and before acceptance; a non-null reason refuses the turn. */
    private val admission: (VoiceTurnRequest) -> String? = { null },
    /**
     * Where a delivered turn's LATER replies are followed (see [SubmittedTurn.collectLater]): a
     * background-process or async-delegation completion, or a follow-up, that Hermes delivers as a
     * new turn on the destination session after the submitted one completed. Null: not followed.
     */
    private val laterScope: CoroutineScope? = null,
    private val laterWindowMs: Long = LATER_WINDOW_MS,
    /**
     * The window for a turn about to be followed, read once when its follow starts (a snapshot: later changes never touch a
     * follow already running). Null: every follow uses [laterWindowMs]. An out-of-range answer falls back to [LATER_WINDOW_MS].
     */
    private val laterWindowProvider: (() -> Long)? = null,
    /**
     * Wraps one unit of work of speaking a reply: the synthesis of one chunk, or the handoff and playback of one chunk. The
     * Phone keeps the CPU awake for that and no longer (the wait for a free speaker and microphone happens outside it), so the
     * hold is renewed per chunk of a long reply and is never held while a reply only waits.
     */
    private val laterWork: suspend (suspend () -> Unit) -> Unit = { it() },
    /** The user's opt-in to speak later replies, read when a turn would be followed and at every later reply. Off by default. */
    private val laterEnabled: () -> Boolean = { false },
    /**
     * Whether a wake-phrase window listens on [device] now. It closes for a reply admitted to
     * that device's speaker ([laterSpeaker]), so it is waited for only briefly, right before playback.
     */
    private val wakeListening: (VoiceOrigin) -> Boolean = { false },
    /** How long after its arrival an attempt to speak a reply may still BEGIN (it waits for a busy speaker or microphone). */
    private val laterDeferMaxMs: Long = LATER_DEFER_MAX_MS,
    /** The microphones and the reply speaker of this process ([AudioOwnership]); its lock is the speaker arbiter's. */
    val ownership: AudioOwnership = AudioOwnership(),
    /**
     * A reply's clip holds [device]'s speaker (true from its admission to the end of that clip, on every path):
     * the Phone closes its wake windows for it. Never told while one only waits, is synthesized (the next chunk
     * of a long reply included), or is handed to another device.
     */
    private val laterSpeaker: (device: VoiceOrigin, holding: Boolean) -> Unit = { _, _ -> },
    /** The longest the short acknowledgement's synthesis may take (the acknowledgement precedes delivery). */
    private val ackSynthesisMaxMs: Long = ACK_SYNTHESIS_MAX_MS,
    /** Most voice requests pending at once (transmitting, queued, awaiting or speaking); a request beyond it is refused visibly. */
    private val maxPendingTurns: Int = MAX_PENDING_TURNS,
    /** Most requests pending per destination session, the one awaiting its reply included; a request beyond it is refused visibly (overload guard only, nothing waits). */
    private val maxPerSession: Int = SESSION_QUEUE_MAX,
    /** Told of each actual final answer received (own or later), with what became of its audio: the arrival alert's only input. */
    private val finalReply: (com.rumi.hermesvoice.core.notify.FinalReply) -> Unit = {},
    /**
     * The Phone's [com.rumi.hermesvoice.core.headset.HeadsetPolicy]. Null retains ordinary last-sender playback.
     * Under Default, "Use headset" binds voice replies to a connected personal headset.
     * Choosing an output explicitly also enables typed answers and later replies.
     */
    private val headset: com.rumi.hermesvoice.core.headset.HeadsetPolicy? = null,
    /**
     * The Phone speaker sink for bound clips, including the built-in speaker. A binding overrides the
     * request's origin and the last sender. If this sink is missing, the clip has no fallback.
     */
    private val privateSink: PlaybackSink? = null,
    /** Where the destination turn's transient activity slot is published (its real conversation, keyed by the turn id); null: none. */
    private val activity: com.rumi.hermesvoice.core.activity.ActivityFeed? = null,
    /** How a recording is transcribed again while the speech server is temporarily unavailable. */
    private val sttPolicy: SttRecoveryPolicy = SttRecoveryPolicy(),
    /** The clock of the recovery budget: monotonic milliseconds that keep counting while the device sleeps (Android: elapsedRealtime). */
    private val recoveryClock: () -> Long = ::monotonicMs,
    /** How the audio of a final reply is tried again after a transient synthesis failure. */
    private val audioPolicy: AudioRecoveryPolicy = AudioRecoveryPolicy(),
    /** Where a reply that ended without audio is kept on this device so a manual Replay survives a process end (null: in memory only). */
    private val unplayedStore: UnplayedReplyStore? = null,
    /** The accepted prompts whose reply is still owed, kept across a lost connection or a restart; null: none. */
    private val acceptedTurns: com.rumi.hermesvoice.core.net.AcceptedTurnStore? = null,
    /** Hands a final answer or notice to the arrival alert and reports whether it is taken care of; null: [finalReply] is used and counts as handled unless it throws. */
    private val deliver: com.rumi.hermesvoice.core.notify.ReplyDelivery? = null,
    private val replyNamespace: () -> String? = { null },
    private val turnOutput: TurnOutput? = null,
    private val warmGateway: Boolean = true,
    private val watchTarget: suspend () -> PlaybackTarget? = { turnOutput?.reachableWatch() },
) {
    private val background = laterScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val deliveryLock = Mutex()
    private val floorLock = ownership.lock
    private val recentTurnIds = LinkedHashSet<String>()
    private val canonicalCancellations=java.util.concurrent.ConcurrentHashMap<String,FinalReply>()

    private val pendingTurns = PendingTurns()

    /** The accepted voice requests that are not finished yet, in acceptance order (the pending list of the Phone and the Watch). */
    val pending: StateFlow<List<PendingTurn>> get() = pendingTurns.state

    private val sessionGate = SessionGate(maxPerSession)
    private val stoppable = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val stopRequested = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Voice requests in their TRANSMITTING phase (from the moment [run] takes one, through its transcription, routing,
     * acknowledgement and sending; not while it only waits for its reply or for an earlier request to its session):
     * later replies wait for them. Guarded by [floorLock].
     */
    private var turnsInFlight = 0

    /** Acknowledgements waiting for, or holding, a speaker: replies give way to them. Guarded by [floorLock]. */
    private var acksWaiting = 0
    private var acksPlaying = 0

    /** Replies (own and later) that wait for a speaker, first come first served. Guarded by [floorLock]. */
    private val replyQueue = ArrayList<Utterance>()

    private val followers = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()
    private val followStops = java.util.concurrent.atomic.AtomicLong()

    /** Later replies that arrived and are not reported yet, over all follows (bounded by [LATER_PENDING_MAX]). */
    private val laterPending = java.util.concurrent.atomic.AtomicInteger()

    private fun route() = headset?.route() ?: VoiceRoute.LastDevice
    private fun choice() = headset?.choice?.invoke() ?: VoiceOutput.Default
    /** An external Phone endpoint currently owns speech, so reply alerts should be quiet. */
    private fun privateOutputNow() = route().privateEndpoint != null
    private fun speaksLater() = headset?.speaksLater(laterEnabled()) ?: laterEnabled()
    // A Default headset may connect during the follow window.
    private fun followEnabled() = choice().explicit || laterEnabled() || headset?.enabled == true
    private fun requiresDefaultHeadset() = choice() == VoiceOutput.Default && !laterEnabled()
    @Volatile private var outputRevision = 0L
    @Volatile private var mutedRevision = 0L
    private var acknowledgement: Job? = null
    @Volatile private var selectedWatch: PlaybackTarget? = null

    fun onVoiceOutputChanged() {
        synchronized(floorLock) {
            outputRevision++
            if (choice() == VoiceOutput.None) mutedRevision++
            acknowledgement
        }?.cancel()
        VoiceOrigin.values().forEach { ownership.withdrawLater(it) }
        publishUnplayed()
    }

    /**
     * A private takeover stops Watch playback through the link's STOP message. A reply resumes at the
     * first unconfirmed chunk. Queued replies resolve their output on admission.
     */
    fun onPrivateOutputChanged(active: Boolean) {
        if (active) ownership.withdrawLater(VoiceOrigin.WATCH)
        else if (choice().requiresExternal && route() is VoiceRoute.Blocked) {
            synchronized(floorLock) { acknowledgement }?.cancel()
            ownership.withdrawLater(VoiceOrigin.PHONE)
        }
    }

    private suspend fun resolveWatch(): PlaybackTarget? =
        watchTarget()?.takeIf { it.device == VoiceOrigin.WATCH }.also { selectedWatch = it }

    /** Under Default the last sender remains the alert target even when the headset silences the alert. */
    fun alertTarget(): PlaybackTarget? {
        if (choice() == VoiceOutput.Default) return playbackRoute.current()
        return when (route()) {
            VoiceRoute.Watch -> selectedWatch
            is VoiceRoute.Bound -> privateSink?.let { PlaybackTarget(VoiceOrigin.PHONE, it) }
            else -> playbackRoute.current()
        }
    }

    /** What a manual Replay needs of a reply that ended without audio: the sink it was meant for and its text, never the request's recording. */
    private class Unplayed(val turnId: String, val origin: VoiceOrigin, val sink: PlaybackSink?, val listener: VoiceTurnListener?, val text: String, val private: Boolean, val originNodeId: String? = null, val storedSessionId: String = "", val createdAtMs: Long = System.currentTimeMillis())

    /** Set once by [revokeUnplayed]: this orchestrator never keeps another reply (a late callback of a signed-out or replaced identity cannot repopulate the cache). */
    @Volatile private var unplayedRevoked = false

    private fun rememberUnplayed(identity: String, record: Unplayed) {
        synchronized(unplayed) {
            if (unplayedRevoked) return
            expireUnplayedLocked()
            unplayed[identity] = record
            unplayedStore?.let { durable ->
                val kept = durable.put(UnplayedReplyStore.Entry(identity, record.turnId, record.origin, record.originNodeId, record.storedSessionId, record.private, record.text, record.createdAtMs))
                if (!kept) listener.onDiagnostic(record.turnId, "replay", "unplayed reply not kept durably")
            }
        }
        publishUnplayed()
    }

    /** History and routing alerts already own their notification. Keep only the Replay copy here. */
    fun unavailableFollowup(session: String, row: Long, text: String, note: String = HeadsetText.OUTPUT_MISSING) {
        val output = choice()
        if (!output.explicit || text.isBlank()) return
        val id = ReplyAlert.identityOf("follow-$session-$row", "reply")
        val turnId = id.substringBeforeLast('#')
        rememberUnplayed(id, Unplayed(turnId, VoiceOrigin.PHONE, privateSink, null, text, output.requiresExternal, storedSessionId = session))
        listener.onLaterReply(turnId, false, note)
    }

    private fun forgetUnplayed(identity: String) {
        synchronized(unplayed) {
            unplayed.remove(identity)
            if (!unplayedRevoked) unplayedStore?.remove(identity)
        }
        publishUnplayed()
    }

    /**
     * Forgets every kept reply and refuses any later one: sign-out, or the dashboard/profile identity changed. True when the durable copy
     * was cleared too (false: its commit failed; the in-memory list is empty and nothing is shown, but the stored text may remain until a
     * later access clears it, so nothing is claimed deleted). Safe to repeat.
     */
    fun revokeUnplayed(): Boolean {
        val cleared = synchronized(unplayed) {
            unplayedRevoked = true
            unplayed.clear()
            unplayedStore?.clear() ?: true
        }
        publishUnplayed()
        return cleared
    }

    /**
     * C136 (audit129 A03): the user's ordinary "Delete chat messages": every reply kept here for a manual Replay leaves memory and the
     * durable copy, as the conversation bodies do. Unlike [revokeUnplayed] the sign-in stays: a reply that ends without audio after this is
     * kept again. Nothing is played, sent or requested again; Live, its transcript and text context are not touched here. True when the
     * durable copy no longer holds any (false: its commit failed; nothing is claimed deleted).
     */
    fun purgeOrdinaryUnplayed(): Boolean {
        val cleared = synchronized(unplayed) {
            unplayed.clear()
            unplayedStore?.clear() ?: true
        }
        publishUnplayed()
        return cleared
    }

    private fun expireUnplayedLocked() {
        val now = System.currentTimeMillis()
        val entries = unplayed.entries.iterator()
        while (entries.hasNext()) if (now - entries.next().value.createdAtMs > UnplayedReplyStore.DEFAULT_TTL_MS) entries.remove()
    }

    private val unplayed = object : LinkedHashMap<String, Unplayed>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unplayed>?): Boolean = size > UNPLAYED_MAX
    }.also { map ->
        unplayedStore?.all()?.forEach { e -> map[e.identity] = Unplayed(e.turnId, e.origin, null, null, e.text, e.private, e.originNodeId, e.storedSessionId, e.createdAtMs) }
    }

    /**
     * Metadata for a reply that ended without audio. [storedSessionId] is empty for an unknown conversation.
     * [playableHere] says whether the Phone can handle a replay request without the original device
     * asking for it. The current output still has to allow playback when the request arrives.
     */
    data class UnplayedReply(val identity: String, val turnId: String, val origin: VoiceOrigin, val storedSessionId: String = "", val playableHere: Boolean = true)

    private val unplayedFlow = kotlinx.coroutines.flow.MutableStateFlow<List<UnplayedReply>>(emptyList())

    /** The replies that can be played again now, oldest first (bounded by [UNPLAYED_MAX]; kept in [unplayedStore] when given, so a process end does not forget them). */
    val unplayedReplies: kotlinx.coroutines.flow.StateFlow<List<UnplayedReply>> get() = unplayedFlow

    init { publishUnplayed() }

    private fun publishUnplayed() {
        unplayedFlow.value = synchronized(unplayed) {
            expireUnplayedLocked()
            unplayed.map { (id, u) -> UnplayedReply(id, u.turnId, u.origin, u.storedSessionId, playableFromPhone(u)) }
        }
    }

    private fun playableFromPhone(u: Unplayed): Boolean = u.sink != null || ((u.private || choice() != VoiceOutput.Default) && privateSink != null)
    private val replaying = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val replayCounter = java.util.concurrent.atomic.AtomicInteger()

    private inner class ReplayReply(request: VoiceTurnRequest, text: String, sequence: Int, deadlineMs: Long, override val headsetOnly: Boolean) :
        Utterance(request, SpokenRole.FINAL, sequence, text, deadlineMs, own = false) {
        /** Under Default, a public replay uses the original device even if the last sender has changed. */
        override val fixedTarget: PlaybackTarget? get() = if (headsetOnly || privateOutputNow()) null else PlaybackTarget(this.request.origin, this.request.sink)
    }

    /**
     * Replays [identity] (a [ReplyAlert.identityOf] value) using the current output without resubmitting
     * the text to Hermes. Under Default a previously private reply still requires a private endpoint.
     * Returns false if the reply is missing, already replaying or outside [expectedSessionId], or if
     * the caller cannot request this replay. Otherwise [done] reports exactly once whether playback
     * finished. An unheard reply stays available. [rebind] replaces a lost or stale sink, such as a
     * previous Watch link. A restored Phone reply can use the Phone's own sink.
     */
    fun replayAudio(identity: String, requesterNodeId: String? = null, rebind: PlaybackSink? = null, expectedSessionId: String? = null, done: (heard: Boolean, detail: String) -> Unit = { _, _ -> }): Boolean {
        val scope = laterScope ?: return false
        val record = synchronized(unplayed) { expireUnplayedLocked(); unplayed[identity] } ?: return false
        if (requesterNodeId != null && (record.origin != VoiceOrigin.WATCH || record.originNodeId != requesterNodeId)) return false
        if (expectedSessionId != null && record.storedSessionId != expectedSessionId) return false
        (route() as? VoiceRoute.Blocked)?.let { done(false, it.note); return true }
        // A restored Watch reply can have no original sink. Never treat a Phone sink as a Watch transport.
        val sink = if (record.origin == VoiceOrigin.WATCH) rebind ?: record.sink ?: run {
            if (choice() == VoiceOutput.Default && (!record.private || privateSink == null)) return false
            PlaybackSink { _, _ -> throw HermesPlaybackException(HeadsetText.OUTPUT_MISSING) }
        } else record.sink ?: rebind ?: privateSink ?: return false
        if (!replaying.add(identity)) return false
        val request = VoiceTurnRequest(record.turnId, record.origin, ByteArray(0), "", sink, record.listener)
        val reply = ReplayReply(request, record.text, REPLAY_SEQUENCE_BASE + replayCounter.incrementAndGet() % REPLAY_SEQUENCE_SPAN,
            monotonicMs() + laterDeferMaxMs, headsetOnly = record.private)
        val reported = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish(detail: String) {
            if (!reported.compareAndSet(false, true)) return
            val device = reply.playedOn
            if (device != null) forgetUnplayed(identity)
            replaying.remove(identity)
            done(device != null, if (device != null) device.name.lowercase() else detail)
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                coroutineScope {
                    val chunked = chunkedFor(request, reply.role, reply.text, this)
                    try {
                        when (val result = speakDeferred(reply, chunked)) {
                            is LaterAttempt.Played -> finish("")
                            is LaterAttempt.Failed -> finish(result.detail)
                            LaterAttempt.Superseded -> finish("stopped: a newer request took the speaker")
                            LaterAttempt.Busy -> finish("not played: the speaker or microphone stayed busy")
                            LaterAttempt.ClipPlayed -> error("a clip is not a reply result")
                        }
                    } finally {
                        chunked.close()
                    }
                }
            } catch (error: HermesException) {
                finish((error.message ?: error.javaClass.simpleName).take(160))
            } catch (error: IOException) {
                finish("network: ${error.javaClass.simpleName}")
            } catch (stopped: CancellationException) {
                finish("not played: stopped")
                throw stopped
            }
        }
        followers += job
        job.invokeOnCompletion { followers -= job }
        job.start()
        return true
    }

    /**
     * Stops following every delivered turn and cancels later replies waiting or playing, reporting
     * each unfinished reply as unplayed. Used for Stop or switching the option off. Safe to repeat.
     */
    fun stopFollowing() {
        followStops.incrementAndGet()
        followers.toList().forEach { it.cancel(LaterStopped()) }
    }

    /**
     * Stops ONE pending turn wherever it is (being transmitted, waiting for
     * its reply, or speaking it): [run] returns [VoiceTurnOutcome.Stopped], its queue place, pending entry and
     * playback are released and nothing more is sent or played for it. False when no such turn is running.
     */
    fun stopTurn(turnId: String): Boolean {
        val job = stoppable[turnId] ?: return false
        stopRequested += turnId
        canonicalCancellations[turnId]?.let { hand(it) {} }
        acceptedTurns?.settle(turnId)
        job.cancel(TurnStopped())
        listener.onStopRequested(turnId)
        return true
    }

    private class Prepared(val route: AssembledRoute, val settings: ResponsePlaybackSettings)

    /** The first transcription attempt failed with a recoverable safe code: the recording is transcribed again outside the delivery lock. */
    private class NeedsSttRecovery(val cfg: VoiceTurnConfig, val startedAt: Long, val failure: HermesException)

    /** Preparation resumed with the transcript recovery produced, under the configuration the turn started with. */
    private class Recovered(val cfg: VoiceTurnConfig, val transcript: String)

    private class Delivered(val route: AssembledRoute, val turn: SubmittedTurn, val settings: ResponsePlaybackSettings)

    /** A request's time in its transmitting phase: ended once, on whichever path comes first. */
    private inner class Transmission(private val request: VoiceTurnRequest) {
        private var open = true
        private var paused = false

        /** While the request only waits for the speech server to recover it holds nothing: replies may be spoken meanwhile. */
        fun pause() {
            synchronized(floorLock) {
                if (open && !paused) {
                    paused = true
                    turnsInFlight -= 1
                }
            }
        }

        fun resume() {
            synchronized(floorLock) {
                if (open && paused) {
                    paused = false
                    turnsInFlight += 1
                }
            }
        }

        fun end() {
            val ended = synchronized(floorLock) {
                if (open) {
                    open = false
                    if (!paused) turnsInFlight -= 1
                    true
                } else false
            }
            if (!ended) return
            listener.onTransmitted(request.turnId)
            request.listener?.onTransmitted(request.turnId)
        }
    }

    suspend fun run(request: VoiceTurnRequest): VoiceTurnOutcome {
        request.freezeNamespace(replyNamespace())
        // From here until this request is delivered, answered or refused, later replies wait: the recording's
        // microphone claim becomes this count under the same lock, so there is no gap between them.
        val transmission = Transmission(request)
        synchronized(floorLock) {
            turnsInFlight += 1
            request.microphone?.release()
        }
        try {
            val outcome = try {
                coroutineScope { runCounted(request, transmission) }
            } catch (cancelled: CancellationException) {
                if (stopRequested.contains(request.turnId) && currentCoroutineContext().isActive) VoiceTurnOutcome.Stopped else throw cancelled
            }
            runCatching { listener.onOutcome(request.turnId, outcome) }
            return outcome
        } finally {
            transmission.end()
            pendingTurns.remove(request.turnId)
            canonicalCancellations.remove(request.turnId)
            if (!stoppable.containsKey(request.turnId)) stopRequested.remove(request.turnId)
        }
    }

    private suspend fun runCounted(request: VoiceTurnRequest, transmission: Transmission): VoiceTurnOutcome {
        // A recording with no usable audio stops here, before acceptance: it is never transcribed,
        // routed or delivered, and it cannot become the latest voice sender (see AudioInputGate).
        if (request.recognizedText == null) {
            val verdict = inputGate(request.audio, request.mimeType)
            if (verdict != AudioInputVerdict.USABLE) {
                listener.onInputRejected(request.turnId, request.origin, verdict)
                return VoiceTurnOutcome.NoSpeech
            }
        }
        admission(request)?.let { reason ->
            listener.onNotAdmitted(request.turnId, request.origin, reason)
            return VoiceTurnOutcome.NotAdmitted(reason)
        }
        // Routing off needs a conversation selected on the sending device; there is no fallback to
        // the router or to any other conversation, and the playback target stays where it was.
        val routing = request.routing
        if (routing is TurnRouting.Direct && routing.storedSessionId == null) {
            listener.onNotAdmitted(request.turnId, request.origin, TurnRouting.NO_TARGET)
            return VoiceTurnOutcome.NotAdmitted(TurnRouting.NO_TARGET)
        }
        // A turn that already created a conversation and submitted its transcript (even before a
        // restart) is a replay: it must not submit again, and it does not move the playback route.
        val prior = try {
            recipientCreator?.previous(request.turnId)
        } catch (error: HermesException) {
            // The Phone's saved record of created conversations can't be trusted: fail closed.
            return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, error.message ?: error.javaClass.simpleName).typed(error, com.rumi.hermesvoice.core.diag.DiagStage.PREPARE)
        }
        if (prior?.submitted == true) return VoiceTurnOutcome.Duplicate(request.turnId)
        // The pending bound is checked before acceptance, so a refused request never becomes the playback target.
        if (pendingTurns.size >= maxPendingTurns && !alreadyAccepted(request.turnId)) {
            listener.onNotAdmitted(request.turnId, request.origin, PENDING_LIMIT)
            return VoiceTurnOutcome.NotAdmitted(PENDING_LIMIT)
        }
        if (!accept(request)) return VoiceTurnOutcome.Duplicate(request.turnId)
        val self = currentCoroutineContext()[Job]!!
        stoppable[request.turnId] = self
        pendingTurns.add(PendingTurn(request.turnId, request.origin, PendingPhase.TRANSMITTING))
        // Held from the route's decision until this turn's own reply completes, fails or is stopped.
        val held = arrayOfNulls<SessionGate.Ticket>(1)
        var unreleased: SubmittedTurn? = null
        try {
            listener.onAccepted(request.turnId, request.origin)
            request.listener?.onAccepted(request.turnId, request.origin)
            // The first transcription attempt runs under the delivery lock like the rest of the preparation. When the speech
            // server is temporarily unavailable the lock is released and the recording is transcribed again while only this
            // request waits (a later recording is not held back); the preparation then continues with the recovered transcript.
            val attempt = deliveryLock.withLock { prepare(request, held, null) }
            var first: Any = attempt
            if (attempt is NeedsSttRecovery) {
                transmission.pause()
                val recovered = recoverTranscript(request, attempt)
                transmission.resume()
                val transcript = when (recovered) {
                    is String -> recovered
                    is VoiceTurnOutcome -> return recovered
                    else -> error("unexpected recovery result")
                }
                first = deliveryLock.withLock { prepare(request, held, Recovered(attempt.cfg, transcript)) }
            }
            val prepared = when (first) {
                is Prepared -> first
                is VoiceTurnOutcome -> return first
                else -> error("unexpected preparation result")
            }
            val delivered = when (val result = send(request, prepared) { unreleased = it }) {
                is Delivered -> result
                is VoiceTurnOutcome -> return result
                else -> error("unexpected delivery result")
            }
            listener.onDelivered(delivered.route)
            request.listener?.onDelivered(delivered.route)
            if (!delivered.turn.attributable) {
                unreleased = null
                delivered.turn.release()
                if (delivered.turn.submitStatus == "queued" && request.turnId !in stopRequested) {
                    hand(FinalReply(ReplyAlert.identityOf(request.turnId, "notice"), delivered.route.destination.storedSessionId,
                        request.origin, heard = false, cancelled = false, source = FinalReplySource.OWN,
                        text = com.rumi.hermesvoice.core.HermesQueuedAttributionException().message!!, quiet = privateOutputNow(),
                        noticeTitle = com.rumi.hermesvoice.core.net.AcceptedTurnReconciler.NOTICE_TITLE, namespace = request.namespace)) {}
                }
                return VoiceTurnOutcome.DeliveredUnattributed(delivered.route, delivered.turn.submitStatus)
            }
            transmission.end()
            pendingTurns.update(request.turnId, PendingPhase.AWAITING, delivered.route.destination.alias)
            val (outcome, nextSequence) = respond(request, delivered)
            sessionGate.release(held[0]!!)
            unreleased = null
            follow(request, delivered.turn, nextSequence, delivered.route.destination.storedSessionId)
            return outcome
        } finally {
            // Stopped or failed before the reply was followed: the destination subscription is released here, once.
            unreleased?.release()
            // Also when it ended before [respond], which does this itself: its record, if still owed, can then be recovered.
            acceptedTurns?.idle(request.turnId)
            held[0]?.let { sessionGate.release(it) }
            stoppable.remove(request.turnId, self)
        }
    }

    private fun diagStageOf(stage: VoiceTurnStage): com.rumi.hermesvoice.core.diag.DiagStage = when (stage) {
        VoiceTurnStage.TRANSCRIBING, VoiceTurnStage.STT_RECOVERING -> com.rumi.hermesvoice.core.diag.DiagStage.STT
        VoiceTurnStage.ROUTING, VoiceTurnStage.CREATING, VoiceTurnStage.DELIVERING -> com.rumi.hermesvoice.core.diag.DiagStage.SUBMIT
        VoiceTurnStage.QUEUED -> com.rumi.hermesvoice.core.diag.DiagStage.PREPARE
        VoiceTurnStage.ACKNOWLEDGING, VoiceTurnStage.AUDIO_RECOVERING -> com.rumi.hermesvoice.core.diag.DiagStage.TTS
        VoiceTurnStage.RESPONDING -> com.rumi.hermesvoice.core.diag.DiagStage.RECEIVE
    }

    private fun alreadyAccepted(turnId: String): Boolean = synchronized(recentTurnIds) { turnId in recentTurnIds }

    /** Up to and including the acknowledgement: it runs under [deliveryLock], so acknowledgements keep the capture order. */
    private suspend fun prepare(request: VoiceTurnRequest, held: Array<SessionGate.Ticket?>, recovered: Recovered?): Any {
        var stage = VoiceTurnStage.TRANSCRIBING
        try {
            // A registered router may still fail setup. Keep the recording local until
            // configuration and any direct target check have both succeeded.
            val configStart = monotonicMs()
            val cfg = recovered?.cfg ?: try {
                config(request.routing)
            } catch (error: IllegalArgumentException) {
                return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, "config_invalid: ${error.message}").typed(error, com.rumi.hermesvoice.core.diag.DiagStage.PREPARE)
            }
            // A selected destination must be an active conversation in this account.
            val direct = (request.routing as? TurnRouting.Direct)?.let { routing ->
                cfg.allowlist.entries.firstOrNull { it.storedSessionId == routing.storedSessionId }
                    ?: return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, TurnRouting.TARGET_UNAVAILABLE).typed(IllegalArgumentException(), com.rumi.hermesvoice.core.diag.DiagStage.PREPARE)
            }
            val configMs = monotonicMs() - configStart
            if (warmGateway && recovered == null) {
                // Only open the transport. A failed or stalled warm-up must not hold up the turn.
                val warm = background.launch { runCatching { conversations.prepareConnection() } }
                currentCoroutineContext()[Job]!!.invokeOnCompletion { warm.cancel() }
            }
            val transcript = when {
                request.recognizedText != null -> request.recognizedText.trim()
                recovered != null -> recovered.transcript
                else -> {
                    notifyStage(request, stage)
                    val startedAt = recoveryClock()
                    val sttStart = monotonicMs()
                    try {
                        transcribeOnce(request, 1, recoveryEnd(request, startedAt), startedAt).trim()
                    } catch (error: HermesHttpException) {
                        val code = error.sttCode
                        if (code == null || !code.retryable || sttPolicy.maxAttempts <= 1) throw error
                        return NeedsSttRecovery(cfg, startedAt, error)
                    } catch (error: HermesSttTransportException) {
                        if (sttPolicy.maxAttempts <= 1) throw error
                        return NeedsSttRecovery(cfg, startedAt, error)
                    } finally {
                        diagnostic(request, "prepare", "config_ms=$configMs stt_ms=${monotonicMs() - sttStart} overlap=false")
                    }
                }
            }
            runCatching { request.listener?.onTranscribed(request.turnId, transcript) }
            if (transcript.isEmpty()) return VoiceTurnOutcome.NoSpeech

            // A replayed turn that already asked for a new conversation resumes with that one
            // (or fails closed if its creation is unresolved); it is not routed a second time.
            val prior = recipientCreator?.previous(request.turnId)
            if (direct != null && prior != null) {
                return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, TurnRouting.SELECTION_EXPIRED)
            }
            // A journal entry written before requests existed has none: that turn's own transcript is what its contract delivered.
            val decision: RoutingDecision = if (direct != null) RoutingDecision.Route(direct, DirectAck.compose(direct.alias, transcript), transcript)
            else if (prior != null) RoutingDecision.Create(prior.intent, prior.request.ifBlank { transcript })
            else {
                stage = VoiceTurnStage.ROUTING
                notifyStage(request, stage)
                val router = cfg.routingStoredSessionId
                    ?: return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, "config_invalid: no routing session").typed(IllegalArgumentException(), com.rumi.hermesvoice.core.diag.DiagStage.PREPARE)
                // History can contain an identical earlier prompt. Only this submission's
                // collector can authorize creation, acknowledgement or delivery.
                var routingReply: RecipientEvent.Complete? = null
                routerLock.withLock {
                    val routingTurn = conversations.submit(router,
                        RoutingContract.buildRoutingPrompt(transcript, cfg.allowlist))
                    try {
                        routingTurn.collect(routingTimeoutMs) { event -> if (event is RecipientEvent.Complete) routingReply = event }
                    } finally {
                        routingTurn.release()
                        diagnostic(request, "routing", routingTurn.diagnostics())
                    }
                }
                val reply = routingReply ?: return VoiceTurnOutcome.RoutingRejected(transcript, "routing_reply_missing")
                when (val parsed = RoutingContract.parse(reply.text, reply.status, cfg.allowlist)) {
                    is RoutingParseResult.Rejected -> return VoiceTurnOutcome.RoutingRejected(transcript, parsed.reason)
                    is RoutingParseResult.Accepted -> parsed.decision
                }
            }
            val route = when (decision) {
                is RoutingDecision.Route ->
                    AssembledRoute(request.turnId, request.origin, transcript, decision.destination,
                        RouteAck.collapseDuplicate(decision.destination.alias, decision.ackText), direct = direct != null, request = decision.request)
                is RoutingDecision.Create -> {
                    val creator = recipientCreator
                        ?: return VoiceTurnOutcome.RoutingRejected(transcript, "routing_create_unsupported")
                    stage = VoiceTurnStage.CREATING
                    notifyStage(request, stage)
                    val created = creator.create(request.turnId, decision.intent, decision.request)
                    // Only now, with the conversation verified and saved, is the acknowledgement worded, by the
                    // Phone, from what really exists: its title and the alias the Phone assigned.
                    AssembledRoute(request.turnId, request.origin, transcript, created.destination,
                        CreateAck.compose(created.title, created.destination.alias, transcript), created = true, request = decision.request)
                }
                // Offered to Live's routing passes only, so [RoutingContract.parse] never returns these here.
                is RoutingDecision.Clarify, RoutingDecision.NoWork -> return VoiceTurnOutcome.RoutingRejected(transcript, "routing_action_unknown")
            }
            notifyRouted(request, route)
            pendingTurns.update(request.turnId, PendingPhase.TRANSMITTING, route.destination.alias)
            // Its place in the destination's line (before anything is spoken): a full line refuses visibly, never drops.
            held[0] = sessionGate.enter(route.destination.storedSessionId)
                ?: return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.QUEUED, QUEUE_FULL).typed(IllegalArgumentException(), com.rumi.hermesvoice.core.diag.DiagStage.PREPARE)

            stage = VoiceTurnStage.ACKNOWLEDGING
            notifyStage(request, stage)
            val revision = outputRevision
            // Cancelling the acknowledgement for a setting change must still allow delivery.
            coroutineScope {
                val job = launch(start = CoroutineStart.LAZY) {
                    val output = route()
                    if (output is VoiceRoute.Blocked || (output == VoiceRoute.Watch && resolveWatch() == null)) return@launch
                    if (revision != outputRevision) return@launch
                    val audio = timedSpeak(request, SpokenRole.ACK, route.ackText)
                    playAck(request, audio, route.ackText, revision)
                }
                synchronized(floorLock) { acknowledgement = job }
                try { job.join() } finally { synchronized(floorLock) { acknowledgement = null } }
            }
            return Prepared(route, cfg.playback)
        } catch (auth: HermesAuthRequiredException) {
            return VoiceTurnOutcome.NotDelivered(stage, auth.message ?: "auth_required", authRequired = true).typed(auth, diagStageOf(stage))
        } catch (error: HermesException) {
            return VoiceTurnOutcome.NotDelivered(stage, error.message ?: error.javaClass.simpleName).typed(error, diagStageOf(stage))
        } catch (error: IOException) {
            return VoiceTurnOutcome.NotDelivered(stage, "network: ${error.javaClass.simpleName}").typed(error, diagStageOf(stage))
        }
    }

    /**
     * After the acknowledgement: submits the turn's request at once, even while an earlier request to the same
     * session is still being answered. Not under [deliveryLock]. [onTurn] gets the accepted turn at once, to release it however this ends.
     */
    private suspend fun send(request: VoiceTurnRequest, prepared: Prepared, onTurn: (SubmittedTurn) -> Unit): Any {
        val stage = VoiceTurnStage.DELIVERING
        val route = prepared.route
        try {
            // Recheck ownership after the acknowledgement, then confirm the initiating selection.
            recipientCreator?.requireDeliverable(route.destination.storedSessionId)
            if (!request.deliveryCurrent()) {
                return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.ROUTING, TurnRouting.SELECTION_EXPIRED)
            }
            notifyStage(request, stage)
            if (route.created && recipientCreator?.markSubmitted(request.turnId) == false) {
                return VoiceTurnOutcome.Duplicate(request.turnId)
            }
            val submitted = conversations.submit(route.destination.storedSessionId,
                if (request.sentByVoice) VoiceTurnPrompt.compose(route.request) else route.request)
            onTurn(submitted)
            // Receipt at the real submit boundary, not after the journal's awaited IO.
            // Observer errors cannot discard positively accepted work or authorize resend.
            runCatching { listener.onSubmitted(route) }
            turnOutput?.submitted(request)
            runCatching { request.listener?.onSubmitted(route) }
            diagnostic(request, "submitted", "status=${submitted.submitStatus} attributable=${submitted.attributable} " +
                "created=${route.created} direct=${route.direct}")
            submitted.acceptance?.let { acceptance ->
                val saved = acceptedTurns?.begin(com.rumi.hermesvoice.core.net.AcceptedTurn(request.turnId, com.rumi.hermesvoice.core.net.AcceptedKind.VOICE,
                    route.destination.storedSessionId, acceptance, System.currentTimeMillis(), request.namespace))
                if (saved == false) {
                    // Not saved: the live wait still delivers the reply, but a closed app could not recover it. Never sent again.
                    hand(FinalReply(ReplyAlert.identityOf(request.turnId, "limit"), route.destination.storedSessionId, VoiceOrigin.PHONE, heard = false,
                        cancelled = false, source = FinalReplySource.OWN, text = com.rumi.hermesvoice.core.notify.ReplyAlertContent.NOTICE_LIMIT_TEXT, quiet = true,
                        noticeTitle = com.rumi.hermesvoice.core.notify.ReplyAlertContent.NOTICE_LIMIT_TITLE, namespace = request.namespace)) {}
                }
                if (request.turnId in stopRequested) acceptedTurns?.settle(request.turnId)
                currentCoroutineContext().ensureActive()
            }
            return Delivered(route, submitted, prepared.settings)
        } catch (error: com.rumi.hermesvoice.core.HermesPromptUncertainException) {
            if (request.turnId !in stopRequested) hand(FinalReply(ReplyAlert.identityOf(request.turnId, "notice"), route.destination.storedSessionId,
                request.origin, heard = false, cancelled = false, source = FinalReplySource.OWN, text = error.message!!,
                quiet = privateOutputNow(), noticeTitle = com.rumi.hermesvoice.core.net.AcceptedTurnReconciler.NOTICE_TITLE, namespace = request.namespace)) {}
            return VoiceTurnOutcome.NotDelivered(stage, error.message!!, possiblySent = true).typed(error, diagStageOf(stage))
        } catch (auth: HermesAuthRequiredException) {
            return VoiceTurnOutcome.NotDelivered(stage, auth.message ?: "auth_required", authRequired = true).typed(auth, diagStageOf(stage))
        } catch (error: HermesException) {
            return VoiceTurnOutcome.NotDelivered(stage, error.message ?: error.javaClass.simpleName).typed(error, diagStageOf(stage))
        } catch (error: IOException) {
            return VoiceTurnOutcome.NotDelivered(stage, "network: ${error.javaClass.simpleName}").typed(error, diagStageOf(stage))
        }
    }

    /** The outcome, and the next playback sequence number of this turn (for its later replies). */
    private suspend fun respond(request: VoiceTurnRequest, delivered: Delivered): Pair<VoiceTurnOutcome, Int> {
        val route = delivered.route
        val spoken = mutableListOf<SpokenRole>()
        var failure: String? = null
        var failureError: Throwable? = null
        var sequence = 1
        notifyStage(request, VoiceTurnStage.RESPONDING)
        val tracker = RecipientResponseTracker(delivered.settings)
        var finalDecision: ResponseDecision? = null
        var finalComplete = false
        var finalOwed = false
        var finalDuplicate = false
        var replyMayArrive = false
        var finalHandedOver = false
        var silentTerminal = false
        var finalRowId: Long? = null
        var finalUid = ""
        val privateSeen = java.util.concurrent.atomic.AtomicBoolean(false)
        activity?.begin(request.turnId, route.destination.storedSessionId)
        try {
            // Waiting for the next event is bounded by the destination's SILENCE only ([responseTimeoutMs]); a reply being
            // synthesized or played is not waiting, and events that arrive meanwhile are kept in order.
            delivered.turn.collect(responseTimeoutMs) { event ->
                // Display only: the slot follows the turn; none of this reaches the tracker's speech decisions.
                when (event) {
                    is RecipientEvent.Activity -> activity?.update(request.turnId, event.label)
                    is RecipientEvent.Interim -> com.rumi.hermesvoice.core.activity.ActivityLabels.interim(event.text)?.let { activity?.update(request.turnId, it) }
                    is RecipientEvent.Complete -> {
                        finalRowId = event.finalRowId
                        finalUid = event.messageUid
                        val silent = (event.status == null || event.status == "complete") && com.rumi.hermesvoice.core.net.SilentControl.isWholeResponse(event.text)
                        if (silent) silentTerminal = true
                        if(!silent && event.finalRowId!=null && event.text.isNotBlank() && (event.status==null || event.status=="complete")) {
                            val target=alertTarget()
                            val cancellation=FinalReply(ReplyAlert.identityOf(request.turnId,"cancel"),route.destination.storedSessionId,
                                target?.device?:request.origin,false,true,FinalReplySource.OWN,target?.sink?:request.sink,
                                canonicalRowId=event.finalRowId,namespace=request.namespace)
                            canonicalCancellations[request.turnId]=cancellation
                            if(request.turnId in stopRequested) hand(cancellation) {}
                        }
                        activity?.end(request.turnId, !silent && event.text.isNotBlank() && (event.status == null || event.status == "complete"))
                    }
                }
                // A remote interrupted/errored completion is terminal non-delivery, not a
                // successful answer to synthesize (and not cancellation of this client).
                // Let the exact notice below settle it only after confirmed handoff.
                if (event is RecipientEvent.Complete && !(event.status == null || event.status == "complete")) return@collect
                if (event is RecipientEvent.Complete && silentTerminal) return@collect
                val decision = tracker.onEvent(event) ?: return@collect
                if (decision.role == SpokenRole.FINAL) {
                    finalDecision = decision
                    finalComplete = event is RecipientEvent.Complete && (event.status == null || event.status == "complete")
                }
                notifyResponse(request, decision)
                val text = decision.speakText ?: return@collect
                val muteStamp = mutedRevision
                if (choice() == VoiceOutput.None) {
                    if (decision.role != SpokenRole.FINAL) tracker.interimLeftInText(decision.text)
                    return@collect
                }
                try {
                    val result = playResponse(request, route.destination.storedSessionId, event as? RecipientEvent.Complete,
                        decision.role, sequence++, text, muteStamp, privateSeen)
                    if (result == AutomaticReplyResult.PLAYED) spoken += decision.role
                    if (decision.role == SpokenRole.FINAL) {
                        finalOwed = result == AutomaticReplyResult.OWED
                        finalDuplicate = result == AutomaticReplyResult.DUPLICATE
                    } else if (result == AutomaticReplyResult.SILENT) tracker.interimLeftInText(decision.text)
                } catch (error: HermesException) {
                    // A lost FIRST/MIDDLE response must not prevent the FINAL from playing.
                    if (decision.role == SpokenRole.FINAL) throw error
                    failure = "${decision.role.name.lowercase()}_playback_failed: ${error.message}"
                    failureError = error
                } catch (error: IOException) {
                    if (decision.role == SpokenRole.FINAL) throw error
                    failure = "${decision.role.name.lowercase()}_playback_failed: network"
                    failureError = error
                }
            }
        } catch (error: HermesException) {
            failure = error.message ?: error.javaClass.simpleName
            failureError = error
            replyMayArrive = !finalComplete && error.replyMayStillArrive()
        } catch (error: IOException) {
            failure = "network: ${error.javaClass.simpleName}"
            failureError = error
            replyMayArrive = !finalComplete
        } finally {
            activity?.end(request.turnId, false)
            acceptedTurns?.idle(request.turnId)
        }
        // A real, non-empty final answer was received (never an interim, empty or errored completion): its audio decides the alert.
        finalDecision?.takeIf { finalComplete && it.text.isNotEmpty() }?.let { final ->
            val heard = finalDuplicate || SpokenRole.FINAL in spoken ||
                (final.reason == "final_already_spoken" && (SpokenRole.FIRST in spoken || SpokenRole.MIDDLE in spoken))
            if (heard && final.reason == "final_already_spoken") turnOutput?.alreadyPlayed(
                AutomaticReply(request, route.destination.storedSessionId, finalRowId, finalUid, SpokenRole.FINAL,
                    sequence, final.text, recoveryClock(), false))
            finalHandedOver = true
            emitFinalReply(request, ReplyAlert.identityOf(request.turnId, "final"), route.destination.storedSessionId, FinalReplySource.OWN, heard, false, final.text,
                quiet = privateSeen.get(), handled = { if (!replyMayArrive) acceptedTurns?.settle(request.turnId) },
                finalRowId=finalRowId, owed=finalOwed, messageUid=finalUid)
        }
        if (silentTerminal && !finalHandedOver && !replyMayArrive) acceptedTurns?.settle(request.turnId)
        if (!replyMayArrive && !finalHandedOver && !silentTerminal && request.turnId !in stopRequested) {
            // A notice is not an answer to synthesize, replay or follow. Use normal delivery,
            // retaining owed authority unless the exact identity's surface confirms handoff.
            val target = alertTarget()
            val quiet = privateSeen.get() || privateOutputNow()
            val notice = when (failureError) {
                is com.rumi.hermesvoice.core.HermesTurnFailedException -> com.rumi.hermesvoice.core.net.AcceptedTurnReconciler.NOTICE_FAILED
                is HermesException -> com.rumi.hermesvoice.core.net.AcceptedTurnReconciler.NOTICE_NOT_FOUND
                else -> com.rumi.hermesvoice.core.net.AcceptedTurnReconciler.NOTICE_NO_ANSWER
            }
            hand(FinalReply(ReplyAlert.identityOf(request.turnId, "notice"), route.destination.storedSessionId,
                target?.device ?: request.origin, heard = false, cancelled = false, source = FinalReplySource.OWN,
                sink = if (quiet) null else target?.sink, text = notice, quiet = quiet,
                noticeTitle = com.rumi.hermesvoice.core.net.AcceptedTurnReconciler.NOTICE_TITLE, namespace = request.namespace)) { acceptedTurns?.settle(request.turnId) }
        }
        if (finalComplete && choice() == VoiceOutput.None && failureError is HermesPlaybackException) failure = null
        val outcome = when {
            failure != null && SpokenRole.FINAL !in spoken -> VoiceTurnOutcome.DeliveredResponseFailed(route, spoken.toList(), failure!!).also {
                val c = com.rumi.hermesvoice.core.diag.DiagClassify.of(failureError)
                it.diagCause = c.cause
                it.diagStatus = c.status
                it.diagStage = if (failureError is HermesPlaybackException) com.rumi.hermesvoice.core.diag.DiagStage.PLAYBACK else com.rumi.hermesvoice.core.diag.DiagStage.RECEIVE
                it.note = com.rumi.hermesvoice.core.headset.HeadsetText.fixedNote(failureError?.message)
            }
            else -> VoiceTurnOutcome.Completed(route, spoken.toList())
        }
        diagnostic(request, "responses", "${delivered.turn.diagnostics()} spoken=${spoken.joinToString(",").ifEmpty { "none" }} " +
            "outcome=${outcome.javaClass.simpleName}")
        return outcome to sequence
    }

    private suspend fun playResponse(request: VoiceTurnRequest, session: String, event: RecipientEvent.Complete?,
                                     role: SpokenRole, seq: Int, text: String, muteStamp: Long,
                                     privateSeen: java.util.concurrent.atomic.AtomicBoolean): AutomaticReplyResult {
        if (request.sentByVoice) (route() as? VoiceRoute.Blocked)?.let { throw HermesPlaybackException(it.note) }
        return if (turnOutput != null) {
            val binding = java.util.concurrent.atomic.AtomicReference<Pair<VoiceOutput, AudioEndpoint>?>()
            val reply = AutomaticReply(request, session, event?.finalRowId,
                event?.messageUid.orEmpty(), role, seq, text, recoveryClock() + followWindow(), false,
                liveOutputAllowed = { muteStamp == mutedRevision && route() !is VoiceRoute.Blocked && (binding.get()?.let { it.second == route().privateEndpoint } ?: true) })
            val playBefore = monotonicMs() + laterDeferMaxMs
            turnOutput.deliver(reply) { followup, current, confirmed ->
                muteStamp == mutedRevision && speakOwn(request, role, seq, text, privateSeen, current, confirmed, followup, playBefore, binding)
            }
        } else if (speakOwn(request, role, seq, text, privateSeen)) AutomaticReplyResult.PLAYED else AutomaticReplyResult.TEXT
    }

    private fun followWindow() = laterWindowProvider?.let { provider ->
        provider().takeIf { it in LATER_WINDOW_MIN_MS..LATER_WINDOW_MAX_MS } ?: LATER_WINDOW_MS
    } ?: laterWindowMs

    /** The window bounds arrivals. Without turn consent or headset policy, a follow can listen silently for a future Live owner. */
    private fun follow(request: VoiceTurnRequest, turn: SubmittedTurn, firstSequence: Int, storedSessionId: String,
                       stopStamp: Long = followStops.get()) {
        val scope = laterScope
        val reportEnd = followEnabled()
        if (scope == null || (turnOutput == null && !reportEnd)) return turn.release()
        val windowMs = followWindow()
        val until = recoveryClock() + windowMs
        var started = false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            started = true
            // A reply dropped from the queue by a Stop (or the option switched off) is reported as such.
            val arrived = Channel<LaterReply>(LATER_QUEUE_MAX) { it.dropped(stoppedDetail(), cancelled = !it.admitting) }
            val speaker = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    for (reply in arrived) speakLater(reply)
                } finally {
                    // Stopped: anything still queued is reported as not played (the channel's undelivered handler).
                    arrived.cancel()
                }
            }
            var sequence = firstSequence
            var reason = "released"
            try {
                reason = when (turn.collectLater(windowMs) { event ->
                    if (!request.sentByVoice && !choice().explicit) return@collectLater
                    if (turnOutput == null && !followEnabled()) throw LaterStopped()
                    val text = event.text.trim()
                    val turnConsent = speaksLater()
                    val forcedByHeadset = turnConsent && requiresDefaultHeadset()
                    if (text.isNotEmpty() && !com.rumi.hermesvoice.core.net.SilentControl.isWholeResponse(text) &&
                        (turnConsent || turnOutput?.canOweLaterReplyToLive(request) == true)) {
                        admit(arrived, LaterReply(request, storedSessionId, text, sequence++, monotonicMs() + laterDeferMaxMs, headsetOnly = forcedByHeadset,
                            finalRowId = event.finalRowId, messageUid = event.messageUid, until = until, reportDrop = turnConsent))
                    }
                }) {
                    LaterEnd.WINDOW -> "window"
                    LaterEnd.SUPERSEDED -> "superseded"
                    LaterEnd.DISCONNECTED -> "disconnected"
                    LaterEnd.RELEASED -> "released"
                }
            } catch (stopped: CancellationException) {
                reason = if (followEnabled()) "stopped" else "off"
                throw stopped
            } finally {
                arrived.close()
                turn.release()
                if (reportEnd) {
                    listener.onLaterFollowEnded(request.turnId, reason)
                    request.listener?.onLaterFollowEnded(request.turnId, reason)
                }
            }
            // Arrivals ended; replies that already arrived are still spoken, each within its own bounds.
            speaker.join()
        }
        followers += job
        job.invokeOnCompletion {
            followers -= job
            if (!started) turn.release()
        }
        if (followStops.get() == stopStamp) job.start() else job.cancel()
    }

    /** A reply to be spoken: the turn's own response ([own]) or a later reply. */
    private open inner class Utterance(
        val request: VoiceTurnRequest,
        val role: SpokenRole,
        val sequence: Int,
        val text: String,
        deadlineMs: Long,
        val own: Boolean,
    ) {
        /** When an attempt to begin the next clip stops waiting for a free speaker: renewed once each clip is ready. */
        @Volatile var deadlineMs: Long = deadlineMs

        /** The device its sink confirmed it played to the end on ([markPlayed]); written under the floor lock. */
        @Volatile var playedOn: VoiceOrigin? = null

        /** The target to use instead of the last sender when Default leaves the clip unbound. */
        open val fixedTarget: PlaybackTarget? get() = null
        open val strictDevice: Boolean get() = false

        /** Requires headset consent for automatic speech. Also preserves privacy for a replay under Default. */
        open val headsetOnly: Boolean get() = false
        var current: () -> Boolean = { true }
        var confirmed: () -> Unit = {}
        var offer: () -> Boolean = { true }
        @Volatile var offeredClip = -1
        var firstClipRefused: () -> Unit = {}
        /** True right before the first clip goes to its sink; false once that sink refused it as busy, so nothing of it was played. */
        var playing: suspend (Boolean) -> Unit = {}
        var revalidateBeforeClip: suspend () -> Boolean = { true }
        var proactiveBodyScope: String? = null
        var proactiveGeneration: Long? = null

        val muteStamp = mutedRevision
        var selected = choice()
        var watch: PlaybackTarget? = null
        /** The attachment chosen at the first bound clip, retained across chunks and microphone interruptions. */
        @Volatile var binding: AudioEndpoint? = null
    }

    /** One later reply that arrived: spoken (or not) and reported exactly once. */
    private inner class LaterReply(request: VoiceTurnRequest, val storedSessionId: String, text: String, sequence: Int, deadlineMs: Long, headsetOnly: Boolean,
                                   val finalRowId: Long?, val messageUid: String, val until: Long, private val reportDrop: Boolean) :
        Utterance(request, SpokenRole.FINAL, sequence, text, deadlineMs, own = false) {
        override val headsetOnly: Boolean = headsetOnly

        private val reported = java.util.concurrent.atomic.AtomicBoolean(false)

        /** True only while [admit] tries to queue it: a refusal then is not a Stop's drop. */
        @Volatile var admitting = false

        fun settle(): Boolean {
            if (!reported.compareAndSet(false, true)) return false
            laterPending.decrementAndGet()
            return true
        }

        fun dropped(detail: String, cancelled: Boolean = false) {
            if (reportDrop || playedOn != null) reportNotPlayed(detail, cancelled) else settle()
        }

        fun unplayed(attempt: LaterAttempt) {
            if (reportDrop || playedOn != null) report(attempt) else settle()
        }

        /** [cancelled]: the user's Stop (or switching later replies off) ended it, so it is no arrival to alert about. */
        fun report(played: Boolean, detail: String, cancelled: Boolean = false, owed: Boolean = false) {
            if (!settle()) return
            listener.onLaterReply(request.turnId, played, detail)
            request.listener?.onLaterReply(request.turnId, played, detail)
            emitFinalReply(request, ReplyAlert.identityOf(request.turnId, "later$sequence"), storedSessionId, FinalReplySource.LATER, played, cancelled && !played, text,
                quiet = binding?.type?.let { it != EndpointType.BUILTIN_SPEAKER } == true || headsetOnly, finalRowId = finalRowId, owed = owed, messageUid = messageUid)
        }

        /** Not played for [detail], unless its sink already confirmed it played to the end: then that is the truth. */
        fun reportNotPlayed(detail: String, cancelled: Boolean = false) {
            val device = playedOn
            if (device != null) report(true, device.name.lowercase()) else report(false, detail, cancelled)
        }
    }

    /**
     * [quiet] retains privacy when an external output was lost during speech. A private arrival alert
     * stays visual on the Phone and is never sent to the Watch to sound there. None restores ordinary alerts.
     */
    private fun emitFinalReply(request: VoiceTurnRequest, identity: String, storedSessionId: String, source: FinalReplySource, heard: Boolean, cancelled: Boolean, text: String, quiet: Boolean = false,
                               handled: () -> Unit = {}, finalRowId:Long?=null, owed:Boolean=false, messageUid: String = "") {
        val output = route()
        val privateLost = choice().requiresExternal && output is VoiceRoute.Blocked
        val silent = owed || (choice() != VoiceOutput.None && (quiet || privateLost || output.privateEndpoint != null))
        if (!heard && !cancelled && !owed && text.isNotBlank()) {
            rememberUnplayed(identity, Unplayed(request.turnId, request.origin, request.sink, request.listener, text, silent, request.originNodeId, storedSessionId))
        }
        val target = alertTarget()
        hand(FinalReply(identity, storedSessionId, target?.device ?: request.origin, heard, cancelled, source, if (silent) null else target?.sink, text, quiet = silent, canonicalRowId=finalRowId, namespace=request.namespace, messageUid=messageUid), handled)
    }

    private fun hand(reply: FinalReply, handled: () -> Unit) {
        val delivery = deliver
        runCatching {
            if (delivery == null) {
                finalReply(reply)
                handled()
            } else {
                delivery(reply) { ok -> if (ok) handled() }
            }
        }
    }

    /** Queues [reply] for this follow's speaker; too many waiting (here or over all follows) is reported at once. */
    private fun admit(arrived: Channel<LaterReply>, reply: LaterReply) {
        val pending = laterPending.incrementAndGet()
        (route() as? VoiceRoute.Blocked)?.let { return reply.dropped(it.note) }
        reply.admitting = true
        val queued = try {
            pending <= LATER_PENDING_MAX && arrived.trySend(reply).isSuccess
        } finally {
            reply.admitting = false
        }
        if (!queued) reply.dropped("not played: too many later replies waiting")
    }

    private fun stoppedDetail(): String = if (followEnabled()) "not played: stopped" else "not played: switched off"

    private sealed class LaterAttempt {
        class Played(val device: VoiceOrigin) : LaterAttempt()

        /** One clip of a longer reply played to its end; the next chunk still has to be spoken. */
        object ClipPlayed : LaterAttempt()

        /** The speaker or the target's microphone turned busy (a recording; the Watch refused it as busy): try again. */
        object Busy : LaterAttempt()

        /** A newer request took the speaker while it played. */
        object Superseded : LaterAttempt()

        /** It can't be spoken: [detail] says why. */
        class Failed(val detail: String) : LaterAttempt()
    }

    private fun LaterReply.report(attempt: LaterAttempt): Unit = when (attempt) {
        is LaterAttempt.Played -> report(true, attempt.device.name.lowercase())
        is LaterAttempt.Failed -> reportNotPlayed(attempt.detail)
        LaterAttempt.Superseded -> reportNotPlayed("stopped: a newer request took the speaker")
        LaterAttempt.Busy -> reportNotPlayed("not played: the speaker or microphone stayed busy")
        LaterAttempt.ClipPlayed -> error("a clip is not a reply result")
    }

    /** A reply's chunks, synthesized with a diagnostic per chunk (metadata only). */
    private fun chunkedFor(request: VoiceTurnRequest, role: SpokenRole, text: String, scope: CoroutineScope): ChunkedSpeech =
        ChunkedSpeech(speech, text, scope, beforeSynthesis = {
            (route() as? VoiceRoute.Blocked)?.let { throw HermesPlaybackException(it.note) }
        }) { index, count, chars, ms, bytes, failure ->
            listener.onSpeechChunk(request.turnId, index, count, ms, failure)
            val part = if (count > 1) " part=${index + 1}/$count" else ""
            diagnostic(request, "speech", "role=$role chars=$chars ms=$ms " + (if (failure == null) "bytes=$bytes" else "failed=$failure") + part)
        }

    /** One later reply: spoken (see [speakDeferred]) and reported exactly once: played on a device, or why not. */
    private suspend fun speakLater(reply: LaterReply) {
        try {
            if (turnOutput != null) {
                val item = AutomaticReply(reply.request, reply.storedSessionId, reply.finalRowId, reply.messageUid,
                    reply.role, reply.sequence, reply.text, reply.until, true, reply.headsetOnly,
                    liveOutputAllowed = { reply.muteStamp == mutedRevision && route() !is VoiceRoute.Blocked })
                var attempt: LaterAttempt? = null
                val result = turnOutput.deliver(item) { _, current, confirmed ->
                    if (reply.muteStamp != mutedRevision) return@deliver false
                    val utterance = object : Utterance(reply.request, reply.role, reply.sequence, reply.text, reply.deadlineMs, false) {
                        override val headsetOnly = reply.headsetOnly
                    }
                    utterance.selected = reply.selected
                    utterance.binding = reply.binding
                    utterance.current = current
                    utterance.confirmed = { reply.playedOn = utterance.playedOn; confirmed() }
                    try { playUtterance(utterance).also { attempt = it } is LaterAttempt.Played || utterance.playedOn != null }
                    finally { reply.selected = utterance.selected; reply.binding = utterance.binding }
                }
                when (result) {
                    AutomaticReplyResult.PLAYED -> reply.report(true, reply.playedOn?.name?.lowercase() ?: "played")
                    AutomaticReplyResult.OWED -> reply.report(false, "queued for Live", owed = true)
                    AutomaticReplyResult.DUPLICATE, AutomaticReplyResult.SILENT -> reply.settle()
                    AutomaticReplyResult.TEXT -> reply.unplayed(attempt ?: LaterAttempt.Failed("not played"))
                }
                return
            }
            reply.report(playUtterance(reply))
        } catch (error: HermesException) {
            reply.dropped((error.message ?: error.javaClass.simpleName).take(160))
        } catch (error: IOException) {
            reply.dropped("network: ${error.javaClass.simpleName}")
        } catch (stopped: CancellationException) {
            // A Stop (or off) that lands after the sink confirmed the end reports what happened: played.
            reply.dropped(stoppedDetail(), cancelled = true)
            throw stopped
        } finally {
            reply.settle()
        }
    }

    /**
     * The turn's own response [text]: synthesized in chunks ([TtsBatcher]) and spoken through the same speaker arbiter as
     * a later reply, so it waits (never plays over a recording or another reply, never cancels one, and is not dropped
     * silently) and an acknowledgement waits for it. Throws [HermesPlaybackException] when it can't be spoken.
     */
    private suspend fun speakOwn(request: VoiceTurnRequest, role: SpokenRole, sequence: Int, text: String,
                                 privateSeen: java.util.concurrent.atomic.AtomicBoolean, current: () -> Boolean = { true },
                                 confirmed: () -> Unit = {}, followup: Boolean = false,
                                 deadline: Long = monotonicMs() + laterDeferMaxMs,
                                 binding: java.util.concurrent.atomic.AtomicReference<Pair<VoiceOutput, AudioEndpoint>?>? = null): Boolean {
        val utterance = object : Utterance(request, if (followup) SpokenRole.FINAL else role, sequence, text, deadline, own = !followup) {
            override val headsetOnly = followup && requiresDefaultHeadset()
        }
        utterance.binding = binding?.get()?.takeIf { it.first == utterance.selected }?.second
        utterance.current = current
        utterance.confirmed = confirmed
        try {
            if (followup && laterPending.incrementAndGet() > LATER_PENDING_MAX) return false
            when (val result = playUtterance(utterance)) {
                is LaterAttempt.Played -> return true
                is LaterAttempt.Failed -> if (result.detail == HeadsetText.PLAYBACK_OFF) return false else throw HermesPlaybackException(result.detail)
                LaterAttempt.Superseded -> if (!current()) return false else throw HermesPlaybackException("stopped: a newer request took the speaker")
                LaterAttempt.Busy -> throw HermesPlaybackException("not played: the speaker or microphone stayed busy")
                LaterAttempt.ClipPlayed -> error("a clip is not a reply result")
            }
        } catch (error: HermesException) {
            if (utterance.playedOn == null && (utterance.muteStamp != mutedRevision || error.message == HeadsetText.PLAYBACK_OFF)) return false
            if (utterance.playedOn == null) throw error
            return true
        } finally {
            binding?.set(utterance.binding?.let { utterance.selected to it })
            if (utterance.binding?.let { it.type != EndpointType.BUILTIN_SPEAKER } == true) privateSeen.set(true)
            if (followup) laterPending.decrementAndGet()
        }
    }

    private suspend fun playUtterance(utterance: Utterance): LaterAttempt = coroutineScope {
        val chunked = chunkedFor(utterance.request, utterance.role, utterance.text, this)
        try { speakDeferred(utterance, chunked) } finally { chunked.close() }
    }

    /**
     * Plays a canonical follow-up, using own-reply rules for a turn FINAL returned to its origin. [playing] brackets what a process
     * lost from here on could already have said: true just before the first clip is handed off, false if it was refused as busy.
     */
    suspend fun speakFollowup(target: PlaybackTarget, session: String, row: Long, text: String,
                              current: () -> Boolean = { true }, startWithinMs: Long = laterDeferMaxMs,
                              ownReply: Boolean = false, strictDevice: Boolean = false, offer: () -> Boolean = { true }, firstClipRefused: () -> Unit = {}, proactiveBodyScope: String? = null,
                              proactiveGeneration: Long? = null, revalidateBeforeClip: suspend () -> Boolean = { true },
                              playing: suspend (Boolean) -> Unit = {}, confirmed: () -> Unit = {}): Boolean {
        val forced = !ownReply && requiresDefaultHeadset()
        if (text.isBlank() || startWithinMs <= 0 || (!ownReply && !speaksLater())) return false
        require(session.isNotBlank() && row >= 0)
        val request = VoiceTurnRequest("follow-${java.util.UUID.randomUUID()}", target.device, ByteArray(0), "", target.sink)
        val keepDevice = strictDevice
        val reply = object : Utterance(request, SpokenRole.FINAL, 1, text.trim(), monotonicMs() + minOf(laterDeferMaxMs, startWithinMs), ownReply) {
            override val fixedTarget = target
            override val strictDevice = keepDevice
            override val headsetOnly = forced
        }
        reply.current = { current() && (ownReply || speaksLater()) }
        reply.confirmed = confirmed
        reply.playing = playing
        reply.offer = offer
        reply.firstClipRefused = firstClipRefused
        reply.revalidateBeforeClip = revalidateBeforeClip
        reply.proactiveBodyScope = proactiveBodyScope
        reply.proactiveGeneration = proactiveGeneration
        return try {
            if (!ownReply && laterPending.incrementAndGet() > LATER_PENDING_MAX) return false
            val result = playUtterance(reply)
            if (result is LaterAttempt.Failed && reply.playedOn == null && current()) {
                HeadsetText.fixedNote(result.detail)?.let { unavailableFollowup(session, row, text, it) }
            }
            result is LaterAttempt.Played || reply.playedOn != null
        }
        catch (_: HermesException) { reply.playedOn != null }
        catch (_: IOException) { reply.playedOn != null }
        finally { if (!ownReply) laterPending.decrementAndGet() }
    }

    /**
     * One reply, own or later, spoken clip by clip (a chunk of [TtsBatcher] is one clip). Each clip: its synthesis is awaited
     * with NO speaker, slot, wake gating or [laterWork] CPU hold, since nothing is audible while a request is generated;
     * then wait (no CPU hold) until the speaker is free for it: no acknowledgement waits or plays, no reply plays, the
     * target's microphone isn't claimed, it is first in line, and (a later reply only) no voice request is being
     * transmitted; then play that clip alone ([playClip]), which holds the speaker only while it is really handed off and
     * played. A busy outcome (a recording claimed the microphone, the Watch refused it as busy) goes back to waiting, with a
     * back-off, and resumes at the first chunk not confirmed played. An attempt may only begin within [laterDeferMaxMs] of
     * the reply's arrival, or (a later clip) of its synthesis completing. Synthesis and playback have no total time limit:
     * they end with their own result, an error or a disconnect, or a Stop. Never returns [LaterAttempt.Busy].
     */
    private suspend fun speakDeferred(u: Utterance, chunked: ChunkedSpeech): LaterAttempt {
        synchronized(floorLock) { replyQueue += u }
        val recovery = AudioRecoveryRun(audioPolicy, recoveryClock)
        var recovering = false
        fun audioEvent(phase: AudioPhase, waitMs: Long? = null) {
            val event = AudioRecoveryEvent(phase, recovery.attempts, recovery.elapsedMs(), recovery.lastCode, waitMs)
            diagnostic(u.request, "audio_recovery", "phase=${phase.name.lowercase()} attempt=${event.attempt} code=${event.code?.name?.lowercase() ?: "none"} " +
                "elapsed_ms=${event.elapsedMs}" + (waitMs?.let { " wait_ms=$it" } ?: ""))
            runCatching { listener.onAudioRecovery(u.request.turnId, event) }
            runCatching { u.request.listener?.onAudioRecovery(u.request.turnId, event) }
        }
        // A reply that needed a retry ends with exactly one of: recovered (a clip was heard) or ended without audio.
        fun settled(result: LaterAttempt): LaterAttempt {
            if (recovery.attempts > 0 && recovering) {
                recovering = false
                audioEvent(if (result is LaterAttempt.Played || result === LaterAttempt.ClipPlayed) AudioPhase.RECOVERED else AudioPhase.EXHAUSTED)
            }
            return result
        }
        try {
            var refusals = 0
            while (true) {
                try {
                    if (u.muteStamp != mutedRevision) return settled(LaterAttempt.Failed(HeadsetText.PLAYBACK_OFF))
                    if (!u.current()) return settled(LaterAttempt.Superseded)
                    val output = route()
                    if (output is VoiceRoute.Blocked) return settled(LaterAttempt.Failed(output.note))
                    if (output == VoiceRoute.Watch) {
                        u.watch = resolveWatch() ?: return settled(LaterAttempt.Failed(HeadsetText.OUTPUT_MISSING))
                    }
                    if (chunked.next > 0) {
                        chunked.current()
                        u.deadlineMs = monotonicMs() + laterDeferMaxMs
                    }
                    val left = u.deadlineMs - monotonicMs()
                    if (left <= 0 || withTimeoutOrNull(left) { awaitReplySpeaker(u) } == null) {
                        return settled(LaterAttempt.Failed("not played: the speaker or microphone stayed busy"))
                    }
                    (routeFor(u) as? VoiceRoute.Blocked)?.let { return settled(LaterAttempt.Failed(it.note)) }
                    if (chunked.next == 0) chunked.current()
                    when (val result = playClip(u, chunked)) {
                        is LaterAttempt.Played, is LaterAttempt.Failed, LaterAttempt.Superseded -> return settled(result)
                        LaterAttempt.ClipPlayed -> {
                            refusals = 0
                            settled(result)
                        }
                        LaterAttempt.Busy -> {
                            delay((LATER_BUSY_RETRY_MS shl refusals.coerceAtMost(3)).coerceAtMost(LATER_BUSY_RETRY_MAX_MS))
                            refusals += 1
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val wait = recovery.nextWaitMs(error)
                    if (wait == null) {
                        if (recovery.attempts > 0) audioEvent(AudioPhase.EXHAUSTED)
                        throw error
                    }
                    recovering = true
                    audioEvent(AudioPhase.WAIT_STARTED, wait)
                    if (u.own) {
                        pendingTurns.update(u.request.turnId, PendingPhase.WAITING_AUDIO)
                        notifyStage(u.request, VoiceTurnStage.AUDIO_RECOVERING)
                    }
                    // Waiting for the next attempt holds no speaker and queues behind nothing: other replies may use the speaker meanwhile.
                    if (!u.strictDevice || chunked.next == 0) synchronized(floorLock) { replyQueue -= u }
                    delay(wait)
                    if (!u.strictDevice || chunked.next == 0) synchronized(floorLock) { replyQueue += u }
                    if (u.own) notifyStage(u.request, VoiceTurnStage.RESPONDING)
                    u.deadlineMs = monotonicMs() + laterDeferMaxMs
                }
            }
        } catch (cancelled: CancellationException) {
            if (recovering) {
                recovering = false
                audioEvent(AudioPhase.CANCELLED)
            }
            throw cancelled
        } finally {
            synchronized(floorLock) { replyQueue -= u }
        }
    }

    /** Whether [u] may take the speaker now (under [floorLock]): see [speakDeferred]. */
    private fun replyFreeLocked(u: Utterance, device: VoiceOrigin): Boolean {
        if (!u.own && turnsInFlight != 0) return false
        if (acksWaiting != 0 || acksPlaying != 0 || ownership.later != null || ownership.claimedLocked(device)) return false
        // First come first served among the replies that could play now (a later reply still waits for transmissions).
        return replyQueue.firstOrNull { it.own || turnsInFlight == 0 } === u
    }

    /**
     * An unbound reply checks the output again at each clip. Once bound, the same attachment must
     * still be connected. Turning off "Use headset" leaves that binding intact. An explicit playback
     * choice change releases it, and switching to None permanently retires the interrupted utterance.
     * A reply enabled only by "Use headset" requires that headset when admitted.
     */
    private fun routeFor(u: Utterance): VoiceRoute {
        if (u.muteStamp != mutedRevision) return VoiceRoute.Blocked(HeadsetText.PLAYBACK_OFF)
        val selected = choice()
        if (u.selected != selected) {
            u.selected = selected
            u.binding = null
            u.watch = null
        }
        val output = route()
        if (output is VoiceRoute.Blocked) return output
        u.binding?.let {
            if (headset?.connected(it) != true) return VoiceRoute.Blocked(HeadsetText.PLAYBACK_LOST)
            return VoiceRoute.Bound(it)
        }
        if (u.headsetOnly && !selected.explicit && output.privateEndpoint == null)
            return VoiceRoute.Blocked(HeadsetText.NO_HEADSET)
        if (!u.request.sentByVoice && !selected.explicit) return VoiceRoute.Blocked(HeadsetText.PLAYBACK_OFF)
        if (!u.own && u !is ReplayReply && !speaksLater()) return VoiceRoute.Blocked(stoppedDetail())
        return output
    }

    /** The reader never waits for playback. One consumer makes the same interim/final decisions in order. */
    internal inner class TypedResponses(
        turnId: String, sink: PlaybackSink, private val session: String, namespace: String?, settings: ResponsePlaybackSettings,
    ) {
        private val request = VoiceTurnRequest(turnId, VoiceOrigin.PHONE, ByteArray(0), "", sink, sentByVoice = false)
            .also { it.freezeNamespace(namespace); turnOutput?.submitted(it) }
        private val tracker = RecipientResponseTracker(settings)
        private val stopStamp = followStops.get()
        private val events = Channel<Pair<RecipientEvent, Long?>>(Channel.UNLIMITED)
        private val privateSeen = java.util.concurrent.atomic.AtomicBoolean(false)
        private var sequence = 1
        private var result = AutomaticReplyResult.TEXT
        private var detail = ""
        private val speaker = background.launch(start = CoroutineStart.LAZY) {
            for ((event, stamp) in events) {
                val decision = tracker.onEvent(event) ?: continue
                notifyResponse(request, decision)
                val final = event as? RecipientEvent.Complete
                if (decision.reason == "final_already_spoken" && final != null) {
                    turnOutput?.alreadyPlayed(AutomaticReply(request, session, final.finalRowId, final.messageUid,
                        decision.role, sequence, decision.text, recoveryClock(), false))
                    result = AutomaticReplyResult.PLAYED
                    continue
                }
                val text = decision.speakText ?: continue
                val outcome = try {
                    if (stamp != mutedRevision || headset?.speaksTyped() != true) AutomaticReplyResult.SILENT
                    else playResponse(request, session, final, decision.role, sequence++, text, stamp, privateSeen)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (final != null) detail = HeadsetText.fixedNote(failure.message) ?: "not played"
                    AutomaticReplyResult.TEXT
                }
                if (final != null) result = outcome
                else if (outcome != AutomaticReplyResult.PLAYED) tracker.interimLeftInText(decision.text)
            }
        }

        init {
            followers += speaker
            speaker.invokeOnCompletion { followers -= speaker }
            speaker.start()
        }

        fun interim(event: RecipientEvent.Interim) {
            events.trySend(event to mutedRevision.takeIf { headset?.speaksTyped() == true })
        }

        fun cancel() = speaker.cancel()

        /** True transfers the subscription and the single arrival decision to the speaker. */
        fun finish(event: RecipientEvent.Complete, turn: SubmittedTurn? = null,
                   done: (Boolean, Boolean, String) -> Unit = { _, _, _ -> }): Boolean {
            if (headset?.speaksTyped() != true || event.text.isBlank()) {
                cancel()
                return false
            }
            events.trySend(event to mutedRevision)
            events.close()
            speaker.invokeOnCompletion { failure ->
                val heard = result == AutomaticReplyResult.PLAYED || result == AutomaticReplyResult.DUPLICATE
                val cancelled = !heard && failure is CancellationException
                val id = request.turnId
                try {
                    if (!cancelled && detail.isNotEmpty()) runCatching { listener.onLaterReply(id, false, detail) }
                    emitFinalReply(request, ReplyAlert.identityOf(id, "reply"), session, FinalReplySource.TEXT,
                        heard, cancelled, event.text, quiet = privateSeen.get(), handled = { acceptedTurns?.settle(id) },
                        finalRowId = event.finalRowId, owed = result == AutomaticReplyResult.OWED, messageUid = event.messageUid)
                    done(heard, cancelled, detail)
                } finally {
                    acceptedTurns?.idle(id)
                    if (turn != null) {
                        if (failure == null && headset?.speaksTyped() == true) follow(request, turn, sequence, session, stopStamp)
                        else turn.release()
                    }
                }
            }
            return true
        }
    }

    internal fun typedResponses(id: String, session: String, namespace: String?, settings: ResponsePlaybackSettings) =
        privateSink?.let { TypedResponses(id, it, session, namespace, settings) }

    /** A standalone typed answer, including a New chat clarification, has no destination follow. */
    fun speakTypedFinal(turnId: String, sink: PlaybackSink, text: String, storedSessionId: String = "",
                        done: (heard: Boolean, cancelled: Boolean, detail: String) -> Unit): Boolean {
        if (text.isBlank() || headset?.speaksTyped() != true) return false
        return TypedResponses(turnId, sink, storedSessionId, replyNamespace(), ResponsePlaybackSettings())
            .finish(RecipientEvent.Complete(text, "complete"), done = done)
    }

    /**
     * Under Default, an already bound or headset-only utterance still waits for the Phone microphone.
     * Its attachment or headset eligibility is checked when the speaker becomes free.
     */
    private fun speakerDevice(u: Utterance): VoiceOrigin? {
        if (u.muteStamp != mutedRevision) return null
        if (choice() == VoiceOutput.Default && (u.headsetOnly || (u.selected == VoiceOutput.Default && u.binding != null)))
            return VoiceOrigin.PHONE
        return routeFor(u).device(u.fixedTarget?.device ?: playbackRoute.current()?.device)
    }

    private fun replySpeakerFree(u: Utterance): Boolean {
        val target = speakerDevice(u) ?: return true
        return synchronized(floorLock) { replyFreeLocked(u, target) }
    }

    private suspend fun awaitReplySpeaker(u: Utterance) {
        while (!replySpeakerFree(u)) delay(if (u.own) OWN_POLL_MS else LATER_POLL_MS)
    }

    /**
     * Admits ONE clip of the reply (chunk [ChunkedSpeech.next], already synthesized) to the target's speaker, atomically with
     * the microphone claims and the arbiter's state ([AudioOwnership]), and plays it. The speaker slot and [laterSpeaker] are
     * held from that admission to the end of this clip only, never while the next chunk is being synthesized. Then
     * [laterSpeaker] is told, an open wake window there closes, and it plays. An acknowledgement stops a later reply's
     * clip (Superseded) but waits for an own reply's; a recording's claim stops either (Busy: it resumes at the first chunk not
     * confirmed played) unless the sink already confirmed the clip played to the end ([PlaybackSink.playConfirmed],
     * recorded by [markPlayed] / [ChunkedSpeech.played] under the lock before the sink resumes this job): completion wins, so
     * a confirmed clip is never played twice and a confirmed reply is never reported as not played. A recording still waits for
     * its teardown ([LaterSlot.stopped]). Returns [LaterAttempt.Played] when the LAST chunk was confirmed, and
     * [LaterAttempt.ClipPlayed] when an earlier one was.
     */
    private suspend fun playClip(u: Utterance, chunked: ChunkedSpeech): LaterAttempt = coroutineScope {
        if (!u.current()) return@coroutineScope LaterAttempt.Superseded
        val revision = outputRevision
        val output = routeFor(u)
        val target = when (output) {
            is VoiceRoute.Blocked -> return@coroutineScope LaterAttempt.Failed(output.note)
            VoiceRoute.LastDevice -> u.fixedTarget ?: playbackRoute.current() ?: return@coroutineScope LaterAttempt.Busy
            VoiceRoute.Watch -> u.fixedTarget?.takeIf { u.strictDevice && it.device == VoiceOrigin.WATCH }
                ?: u.watch ?: resolveWatch() ?: return@coroutineScope LaterAttempt.Failed(HeadsetText.OUTPUT_MISSING)
            is VoiceRoute.Bound -> {
                u.binding = output.endpoint
                val sink = if (!u.request.sentByVoice || (u.strictDevice && u.request.origin == VoiceOrigin.PHONE))
                    u.request.sink else privateSink
                PlaybackTarget(VoiceOrigin.PHONE, sink ?: return@coroutineScope LaterAttempt.Failed(HeadsetText.NO_PRIVATE_SINK))
            }
        }
        if (u.strictDevice && choice() == VoiceOutput.Default && target.device != u.fixedTarget?.device)
            return@coroutineScope LaterAttempt.Failed("not played: private output is on another device")
        val device = target.device
        if (u.role == SpokenRole.FINAL) FieldTrace.current?.event("reply_route", "target" to device.name.lowercase(),
            "headset" to (output.privateEndpoint != null), turnId = u.request.turnId)
        val index = chunked.next
        if (u.strictDevice && u.offeredClip == index)
            return@coroutineScope LaterAttempt.Failed("not played: previous offer is uncertain")
        val last = index == chunked.size - 1
        val fullCue = PlaybackCue(u.request.turnId, u.request.origin, u.role, u.sequence, u.text, device,
            later = !u.own, deferrable = u.own, headset = u.binding,
            proactiveBodyScope = u.proactiveBodyScope, proactiveGeneration = u.proactiveGeneration)
        lateinit var slot: LaterSlot
        val play = launch(start = CoroutineStart.LAZY) {
            // An open wake window closes now that it was told a reply holds this speaker; it is never spoken over.
            withTimeoutOrNull(LATER_WINDOW_CLOSE_MS) { while (wakeListening(device)) delay(LATER_POLL_MS) } ?: return@launch
            try {
                // The hold is renewed per clip: a long reply never outlasts it, and none is held while it waits.
                laterWork {
                    val audio = chunked.current()
                    if (!u.current() || revision != outputRevision) return@laterWork
                    if (u.strictDevice && !u.revalidateBeforeClip()) throw HermesPlaybackException("audio source unavailable")
                    val clip = if (chunked.size == 1) fullCue else fullCue.copy(text = chunked.chunks[index], part = index)
                    val cue = if (!u.strictDevice) clip else clip.copy(noEffect = u.firstClipRefused.takeIf { index == 0 && u.proactiveBodyScope != null }, beforeOffer = {
                        val sameOutput = revision == outputRevision && (index > 0 || (route() as? VoiceRoute.Bound)?.endpoint?.id == clip.headset?.id)
                        (u.current() && sameOutput && u.offer()).also { allowed ->
                            if (allowed) u.offeredClip = index
                        }
                    })
                    if (index == 0) u.playing(true)
                    // The sink confirms the end from its own completion signal, before it resumes this (cancellable) job.
                    target.sink.playConfirmed(audio, cue) {
                        if (last) markPlayed(slot, u, fullCue, returned = false) else chunked.played(index)
                    }
                    // The sink returned normally: by its contract it played to the end (even if a stop came too late to stop it).
                    if (last) markPlayed(slot, u, fullCue, returned = true)
                    chunked.played(index)
                }
            } catch (refused: HermesPlaybackBusyException) {
                if (index == 0) u.playing(false)
                if (u.strictDevice && u.proactiveBodyScope == null) {
                    u.offeredClip = -1
                    if (index == 0) u.firstClipRefused()
                }
                return@launch
            }
        }
        slot = LaterSlot(device, play, own = u.own)
        val admitted = synchronized(floorLock) {
            (revision == outputRevision && (u.fixedTarget != null || output != VoiceRoute.LastDevice || playbackRoute.current() === target) && replyFreeLocked(u, device)).also { if (it) ownership.later = slot }
        }
        if (!admitted) {
            play.cancel()
            return@coroutineScope LaterAttempt.Busy
        }
        laterSpeaker(device, true)
        if (u.own) pendingTurns.update(u.request.turnId, PendingPhase.SPEAKING)
        // Let go the moment its job ends, on every path; only then may a recording waiting for it open the microphone.
        play.invokeOnCompletion {
            try {
                laterSpeaker(device, false)
            } finally {
                slot.stopped.complete(Unit)
            }
        }
        try {
            play.start()
            play.join()
        } finally {
            synchronized(floorLock) { if (ownership.later === slot) ownership.later = null }
            if (u.own) pendingTurns.update(u.request.turnId, PendingPhase.AWAITING)
        }
        val (completed, yielded) = synchronized(floorLock) { slot.completed to slot.yielded }
        when {
            completed -> LaterAttempt.Played(device)
            chunked.next > index -> LaterAttempt.ClipPlayed
            yielded -> LaterAttempt.Busy
            play.isCancelled -> LaterAttempt.Superseded
            // Refused as busy by the Watch, or the wake window did not close in time.
            else -> LaterAttempt.Busy
        }
    }

    /**
     * The sink confirmed [slot]'s reply played to the end: recorded once, under the floor lock, so a
     * recording's claim or a newer request that comes after it can neither stop it, replay it nor
     * report it as not played. A completion signal ([returned] false) for an attempt that was
     * already stopped (yielded, superseded, cancelled) is ignored: a stale or late callback can't
     * turn a stopped attempt into a played one. A normal return of the sink ([returned]) is its
     * contract's own confirmation and always counts.
     */
    private fun markPlayed(slot: LaterSlot, reply: Utterance, cue: PlaybackCue, returned: Boolean) {
        val first = synchronized(floorLock) {
            (!slot.completed && (returned || (!slot.yielded && !slot.superseded && !slot.job.isCancelled))).also {
                if (it) {
                    slot.completed = true
                    reply.playedOn = slot.device
                }
            }
        }
        if (!first) return
        reply.confirmed()
        listener.onPlayed(cue)
        reply.request.listener?.onPlayed(cue)
    }

    private fun diagnostic(request: VoiceTurnRequest, stage: String, detail: String) {
        listener.onDiagnostic(request.turnId, stage, detail)
        request.listener?.onDiagnostic(request.turnId, stage, detail)
    }

    /** [speech] for the short acknowledgement [role], bounded by [ackSynthesisMaxMs], with its length, duration and size (or failure class) as a diagnostic. */
    private suspend fun timedSpeak(request: VoiceTurnRequest, role: SpokenRole, text: String): SpokenAudio {
        val started = System.nanoTime()
        try {
            val audio = withTimeoutOrNull(ackSynthesisMaxMs) { speech.speak(text) }
                ?: throw HermesProtocolException("speech synthesis of the acknowledgement took too long")
            diagnostic(request, "speech", "role=$role chars=${text.length} ms=${(System.nanoTime() - started) / 1_000_000} bytes=${audio.bytes.size}")
            return audio
        } catch (error: Exception) {
            diagnostic(request, "speech", "role=$role chars=${text.length} ms=${(System.nanoTime() - started) / 1_000_000} failed=${error.javaClass.simpleName}")
            throw error
        }
    }

    /**
     * Plays the acknowledgement on the playback target. It waits for the reply that is playing (an own reply is never
     * cut off by a newer request) and for other acknowledgements; a LATER reply that plays is stopped first. While it
     * waits or plays, replies that are ready give way to it.
     */
    private suspend fun playAck(request: VoiceTurnRequest, audio: SpokenAudio, text: String, revision: Long) {
        synchronized(floorLock) { acksWaiting += 1 }
        var waiting = true
        try {
            while (true) {
                if (revision != outputRevision) return
                var stopLater: LaterSlot? = null
                val admitted = synchronized(floorLock) {
                    val slot = ownership.later
                    when {
                        acksPlaying > 0 || (slot != null && slot.own && !slot.completed) -> false
                        slot != null && !slot.completed -> {
                            // A later reply confirmed played to the end is left alone (it only ends its job); any other is stopped.
                            slot.superseded = true
                            ownership.later = null
                            stopLater = slot
                            false
                        }
                        else -> {
                            acksPlaying += 1
                            acksWaiting -= 1
                            waiting = false
                            true
                        }
                    }
                }
                stopLater?.let {
                    it.job.cancel(TurnSupersededException())
                    it.job.join()
                }
                if (admitted) break
                if (stopLater == null) delay(ACK_POLL_MS)
            }
            try {
                if (revision == outputRevision) timedHandOff(request, audio, SpokenRole.ACK, 0, text)
            } finally {
                synchronized(floorLock) { acksPlaying -= 1 }
            }
        } finally {
            if (waiting) synchronized(floorLock) { acksWaiting -= 1 }
        }
    }

    /** [handOff], with the device and how long it took to be confirmed (or how it failed) as a diagnostic. */
    private suspend fun timedHandOff(request: VoiceTurnRequest, audio: SpokenAudio, role: SpokenRole, sequence: Int, text: String) {
        val started = System.nanoTime()
        val device = route().device(playbackRoute.current()?.device ?: request.origin)?.name?.lowercase()
        try {
            handOff(request, audio, role, sequence, text)
            diagnostic(request, "handoff", "role=$role seq=$sequence device=$device ms=${(System.nanoTime() - started) / 1_000_000} confirmed=true")
        } catch (error: Throwable) {
            diagnostic(request, "handoff", "role=$role seq=$sequence device=$device ms=${(System.nanoTime() - started) / 1_000_000} " +
                "failed=${error.javaClass.simpleName}")
            throw error
        }
    }

    /** Resolves the playback device now, not when the turn started, and plays there. */
    private suspend fun handOff(request: VoiceTurnRequest, audio: SpokenAudio, role: SpokenRole, sequence: Int, text: String) {
        val output = route()
        val target = when (output) {
            is VoiceRoute.Blocked -> return
            VoiceRoute.LastDevice -> playbackRoute.current() ?: PlaybackTarget(request.origin, request.sink)
            VoiceRoute.Watch -> resolveWatch() ?: return
            is VoiceRoute.Bound -> PlaybackTarget(VoiceOrigin.PHONE, privateSink ?: return)
        }
        val cue = PlaybackCue(request.turnId, request.origin, role, sequence, text, target.device, headset = (output as? VoiceRoute.Bound)?.endpoint)
        try {
            target.sink.play(audio, cue)
        } catch (skipped: HermesPlaybackException) {
            if (output == VoiceRoute.LastDevice) throw skipped
            return
        }
        listener.onPlayed(cue)
        request.listener?.onPlayed(cue)
    }

    private fun sttEvent(request: VoiceTurnRequest, event: SttRecoveryEvent) {
        runCatching { listener.onSttRecovery(request.turnId, event) }
        runCatching { request.listener?.onSttRecovery(request.turnId, event) }
    }

    /** The moment the transcript is needed by: the recovery budget from the first attempt, or the caller's own tighter deadline. */
    private fun recoveryEnd(request: VoiceTurnRequest, startedAt: Long): Long =
        minOf(startedAt + sttPolicy.budgetMs, request.callerDeadlineMs ?: Long.MAX_VALUE)

    private fun sttFailureEvent(request: VoiceTurnRequest, phase: SttPhase, attempt: Int, elapsed: Long, error: Throwable?, waiting: Boolean = false) =
        SttRecoveryEvent(phase, attempt, elapsed, request.audio.size, request.mimeType.substringBefore(';').trim().lowercase(),
            code = (error as? HermesHttpException)?.sttCode, status = (error as? HermesHttpException)?.status,
            failure = ((error as? HermesSttTransportException)?.cause ?: error)?.javaClass?.simpleName,
            transport = (error as? HermesSttTransportException)?.transport, waiting = waiting)

    /**
     * One transcription call, bounded by what is left of the recovery budget (real call time counts; a nested layer never
     * restarts it). Cancellation is reported and rethrown untouched: a Stop never turns into a retry.
     */
    private suspend fun transcribeOnce(request: VoiceTurnRequest, attempt: Int, end: Long, startedAt: Long): String {
        val begun = recoveryClock()
        val remaining = end - begun
        if (remaining <= 0) throw SttRecoveryExhaustedException(com.rumi.hermesvoice.core.net.SttCode.TIMEOUT, (attempt - 1).coerceAtLeast(0), timedOut = true)
        val mime = request.mimeType.substringBefore(';').trim().lowercase()
        sttEvent(request, SttRecoveryEvent(SttPhase.ATTEMPT_STARTED, attempt, 0, request.audio.size, mime, remainingMs = remaining))
        try {
            val text = withTimeout(remaining) { speech.transcribe(request.audio, request.mimeType) }
            sttEvent(request, SttRecoveryEvent(SttPhase.ATTEMPT_SUCCEEDED, attempt, recoveryClock() - begun, request.audio.size, mime))
            return text
        } catch (timeout: TimeoutCancellationException) {
            if (recoveryClock() < end - DEADLINE_SLACK_MS) throw timeout
            sttEvent(request, sttFailureEvent(request, SttPhase.ATTEMPT_FAILED, attempt, recoveryClock() - begun, timeout))
            throw SttRecoveryExhaustedException(com.rumi.hermesvoice.core.net.SttCode.TIMEOUT, attempt, timedOut = true)
        } catch (cancelled: CancellationException) {
            sttEvent(request, sttFailureEvent(request, SttPhase.CANCELLED, attempt, recoveryClock() - startedAt, cancelled))
            throw cancelled
        } catch (error: HermesException) {
            sttEvent(request, sttFailureEvent(request, SttPhase.ATTEMPT_FAILED, attempt, recoveryClock() - begun, error))
            throw error
        } catch (error: IOException) {
            sttEvent(request, sttFailureEvent(request, SttPhase.ATTEMPT_FAILED, attempt, recoveryClock() - begun, error))
            throw error
        }
    }

    /**
     * The recording is transcribed again while the speech server stays temporarily unavailable. Runs outside the delivery
     * lock, holds no microphone, speaker or wake claim of its own (the Phone releases its CPU hold while a backoff lasts), and
     * keeps only the in-memory request. The result is the transcript, or the turn's final [VoiceTurnOutcome]: a failure that is
     * not positively recoverable ends the turn at once, and so does the budget (attempts or time) running out. Only attempts
     * that never reached a transcript are repeated, so nothing is submitted twice.
     */
    private suspend fun recoverTranscript(request: VoiceTurnRequest, needs: NeedsSttRecovery): Any {
        val end = recoveryEnd(request, needs.startedAt)
        var attempt = 1
        var last: HermesException = needs.failure
        pendingTurns.update(request.turnId, PendingPhase.WAITING_STT)
        notifyStage(request, VoiceTurnStage.STT_RECOVERING)
        try {
            while (true) {
                val remaining = end - recoveryClock()
                val wait = minOf(sttPolicy.backoffAfter(attempt), remaining - SttRecoveryPolicy.MIN_ATTEMPT_MS)
                if (attempt >= sttPolicy.maxAttempts || wait < SttRecoveryPolicy.MIN_WAIT_MS) {
                    val code = lastCode(last) ?: com.rumi.hermesvoice.core.net.SttCode.UNAVAILABLE
                    sttEvent(request, SttRecoveryEvent(SttPhase.EXHAUSTED, attempt, recoveryClock() - needs.startedAt, request.audio.size,
                        request.mimeType.substringBefore(';').trim().lowercase(), code = code, status = lastStatus(last),
                        transport = (last as? HermesSttTransportException)?.transport))
                    return exhausted(SttRecoveryExhaustedException(code, attempt, timedOut = attempt < sttPolicy.maxAttempts))
                }
                sttEvent(request, SttRecoveryEvent(SttPhase.WAIT_STARTED, attempt + 1, recoveryClock() - needs.startedAt, request.audio.size,
                    request.mimeType.substringBefore(';').trim().lowercase(), code = (last as? HermesHttpException)?.sttCode, status = lastStatus(last),
                    failure = ((last as? HermesSttTransportException)?.cause)?.javaClass?.simpleName,
                    transport = (last as? HermesSttTransportException)?.transport, waitMs = wait, remainingMs = remaining))
                try {
                    delay(wait)
                } catch (cancelled: CancellationException) {
                    sttEvent(request, sttFailureEvent(request, SttPhase.CANCELLED, attempt, recoveryClock() - needs.startedAt, cancelled, waiting = true))
                    throw cancelled
                }
                attempt += 1
                try {
                    val text = transcribeOnce(request, attempt, end, needs.startedAt)
                    sttEvent(request, SttRecoveryEvent(SttPhase.RECOVERED, attempt, recoveryClock() - needs.startedAt, request.audio.size,
                        request.mimeType.substringBefore(';').trim().lowercase()))
                    pendingTurns.update(request.turnId, PendingPhase.TRANSMITTING)
                    notifyStage(request, VoiceTurnStage.TRANSCRIBING)
                    return text
                } catch (error: HermesHttpException) {
                    val code = error.sttCode
                    if (code == null || !code.retryable) throw error
                    last = error
                } catch (error: HermesSttTransportException) {
                    last = error
                } catch (error: SttRecoveryExhaustedException) {
                    sttEvent(request, SttRecoveryEvent(SttPhase.EXHAUSTED, attempt, recoveryClock() - needs.startedAt, request.audio.size,
                        request.mimeType.substringBefore(';').trim().lowercase(), code = error.code, status = lastStatus(last),
                        transport = (last as? HermesSttTransportException)?.transport))
                    return exhausted(error)
                }
            }
        } catch (auth: HermesAuthRequiredException) {
            return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, auth.message ?: "auth_required", authRequired = true).typed(auth, com.rumi.hermesvoice.core.diag.DiagStage.STT)
        } catch (error: HermesException) {
            return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, error.message ?: error.javaClass.simpleName).typed(error, com.rumi.hermesvoice.core.diag.DiagStage.STT)
        } catch (error: IOException) {
            return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, "network: ${error.javaClass.simpleName}").typed(error, com.rumi.hermesvoice.core.diag.DiagStage.STT)
        }
    }

    /** The recoverable code of the failure that preceded a wait: the server's own, or the app's conclusion for a typed transport failure. */
    private fun lastCode(error: HermesException): com.rumi.hermesvoice.core.net.SttCode? =
        (error as? HermesHttpException)?.sttCode ?: (error as? HermesSttTransportException)?.sttCode

    private fun lastStatus(error: HermesException): Int? = (error as? HermesHttpException)?.status

    private fun exhausted(error: SttRecoveryExhaustedException): VoiceTurnOutcome.NotDelivered {
        return VoiceTurnOutcome.NotDelivered(VoiceTurnStage.TRANSCRIBING, error.message.orEmpty()).typed(error, com.rumi.hermesvoice.core.diag.DiagStage.STT)
    }

    private fun notifyStage(request: VoiceTurnRequest, stage: VoiceTurnStage) {
        listener.onStage(request.turnId, stage)
        request.listener?.onStage(request.turnId, stage)
    }

    private fun notifyRouted(request: VoiceTurnRequest, route: AssembledRoute) {
        listener.onRouted(route)
        request.listener?.onRouted(route)
    }

    private fun notifyResponse(request: VoiceTurnRequest, decision: ResponseDecision) {
        listener.onResponse(request.turnId, decision)
        request.listener?.onResponse(request.turnId, decision)
    }

    /** Admits a new turn id and makes its device the playback target, atomically, so acceptance order decides the route. */
    private fun accept(request: VoiceTurnRequest): Boolean = synchronized(recentTurnIds) {
        require(request.turnId.isNotBlank()) { "turn id is required" }
        if (!recentTurnIds.add(request.turnId)) return false
        while (recentTurnIds.size > MAX_REMEMBERED_TURNS) recentTurnIds.remove(recentTurnIds.first())
        if (turnOutput != null) turnOutput.accepted(request, playbackRoute)
        else playbackRoute.accept(PlaybackTarget(request.origin, request.sink))
        true
    }

    companion object {
        private const val DEADLINE_SLACK_MS = 50L
        private const val MAX_REMEMBERED_TURNS = 128

        /** [VoiceTurnOutcome.NotAdmitted] reason: too many voice requests are pending ([MAX_PENDING_TURNS]); nothing was sent. */
        const val PENDING_LIMIT = "pending_limit"

        /** [VoiceTurnOutcome.NotDelivered] reason: too many requests are pending for this conversation ([SESSION_QUEUE_MAX]); nothing was sent. */
        const val QUEUE_FULL = "queue_full"

        /** Voice requests pending at once (all conversations); more are refused visibly. */
        const val MAX_PENDING_TURNS = 16

        /** Requests pending per conversation, the one awaiting its reply included. More are refused visibly before anything is sent; none waits for another. */
        const val SESSION_QUEUE_MAX = 8

        /** How long a delivered turn's destination is followed for later replies unless the user picked another window (1 minute to 3 days). */
        const val LATER_WINDOW_MS = 30 * 60_000L
        const val LATER_WINDOW_MIN_MS = 60_000L
        const val LATER_WINDOW_MAX_MS = 72 * 60 * 60_000L

        /**
         * How long after its arrival an attempt to speak a reply may still begin (it waits for a busy speaker or
         * microphone); the wake window's close (at most [LATER_WINDOW_CLOSE_MS]) comes after that. Synthesis
         * and playback have no total limit (see [speakDeferred]).
         */
        const val LATER_DEFER_MAX_MS = 10 * 60_000L

        /** The short acknowledgement's synthesis; it precedes delivery, so it must not hang the turn. */
        const val ACK_SYNTHESIS_MAX_MS = 2 * 60_000L

        /**
         * Later replies that arrived and wait per follow (besides the one its speaker prepares or plays), and over all
         * follows (counting those being prepared or played); more are reported as not played at once.
         */
        const val LATER_QUEUE_MAX = 4

        /** Replies that ended without audio and can still be replayed on request (memory only, newest kept). */
        const val UNPLAYED_MAX = 8
        const val REPLAY_SEQUENCE_BASE = 100
        const val REPLAY_SEQUENCE_SPAN = 5_000
        const val LATER_PENDING_MAX = 8
        private const val LATER_POLL_MS = 250L
        private const val OWN_POLL_MS = 100L
        private const val ACK_POLL_MS = 50L
        private const val LATER_BUSY_RETRY_MS = 1_000L
        private const val LATER_BUSY_RETRY_MAX_MS = 8_000L
        private const val LATER_WINDOW_CLOSE_MS = 3_000L
    }
}
