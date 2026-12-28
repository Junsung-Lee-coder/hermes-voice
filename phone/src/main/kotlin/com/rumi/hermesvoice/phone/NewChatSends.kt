package com.rumi.hermesvoice.phone

import android.util.Log
import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.HermesAuthRequiredException
import com.rumi.hermesvoice.core.HermesException
import com.rumi.hermesvoice.core.HermesPromptUncertainException
import com.rumi.hermesvoice.core.SendDelivery
import com.rumi.hermesvoice.core.chat.DispatchedSend
import com.rumi.hermesvoice.core.chat.PendingSend
import com.rumi.hermesvoice.core.diag.DiagClassify
import com.rumi.hermesvoice.core.diag.DiagLabels
import com.rumi.hermesvoice.core.sessions.OwnedSession
import com.rumi.hermesvoice.core.sessions.RecipientCreateException
import com.rumi.hermesvoice.core.voice.RoutingDecision
import com.rumi.hermesvoice.core.voice.TypedRouteOutcome
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Phone's New chat: the existing chat surface with empty content and no destination yet. [key] is this screen's local key and is never
 * a session id; [generation] is the screen selection it was opened in (any later selection or navigation ends it).
 */
data class NewChat(val key: String, val generation: Long, val turns: List<NewChatTurn> = emptyList())

enum class NewChatPhase {
    /** Being given to the routing session. */
    ROUTING,
    /** The routing session accepted the typed words; its decision is awaited. */
    ACCEPTED,
    /** The router asked back ([NewChatTurn.reply]); nothing was created or sent. */
    CLARIFY,
    /** The router found no work in it; nothing was created or sent. */
    NO_WORK,
    /** The router chose a conversation; the request goes there (the chat is bound to it while still on screen). */
    ROUTED,
    /** Definitively not given to Hermes: the user may send it again (Retry). */
    NOT_SENT,
    /** Known not to have been carried out (an unusable or missing decision, a refused create, a changed sign-in); never resent. */
    REFUSED,
    /** May have been received or created: shown as such and never resent or created again. */
    UNRESOLVED,
}

/** One typed request of a New chat; [reply] is the router's question, or what became of the request. */
data class NewChatTurn(val id: Long, val text: String, val phase: NewChatPhase, val reply: String? = null) {
    /** Hermes did not, or may not, have the words: said and kept also when it ended because its sign-in expired. */
    val unanswered: Boolean get() = phase == NewChatPhase.NOT_SENT || phase == NewChatPhase.UNRESOLVED
}

/**
 * A New chat's typed requests, owned by the application like [TextSends] (a screen only observes them). Each request goes to the existing
 * routing session ([com.rumi.hermesvoice.core.HermesVoiceCore.routeTyped]); its decision is carried out by the app's existing validated
 * executors: a route opens that conversation, a create goes through the journalled create/created_source/registry path
 * ([com.rumi.hermesvoice.core.sessions.AppSessionRepository.createForTurn]), and the router's request is then sent through [TextSends] (its
 * typed-last custody and destination acceptance). Typed input never goes through the voice orchestrator: no acknowledgement or answer is
 * spoken for it and it is never a voice acceptance. The router's own acceptance of the typed words is a typed acceptance (typed-last); a
 * question or "no work" is shown, never turned into a failure. Nothing is ever resent or created again by this class.
 *
 * An outcome that arrives after its New chat is no longer on screen (the user went back, opened another conversation, or a later New chat
 * replaced it) is not lost: it is said on the screen's existing line beside Talk, and a definitively unsent request (its submit never
 * reached Hermes) keeps its body for an explicit Retry or Dismiss in the next New chat the user opens. Nothing is moved, reopened, resent or
 * created for it, and an outcome of another sign-in is never shown.
 *
 * R124 (R121 F01/F03/F06): every request of a New chat with its phase and the router's words ([MessageArchive.KeptTurn]) and every outcome
 * line ([MessageArchive.KeptLine], marked once said) stay on this phone's private disk under the stable account until the user's own delete:
 * the same account signed in again (or a new process) gets its unsent requests and unsaid lines back, another account never does. Lines are
 * said oldest first, a bounded few at a time, none lost behind newer ones. A request typed before the user's delete stores nothing of its
 * words after it. Store writes run on the [StoreWriter]; a refused one is said ([PhoneApp.storageFailed]). Nothing is ever sent again on its
 * own.
 */
class NewChatSends(private val scope: CoroutineScope, private val app: PhoneApp) {
    interface Screen {
        /** True when the screen still shows the New chat [key] and now shows [turn] there; false leaves it to the application. */
        fun changed(key: String, turn: NewChatTurn, origin: PhoneApp.AsyncActionOrigin): Boolean
        /** The router's destination for [key]: true when the screen still shows that New chat and now shows [session] with [pending]. */
        fun bind(key: String, session: OwnedSession, pending: PendingSend, origin: PhoneApp.AsyncActionOrigin): Boolean
        /** An outcome whose New chat is no longer on screen, said on the existing line beside Talk ([line] names what became of it). */
        fun departed(line: String, origin: PhoneApp.AsyncActionOrigin)
    }

    @Volatile private var screen: Screen? = null
    private val lock = Any()
    /** Where a kept request or line belongs: this process's sign-in ([origin]) and, for every one, its stable account and sign-in generation. */
    private class Owner(val origin: PhoneApp.AsyncActionOrigin?, val stable: String?, val generation: String?)
    /** One outcome line no screen has said yet, with its kept record ([seq], once written). C136 (audit129 A04): [text] is null for a line
     *  an earlier process kept until a screen is about to say it (its words are read from disk then, not at start). */
    private class Line(@Volatile var text: String?, val owner: Owner, @Volatile var seq: Long?)
    /** A definitively unsent request whose New chat ended, with its owner. C136 (A04): [turn] is null for one an earlier process kept until
     *  a New chat is about to offer it (its words are read from disk then). */
    private class Retained(val id: Long, val owner: Owner, @Volatile var turn: NewChatTurn?)
    /** Definitively unsent requests whose New chat ended, with their owner: offered again (Retry/Dismiss) only in a later New chat. */
    private val retained = ArrayList<Retained>()
    /** Every departed outcome that reached no screen at all (none replaces another), oldest first. */
    private val unsaid = ArrayList<Line>()
    /** The requests kept on disk, by id, with their owner (a later phase updates the same record). */
    private val kept = HashMap<Long, Owner>()
    /** R124 (R121 F06): the delete epoch ([PhoneApp.deleteEpoch]) each request of this process started under. */
    private val startedUnder = HashMap<Long, Long>()

    init {
        // What this app kept (an earlier process too), with its account and sign-in generation (never shown to another account).
        // C136 (audit129 A04): only the small indexes of the still offered requests and the unsaid lines are read here (ids and owners);
        // the words of the few a New chat offers first are read now, the others only when they are offered or said.
        val perAccount = HashMap<String, Int>()
        runCatching { app.messageArchive.pendingTurns() }.getOrDefault(emptyList()).forEach { ref ->
            val owner = Owner(null, ref.stable, ref.generation)
            kept[ref.id] = owner
            val seen = (perAccount[ref.stable] ?: 0) + 1
            perAccount[ref.stable] = seen
            val early = seen <= MAX_OFFERED
            retained += Retained(ref.id, owner, if (early) offeredTurn(ref.id) else null)
        }
        runCatching { app.messageArchive.unsaidLines() }.getOrDefault(emptyList()).forEach { ref ->
            unsaid += Line(null, Owner(null, ref.stable, ref.generation), ref.id)
        }
    }

    /** C136 (A04): the kept request [id] as it can be offered again, read from disk; null when it is not (any more) an unsent, undismissed one. */
    private fun offeredTurn(id: Long): NewChatTurn? = runCatching { app.messageArchive.keptTurn(id) }.getOrNull()
        ?.takeIf { it.phase == NewChatPhase.NOT_SENT.name && !it.dismissed }?.let { NewChatTurn(it.id, it.text, NewChatPhase.NOT_SENT, it.reply) }

    /** This process's sign-in that kept it, or the same stable account signed in now ([account]; in this process or a new one). */
    private fun Owner.isCurrent(current: (PhoneApp.AsyncActionOrigin) -> Boolean, account: String?): Boolean =
        origin?.let(current) == true || (stable != null && stable == account)

    /** The stable account signed in now, read once per call (never while signed out). */
    private fun account(): String? = runCatching { app.sessionListScope()?.takeIf { app.bodyScope() != null } }.getOrNull()

    private fun deletedSince(id: Long): Boolean = synchronized(lock) { startedUnder[id] }?.let { it != app.deleteEpoch.get() } == true

    fun attach(screen: Screen) { this.screen = screen }
    fun detach(screen: Screen) { if (this.screen === screen) this.screen = null }

    /** The oldest departed outcomes no screen has said yet that belong to the [current] account (a bounded few; the rest follow at the next
     *  call): said now, and marked said on disk (kept until the user's delete). */
    fun takeUnsaid(current: (PhoneApp.AsyncActionOrigin) -> Boolean): String? {
        val account = account()
        val taken = synchronized(lock) {
            val mine = unsaid.filter { it.owner.isCurrent(current, account) }.take(MAX_SAID)
            unsaid.removeAll { line -> mine.any { it === line } }
            mine
        }
        if (taken.isEmpty()) return null
        // C136 (A04): the words of a line an earlier process kept are read only now, a bounded few.
        for (line in taken) if (line.text == null) line.text = line.seq?.let { seq -> runCatching { app.messageArchive.keptLine(seq) }.getOrNull()?.line }
        app.storeWriter.run {
            val seqs = taken.mapNotNull { it.seq }
            if (!app.messageArchive.markSaid(seqs)) app.storageFailed()
        }
        val said = taken.mapNotNull { it.text }.distinct()
        return if (said.isEmpty()) null else joinSaid(said)
    }

    /** Keeps the definitively unsent requests of a New chat that is ending (only NOT_SENT ones: anything else may have had an effect). */
    fun retain(turns: List<NewChatTurn>, origin: PhoneApp.AsyncActionOrigin) {
        val owner = Owner(origin, origin.scope, origin.namespace)
        val added = synchronized(lock) {
            turns.filter { turn -> turn.phase == NewChatPhase.NOT_SENT && retained.none { it.id == turn.id } && startedUnder[turn.id].let { it == null || it == app.deleteEpoch.get() } }
                .onEach { turn -> retained += Retained(turn.id, owner, turn) }
        }
        for (turn in added) keepTurn(turn, owner)
    }

    /** The kept unsent requests of the [current] account, oldest first and at most [MAX_OFFERED], handed to the New chat being opened (the
     *  rest wait for a later one, see [waiting]); those of another account stay kept for it. Their records stay on disk until the user's
     *  Retry, Dismiss or delete. */
    fun takeRetained(current: (PhoneApp.AsyncActionOrigin) -> Boolean): List<NewChatTurn> {
        val account = account()
        val chosen = synchronized(lock) { taken(current, account) }
        // C136 (A04): the words of an offered request an earlier process kept are read now (at most [MAX_OFFERED] records); one that is
        // no longer an unsent, undismissed request on disk is not offered.
        return chosen.mapNotNull { r -> r.turn ?: offeredTurn(r.id)?.also { r.turn = it } }
    }

    private fun taken(current: (PhoneApp.AsyncActionOrigin) -> Boolean, account: String?): List<Retained> {
        val (mine, others) = retained.partition { it.owner.isCurrent(current, account) }
        val ordered = mine.sortedBy { it.id }
        retained.clear()
        retained.addAll(others)
        retained.addAll(ordered.drop(MAX_OFFERED))
        return ordered.take(MAX_OFFERED)
    }

    /** How many kept unsent requests of the [current] account wait for a later New chat. */
    fun waiting(current: (PhoneApp.AsyncActionOrigin) -> Boolean): Int {
        val account = account()
        return synchronized(lock) { retained.count { it.owner.isCurrent(current, account) } }
    }

    /** R102/C136 (audit129 A02): the user dismissed a kept request's offer: it is not offered or sent again, and its words stay on this
     *  phone's disk, marked dismissed, until the user's own "Delete chat messages". */
    fun dismissed(id: Long) {
        val known = synchronized(lock) { retained.removeAll { it.id == id }; kept.remove(id) != null }
        val epoch = app.deleteEpoch.get()
        if (known) app.storeWriter.run {
            if (app.deleteEpoch.get() == epoch && !app.messageArchive.dismissTurn(id)) app.storageFailed()
        }
    }

    /** R102/R124: the user deleted this phone's stored chat messages (the disk is cleared): kept requests and unsaid lines leave memory too,
     *  and nothing of a request typed before it is written after it. */
    fun forgetKept() = synchronized(lock) { retained.clear(); unsaid.clear(); kept.clear() }

    /** R124: [turn] as it is now, kept for its owner's account (not for a request typed before a delete, nor without an account). */
    private fun keepTurn(turn: NewChatTurn, owner: Owner) {
        val stable = owner.stable ?: return
        if (deletedSince(turn.id)) return
        val epoch = app.deleteEpoch.get()
        synchronized(lock) { kept[turn.id] = owner }
        app.storeWriter.run {
            if (app.deleteEpoch.get() != epoch) return@run
            if (!app.messageArchive.keepTurn(MessageArchive.KeptTurn(turn.id, stable, owner.generation, turn.text, turn.reply, turn.phase.name))) app.storageFailed()
        }
    }

    private fun keepUnsaid(id: Long, line: String, origin: PhoneApp.AsyncActionOrigin) {
        if (deletedSince(id)) return
        val owner = Owner(origin, origin.scope, origin.namespace)
        val entry = Line(line, owner, null)
        synchronized(lock) { unsaid += entry }
        val stable = origin.scope ?: return
        val epoch = app.deleteEpoch.get()
        app.storeWriter.run {
            if (app.deleteEpoch.get() != epoch) return@run
            val seq = app.messageArchive.keepLine(stable, origin.namespace, line)
            if (seq == null) app.storageFailed() else entry.seq = seq
        }
    }

    /** [earlier]: this New chat's own earlier exchange (role to text) that the router asked about or answered. */
    fun start(origin: PhoneApp.AsyncActionOrigin, key: String, id: Long, text: String, earlier: List<Pair<String, String>>) {
        synchronized(lock) { startedUnder[id] = app.deleteEpoch.get() }
        // R124 (R121 F01): the request shown on the New chat is kept at once, with its words.
        keepTurn(NewChatTurn(id, text, NewChatPhase.ROUTING), Owner(origin, origin.scope, origin.namespace))
        scope.launch { run(origin, key, id, text, earlier) }
    }

    private fun publish(origin: PhoneApp.AsyncActionOrigin, key: String, turn: NewChatTurn) {
        Log.i(TAG, "new chat request=#${turn.id} phase=${turn.phase}")
        app.mainScope.launch {
            // An outcome of another sign-in is neither shown nor kept.
            if (!app.asyncActionCurrent(origin, authLost = turn.unanswered)) return@launch
            val shown = screen
            val deleted = deletedSince(turn.id)
            // R124: every phase is kept with the request (the router's words too), until the user's delete.
            if (!deleted) keepTurn(turn, Owner(origin, origin.scope, origin.namespace))
            if (shown?.changed(key, turn, origin) == true || turn.phase !in TERMINAL) return@launch
            // R124 (R121 F06): a request typed before the user's delete: nothing of it is kept or said after it.
            if (deleted) return@launch
            if (turn.phase == NewChatPhase.NOT_SENT) retain(listOf(turn), origin)
            Log.i(TAG, "new chat request=#${turn.id} outcome after its New chat ended phase=${turn.phase}")
            val line = departedLine(turn)
            if (shown != null) shown.departed(line, origin) else keepUnsaid(turn.id, line, origin)
        }
    }

    private fun inputModeChanged() { app.mainScope.launch { app.live.inputModeChanged() } }

    private suspend fun run(origin: PhoneApp.AsyncActionOrigin, key: String, id: Long, text: String, earlier: List<Pair<String, String>>) {
        val ns = origin.namespace
        fun turn(phase: NewChatPhase, reply: String? = null) = NewChatTurn(id, text, phase, reply)
        // Before the submit: an independent feed can beat the acceptance callback (as for any typed send).
        val input = app.replyInput.beginTyped(ns)
        inputModeChanged()
        var accepted = false
        val outcome = try {
            val durable = withContext(Dispatchers.IO) { app.replyInput.persistBeforeTyped(ns, input) }
            if (!durable) {
                finished(ns, input, SendDelivery.NOT_SENT)
                publish(origin, key, turn(NewChatPhase.NOT_SENT, if (app.signInExpired(origin)) SIGN_IN_AGAIN else "input-mode custody could not be saved"))
                return
            }
            origin.wiring.core.routeTyped("typed-" + java.util.UUID.randomUUID(), text, earlier, onAccepted = {
                accepted = true
                try {
                    app.replyInput.acceptedTyped(ns, input, com.rumi.hermesvoice.core.voice.OutputOwner(com.rumi.hermesvoice.core.VoiceOrigin.PHONE))
                } finally {
                    publish(origin, key, turn(NewChatPhase.ACCEPTED))
                    inputModeChanged()
                }
            })
        } catch (cancelled: CancellationException) {
            if (!accepted) finished(ns, input, SendDelivery.POSSIBLY_SENT)
            throw cancelled
        } catch (error: Exception) {
            if (accepted) {
                // Never a false "not sent" once the routing session had the words: nothing is created or sent, and it is not offered again.
                Log.w(TAG, "new chat request=#$id routing failed after acceptance type=${error.javaClass.simpleName}")
                publish(origin, key, turn(NewChatPhase.REFUSED, NO_DECISION))
                return
            }
            // Before the routing session's acceptance, classified as a text send is: only a prompt that may have been written is uncertain.
            val uncertain = error is HermesPromptUncertainException || (error !is HermesException && error !is IOException && error !is IllegalArgumentException)
            finished(ns, input, if (uncertain) SendDelivery.POSSIBLY_SENT else SendDelivery.NOT_SENT)
            Log.w(TAG, "new chat request=#$id routing not accepted type=${error.javaClass.simpleName} uncertain=$uncertain")
            publish(origin, key, if (uncertain) turn(NewChatPhase.UNRESOLVED, MAY_HAVE_RECEIVED)
                else turn(NewChatPhase.NOT_SENT, if (error is HermesAuthRequiredException || app.signInExpired(origin)) SIGN_IN_AGAIN else DiagLabels.cause(DiagClassify.of(error).cause)))
            return
        }
        finished(ns, input, SendDelivery.ACCEPTED)
        when (outcome) {
            is TypedRouteOutcome.Unanswered -> {
                Log.w(TAG, "new chat request=#$id routing unanswered reason=${outcome.reason}")
                publish(origin, key, turn(NewChatPhase.REFUSED, NO_DECISION))
            }
            is TypedRouteOutcome.Refused -> {
                Log.w(TAG, "new chat request=#$id routing refused reason=${outcome.reason}")
                publish(origin, key, turn(NewChatPhase.REFUSED, UNUSABLE_DECISION))
            }
            is TypedRouteOutcome.Decided -> when (val decision = outcome.decision) {
                is RoutingDecision.Clarify -> publish(origin, key, turn(NewChatPhase.CLARIFY, decision.question))
                RoutingDecision.NoWork -> publish(origin, key, turn(NewChatPhase.NO_WORK, NO_WORK))
                is RoutingDecision.Route -> {
                    val owned = origin.wiring.core.sessions.activeConversation(decision.destination.storedSessionId)
                    if (owned == null) publish(origin, key, turn(NewChatPhase.REFUSED, DESTINATION_GONE))
                    else deliver(origin, key, id, text, owned, decision.request)
                }
                is RoutingDecision.Create -> create(origin, key, id, text, decision)
            }
        }
    }

    private fun finished(ns: String?, input: String?, delivery: SendDelivery) {
        app.replyInput.finishedTyped(ns, input, if (delivery == SendDelivery.ACCEPTED) ChatSendResult.Accepted("routing")
            else ChatSendResult.Failed("new chat routing", delivery = delivery))
        inputModeChanged()
    }

    private suspend fun create(origin: PhoneApp.AsyncActionOrigin, key: String, id: Long, text: String, decision: RoutingDecision.Create) {
        fun turn(phase: NewChatPhase, reply: String) = NewChatTurn(id, text, phase, reply)
        if (!app.asyncActionCurrent(origin)) { publish(origin, key, turn(NewChatPhase.REFUSED, SIGN_IN_CHANGED)); return }
        val sessions = origin.wiring.core.sessions
        // One journal entry per request: the router's decision is executed at most once and never re-asked.
        val turnId = "typed-new-chat-$key-$id"
        val owned = try {
            sessions.createForTurn(turnId, decision.intent, decision.request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RecipientCreateException) {
            Log.w(TAG, "new chat request=#$id create failed reason=${error.reason}")
            val maybe = error.reason in setOf("create_ambiguous", "create_unverified", "create_unavailable")
            publish(origin, key, if (maybe) turn(NewChatPhase.UNRESOLVED, MAY_HAVE_CREATED) else turn(NewChatPhase.REFUSED, CREATE_REFUSED))
            return
        } catch (error: HermesAuthRequiredException) {
            publish(origin, key, turn(NewChatPhase.REFUSED, SIGN_IN_CHANGED)); return
        } catch (error: Exception) {
            Log.w(TAG, "new chat request=#$id create interrupted type=${error.javaClass.simpleName}")
            publish(origin, key, turn(NewChatPhase.UNRESOLVED, MAY_HAVE_CREATED)); return
        }
        app.conversationsCreated.value += 1
        val first = try { sessions.markTurnSubmitted(turnId) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
        when (first) {
            true -> deliver(origin, key, id, text, owned, decision.request)
            false -> publish(origin, key, turn(NewChatPhase.UNRESOLVED, ALREADY_SENT))
            null -> publish(origin, key, turn(NewChatPhase.REFUSED, CREATED_NOT_SENT))
        }
    }

    private suspend fun deliver(origin: PhoneApp.AsyncActionOrigin, key: String, id: Long, text: String, owned: OwnedSession, request: String) {
        if (!app.asyncActionCurrent(origin)) { publish(origin, key, NewChatTurn(id, text, NewChatPhase.REFUSED, SIGN_IN_CHANGED)); return }
        val pending = PendingSend(DispatchedSend(id, owned.storedSessionId, request, emptyList()), 0L)
        publish(origin, key, NewChatTurn(id, text, NewChatPhase.ROUTED))
        withContext(Dispatchers.Main) {
            // Bound only while the screen is still this New chat in the same sign-in; the request is delivered either way, exactly once.
            val bound = runCatching { screen?.bind(key, owned, pending, origin) == true }.getOrDefault(false)
            Log.i(TAG, "new chat request=#$id destination bound=$bound")
            app.textSends.start(origin.wiring.core.chat, pending, origin)
        }
    }

    companion object {
        private const val TAG = "HermesVoice"
        /** How many kept unsent requests one New chat offers at once (the oldest first; the others wait, none is dropped). */
        private const val MAX_OFFERED = 8
        private const val MAX_SAID = 4
        /** The outcomes a request ends with (ROUTED goes on to its conversation, whose own send custody then applies). */
        private val TERMINAL = setOf(NewChatPhase.NOT_SENT, NewChatPhase.CLARIFY, NewChatPhase.NO_WORK, NewChatPhase.REFUSED, NewChatPhase.UNRESOLVED)
        /** What the line beside Talk says of an outcome whose New chat is no longer on screen. */
        fun departedLine(turn: NewChatTurn): String = when (turn.phase) {
            NewChatPhase.NOT_SENT -> "New chat: your message wasn't sent (${turn.reply.orEmpty()}). It's kept for your next New chat (+), where you can retry or dismiss it."
            NewChatPhase.CLARIFY -> "New chat: Hermes asked: ${turn.reply.orEmpty()}"
            else -> "New chat: ${turn.reply.orEmpty()}"
        }
        /** R99: outcome lines said together on the one line beside Talk (none hides another; the newest few, in order). */
        fun joinSaid(lines: List<String>): String = lines.takeLast(MAX_SAID).joinToString("\n")
        /** [line] added to what the line beside Talk already says of earlier New chat outcomes (anything else is replaced, as before). */
        fun withSaid(previous: String?, line: String): String {
            val earlier = previous?.lines()?.takeIf { it.isNotEmpty() && it.all { said -> said.startsWith("New chat:") } }.orEmpty()
            return joinSaid((earlier - line) + line)
        }
        /** What a New chat says when more unsent requests are kept than it offers. */
        fun waitingLine(count: Int): String = "$count more unsent request${if (count == 1) "" else "s"} kept for a later New chat."
        const val SIGN_IN_AGAIN = "sign in to Hermes again"
        const val MAY_HAVE_RECEIVED = "Hermes may have received this message. Check before sending it again; it won't be sent again automatically."
        const val NO_DECISION = "Hermes received this message, but its choice of conversation didn't arrive. Nothing was created or sent, and it won't be sent again."
        const val UNUSABLE_DECISION = "Hermes received this message but couldn't choose a conversation for it. Nothing was created or sent."
        const val NO_WORK = "Hermes found nothing in this message to send to a conversation."
        const val DESTINATION_GONE = "The conversation Hermes chose is no longer available. Nothing was sent."
        const val SIGN_IN_CHANGED = "The sign-in changed, so nothing was created or sent."
        const val CREATE_REFUSED = "Hermes chose a new conversation, but it couldn't be created. Nothing was sent."
        const val MAY_HAVE_CREATED = "A new conversation may have been created for this message. Check the list before sending it again; it won't be created again."
        const val ALREADY_SENT = "This request was already sent to its new conversation."
        const val CREATED_NOT_SENT = "The new conversation was created, but this request couldn't be sent. Open it from the list to continue."
        const val ATTACHMENTS_FIRST = "A new chat's first message must be text, so Hermes can choose its conversation. Send text first; your attachments stay here and can be sent once the conversation is open."
    }
}
