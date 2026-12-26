package com.rumi.hermesvoice.core.live

import com.rumi.hermesvoice.core.net.SilentControl
import com.rumi.hermesvoice.core.voice.TextSanitizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Provider metadata is NOT a task or a destination, and this app reads no meaning from the words: the routing agent does. [context] keeps the recent exchange for the destination's voice_context. */
data class LiveRequest(val delegationId: String, val context: String)

object LiveWakeSeed {
    private const val PREFIX = "app-wake:"
    const val TRIGGER = "확인해 볼게요."
    fun owns(id: String?): Boolean = id?.startsWith(PREFIX) == true
    fun id(callId: String): String = PREFIX + callId

    // The provider can normalize spacing and punctuation when transcribing startup text.
    internal fun comparable(text: String): String = buildString {
        text.lowercase().codePoints().filter { Character.isLetterOrDigit(it) }.forEachOrdered { appendCodePoint(it) }
    }
}

data class LiveTextMessage(val role: String, val text: String)
data class SelectedLiveTurn(val text: String, val context: String)
data class LiveBinding(val callId: String, val delegationId: String, val sessionId: String, val text: String, val context: String)
/** One speaker's words as the provider gave them, for the routing agent as data. [phase] is only where they fall on the timeline: [LiveDialogue.EARLIER], [LiveDialogue.CURRENT] or [LiveDialogue.AFTER_NOTICE]. */
data class LiveRoutingLine(val role: String, val text: String, val phase: String)
/** The bounded call as the routing agent gets it. [userWords]: the user said something since the last handed work. [mark]: for [LiveDialogue.arrivedSince]. */
data class LiveRoutingView(val lines: List<LiveRoutingLine>, val userWords: Boolean, val mark: Long)
/** Work this call already handed to a destination, for the routing agent as data. [state] is the app's own record, never a model's. */
data class LiveProcessedWork(val destination: String, val request: String, val state: String)
sealed class LiveEvent {
    /** [text] is the current dialogue transcript so far. [fragment] is this event's own caption. */
    data class Transcript(val input: Boolean, val text: String) : LiveEvent() {
        var fragment: LiveTranscriptFragment? = null
            internal set
        /** Caption data outside the current dialogue, idle and authority state. */
        var displayOnly = false
            internal set
        /** Only documented PUBLIC timestamps share the append ACK's timeline. */
        var sessionStartMs: Long? = null
            internal set
        var sessionEndMs: Long? = null
            internal set
        /** An accepted FRAMELESS final that replaces its provisional caption. */
        var captionCorrection: String? = null
            internal set
        /** The provisional run replaced by that correction. */
        var captionBeforeCorrection: String? = null
            internal set
        /** Local caption run identity, only for assembled FRAMELESS captions. */
        var captionRun: Long? = null
            internal set
    }
    data class Confirmation(val request: LiveRequest) : LiveEvent()
    data class Started(val providerId: String) : LiveEvent()
    object Closed : LiveEvent()
    object Failure : LiveEvent()
    object AppendRejected : LiveEvent()
}

/**
 * Bounded, call-scoped transcript and one-at-a-time delegation custody. The provider's notice carries no task text, so this class decides nothing about what the words mean: it keeps them in
 * timeline order and hands them to the routing agent ([routingView]), which writes the request and chooses the conversation or asks. It owns only identity and order: each notice once, the newest replacing an unanswered one,
 * a notice waiting for its first words with a bounded exit, and one confirmation.
 */
class LiveDialogue(private val callId: String, private val scope: String, private var initialUserText: String? = null) {
    init { require(initialUserText == null || initialUserText!!.length <= 6000) }
    private data class Segment(val input: Boolean, val text: String, val start: Long, val end: Long, val order: Long, val run: Long? = null)
    private val segments = ArrayList<Segment>()
    private val voice = ArrayList<Segment>()
    private var voiceOrder = 0L
    private val transcript = LiveTranscriptNormalizer(assembleFrameless = true)
    private val startedNanos = System.nanoTime()
    private var transcriptOrder = 0L
    // The router retains the initial request as same-call context after handing off that request.
    private val routingWake = initialUserText
    private var dispatchedWake: String? = null
    /** Partial text context only: not finalized turns, playback evidence, or input to any authority-bearing reducer. */
    @Synchronized fun textContext(): List<LiveTextMessage> {
        if (closed) return emptyList()
        return runs(segments)
    }

    /** Recent speech for a future Live startup. This snapshot is never used by the current call's routing reducer. */
    @Synchronized fun voiceContext(): List<LiveTextMessage> =
        runs(voice)

    private fun runs(speech: List<Segment>): List<LiveTextMessage> {
        val runs = ArrayList<LiveTextMessage>()
        var previousRun: Long? = null
        for (s in speech) {
            val role = if (s.input) "user" else "assistant"
            if (runs.lastOrNull()?.role == role && previousRun == s.run) runs[runs.lastIndex] = LiveTextMessage(role, runs.last().text + s.text)
            else runs += LiveTextMessage(role, s.text)
            previousRun = s.run
        }
        return runs.filter { it.text.isNotBlank() }
    }

    private fun rememberVoice(caption: LiveTranscriptNormalizer.Fragment) {
        val run = caption.voiceRun
        val index = if (run == null) -1 else voice.indexOfFirst { it.run == run }
        val text = caption.voiceText ?: caption.text
        if (index >= 0) voice[index] = voice[index].copy(text = text, start = caption.voiceStartMs)
        else {
            if (run != null && caption.text.isEmpty()) return
            voice += Segment(caption.input, text, caption.voiceStartMs, caption.endMs, voiceOrder++, run)
        }
        voice.sortWith(compareBy<Segment> { it.start }.thenBy { it.end }.thenBy { it.order })
        while (voice.size > 256 || voice.sumOf { it.text.length } > 12000) voice.removeAt(0)
    }
    private val seen = HashSet<String>()
    /** A notice with no transcript since the last handed work yet: kept, as it may precede complete transcription. */
    private data class WaitingNotice(val id: String, val offset: Long?)
    private var waiting: WaitingNotice? = null
    /** Every notice's place on the timeline. */
    private val noticeOffsets = ArrayList<Long>()
    /** The pending notice has had its answer through [answered]. */
    private var pendingAnswered = false
    /** Notices a newer one replaced before the app answered them; the caller tells each once. */
    private val replaced = ArrayList<String>()
    private var pending: LiveRequest? = null
    private var closed = false
    private var consumedThrough = -1L
    var dialect = LiveDialect.PUBLIC
    private var pendingText: String? = null
    private var pendingOffset = -1L
    private var discardedUserThrough = -1L

    /** Admit the recognized wake text through the same pending-notice custody. */
    @Synchronized fun takeWakeConfirmation(): LiveEvent.Confirmation? {
        if (closed || dialect != LiveDialect.FRAMELESS || dispatchedWake != null) return null
        val text = initialUserText?.takeIf { it.isNotBlank() } ?: return null
        dispatchedWake = LiveWakeSeed.comparable(text).ifEmpty { text.trim() }
        initialUserText = null
        val offset = segments.maxOfOrNull { it.end } ?: 0L
        noticeOffsets += offset
        return notice(LiveWakeSeed.id(callId), offset, exit = true, requestText = text)
    }

    private fun repeatsWake(text: String) = dispatchedWake?.let {
        it == LiveWakeSeed.comparable(text).ifEmpty { text.trim() }
    } == true
    @Synchronized fun receive(raw: String): LiveEvent? = receiveAll(raw).firstOrNull()

    /** True for an accepted FRAMELESS assistant final, including a final
     * that repeats its entire provisional caption and emits no new delta. */
    var completedAssistantCaption = false
        private set
    var completedAssistantTurnId: String? = null
        private set

    @Synchronized fun receiveAll(raw: String): List<LiveEvent> {
        completedAssistantCaption = false
        completedAssistantTurnId = null
        if (closed || raw.length > 65536) return emptyList()
        val j = try { JSONObject(raw) } catch (_: Exception) { return emptyList() }
        val type = j.optString("type")
        if (LiveTranscriptNormalizer.isTranscriptType(type)) {
            val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L
            val events = transcript.acceptAll(j, elapsedMs).map { receiveTranscript(it, type) }
            completedAssistantCaption = dialect == LiveDialect.FRAMELESS && transcript.completedAssistantCaption &&
                events.none { !it.input && it.displayOnly }
            if (completedAssistantCaption) completedAssistantTurnId = transcript.completedAssistantTurnId
            return events
        }
        return listOfNotNull(receiveControl(j, type))
    }

    private fun receiveControl(j: JSONObject, type: String): LiveEvent? {
        return when (type) {
            "session.started" -> LiveEvent.Started(j.optJSONObject("session")?.optString("id").orEmpty())
            "session.closed" -> { closed = true; pending = null; LiveEvent.Closed }
            "error" -> if (dialect == LiveDialect.FRAMELESS &&
                j.optJSONObject("error")?.opt("type") == "invalid_request_error") LiveEvent.AppendRejected else LiveEvent.Failure
            "turn.created" -> {
                if (dialect == LiveDialect.FRAMELESS) LiveWire.assistantTurnId(j)?.let(transcript::assistantTurnCreated)
                null
            }
            "delegation.created" -> if (dialect == LiveDialect.FRAMELESS) framelessNotice(j) else null
            "session.delegation.created" -> {
                val delegation = j.optJSONObject("delegation") ?: return null
                if (delegation.optString("type") != "delegation" || delegation.optString("target") != "client") return null
                val id = delegation.optString("id").takeIf { it.isNotBlank() && it.length <= 200 } ?: return null
                if ((dialect == LiveDialect.FRAMELESS && LiveWakeSeed.owns(id)) || id in seen || seen.size >= 128) return null
                seen += id
                val offset = (j.opt("offset_ms") as? Number)?.toLong() ?: return null
                bindOrWait(id, offset)
            }
            else -> null // append ACKs never imply read, heard, played or work success.
        }
    }

    private fun framelessNotice(event: JSONObject): LiveEvent.Confirmation? {
        val item = event.optJSONObject("item") ?: return null
        if (item.opt("type") != "delegation" || item.opt("target") != "client") return null
        val id = (item.opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 200 } ?: return null
        if (LiveWakeSeed.owns(id) || id in seen || seen.size >= 128) return null
        val content = item.optJSONArray("content") ?: JSONArray()
        val parts = (0 until content.length()).mapNotNull { index ->
            content.optJSONObject(index)?.takeIf { it.opt("type") == "input_text" }?.opt("text") as? String
        }
        val raw = parts.joinToString(" ")
        if (raw.length > MAX_ROUTING_CHARS || !Charsets.UTF_8.newEncoder().canEncode(raw)) return null
        val text = TextSanitizer.clean(raw).takeIf { it.isNotBlank() }
        seen += id
        if (text != null && repeatsWake(text)) return null
        return bindOrWait(id, offset = null, requestText = text)
    }

    // FRAMELESS has no fixed offset. If the notice beats its words, include the caption that releases it.
    private fun captionEnd() = segments.maxOfOrNull { it.end } ?: 0L

    private fun bindOrWait(id: String, offset: Long?, requestText: String? = null): LiveEvent.Confirmation? {
        waiting?.let { replaced += it.id }
        val through = offset ?: captionEnd()
        noticeOffsets += through
        return notice(id, through, exit = requestText != null, requestText = requestText)
            ?: run { waiting = WaitingNotice(id, offset); null }
    }

    private fun receiveTranscript(caption: LiveTranscriptNormalizer.Fragment, type: String): LiveEvent.Transcript {
        val input = caption.input
        val text = caption.text
        val fragment = LiveTranscriptFragment(input, text, caption.startMs, caption.endMs)
        val silent = !input && (SilentControl.isWholeResponse(text) || SilentControl.isWholeResponse(caption.voiceText))
        if (silent) caption.voiceRun?.let { run -> voice.removeAll { it.run == run } }
        else rememberVoice(caption)
        val frameless = dialect == LiveDialect.FRAMELESS && type in FRAMELESS_CAPTIONS
        val wakeReplay = input && dialect == LiveDialect.FRAMELESS && repeatsWake(caption.voiceText ?: text)
        if (wakeReplay) caption.voiceRun?.let { run -> segments.removeAll { it.run == run } }
        val displayOnly = (!caption.documentedLive && !frameless) || silent || wakeReplay
        if (!displayOnly) {
            val index = if (frameless && caption.voiceRun != null) segments.indexOfFirst { it.run == caption.voiceRun } else -1
            val segment = Segment(input, caption.voiceText.takeIf { frameless } ?: text,
                if (frameless) caption.voiceStartMs else caption.startMs, caption.endMs, transcriptOrder++,
                caption.voiceRun.takeIf { frameless })
            if (index >= 0) segments[index] = segment else segments += segment
            segments.sortWith(compareBy<Segment> { it.start }.thenBy { it.end }.thenBy { it.order })
            while (segments.size > 256 || segments.sumOf { it.text.length } > 12000) {
                val removed = segments.removeAt(0)
                if (removed.input) discardedUserThrough = maxOf(discardedUserThrough, removed.end)
            }
        }
        val words = segments.filter { it.input == input }.joinToString("") { it.text }.takeLast(6000)
        return LiveEvent.Transcript(input, words).also {
            it.fragment = fragment.takeIf { text.isNotEmpty() }
            it.displayOnly = displayOnly
            it.sessionStartMs = caption.startMs.takeIf { caption.documentedLive }
            it.sessionEndMs = caption.endMs.takeIf { caption.documentedLive }
            it.captionRun = caption.voiceRun.takeIf { frameless }
            it.captionCorrection = caption.voiceText.takeIf { frameless && type == "turn.done" && text.isEmpty() }
            if (it.captionCorrection != null) it.captionBeforeCorrection = caption.provisionalText
        }
    }

    private fun notice(id: String, offset: Long, exit: Boolean = false, requestText: String? = null): LiveEvent.Confirmation? {
        val eligible = segments.filter { it.end <= offset }
        if (!exit && eligible.none { it.input && it.end > consumedThrough && it.text.isNotBlank() } && initialUserText.isNullOrBlank()) return null
        waiting = null
        // A notice that arrives before the app answered the previous one replaces it; the routing agent sees all the words either way.
        pending?.takeUnless { pendingAnswered }?.let { replaced += it.delegationId }
        pendingAnswered = false
        pendingOffset = offset
        pendingText = requestText
        val request = LiveRequest(id, context(offset))
        pending = request
        return LiveEvent.Confirmation(request)
    }
    private fun context(offset: Long) = (initialUserText?.let { "User (final wake recognition): $it\n" }.orEmpty() +
        segments.filter { it.end <= offset }.joinToString("\n") { "${if (it.input) "User" else "Assistant"}: ${it.text}" }).takeLast(6000)
    /** A kept notice whose transcript has now arrived, or which has none to wait for: input past its offset with nothing before it means transcription has moved on. */
    @Synchronized fun releaseWaiting(): LiveEvent.Confirmation? {
        val (id, offset) = waiting ?: return null
        if (closed) return null
        if (offset == null) return notice(id, captionEnd())
        return notice(id, offset) ?: if (segments.any { it.input && it.end > offset }) notice(id, offset, exit = true) else null
    }
    /** The notice still kept for its transcript. */
    @Synchronized fun waitingNotice(): String? = waiting?.id?.takeUnless { closed }
    /** Ends a kept notice's wait, once. This says nothing about the words: if none are eligible, the caller asks. */
    @Synchronized fun closeWaiting(): LiveEvent.Confirmation? {
        val (id, offset) = waiting ?: return null
        return if (closed) null else notice(id, offset ?: captionEnd(), exit = true)
    }
    @Synchronized fun takeReplaced(): List<String> = replaced.toList().also { replaced.clear() }
    /** The call so far for the routing agent: each speaker's fragments joined as the provider gave them, newest kept within [MAX_ROUTING_CHARS]. Null when this is not the pending notice. */
    @Synchronized fun routingView(delegationId: String): LiveRoutingView? {
        if (closed || pending?.delegationId != delegationId) return null
        if (dispatchedWake != null && delegationId == LiveWakeSeed.id(callId)) {
            val seed = pendingText ?: return null
            return LiveRoutingView(listOf(LiveRoutingLine("user", seed, CURRENT)), true, transcriptOrder)
        }
        val lines = ArrayList<LiveRoutingLine>()
        val wake = routingWake?.takeIf { it.isNotBlank() }
            ?.let { LiveRoutingLine("user", it, if (initialUserText == null) EARLIER else CURRENT) }
        var through = Long.MIN_VALUE
        for (s in segments) {
            val role = if (s.input) "user" else "assistant"
            val phase = if (s.end <= consumedThrough) EARLIER else if (s.end > pendingOffset) AFTER_NOTICE else CURRENT
            val last = lines.lastOrNull()
            // A notice is the one turn boundary the provider gives: words either side of it stay on separate lines.
            if (last != null && last.role == role && last.phase == phase && noticeOffsets.none { it >= through && it < s.end }) lines[lines.lastIndex] = last.copy(text = last.text + s.text)
            else lines += LiveRoutingLine(role, s.text, phase)
            through = maxOf(through, s.end)
        }
        val delegated = pendingText
        val request = delegated?.let { LiveRoutingLine("user", it, CURRENT) }
        val spoken = listOfNotNull(wake) + lines
        val all = if (request == null) spoken else {
            val earlier = spoken.filter { it.phase != AFTER_NOTICE }
            val duplicate = earlier.lastOrNull()?.let {
                it.role == request.role && LiveReplayOverlap.normalizedText(it.text) == LiveReplayOverlap.normalizedText(request.text)
            } == true
            (if (duplicate) earlier.dropLast(1) else earlier).map { it.copy(phase = EARLIER) } +
                request + lines.filter { it.phase == AFTER_NOTICE }
        }
        val kept = ArrayDeque<LiveRoutingLine>()
        var room = MAX_ROUTING_CHARS - (delegated?.length ?: 0)
        for (line in all.asReversed()) {
            if (line === request) {
                kept.addFirst(line)
            } else if (room > 0) {
                kept.addFirst(if (line.text.length <= room) line else line.copy(text = line.text.takeLast(room)))
                room -= line.text.length
            }
        }
        return LiveRoutingView(kept.toList(), delegated != null || !initialUserText.isNullOrBlank() || segments.any { it.input && it.end > consumedThrough && it.text.isNotBlank() }, transcriptOrder)
    }
    /** User words inside the notice's offset arrived after [mark]: the routing agent's view is out of date. */
    @Synchronized fun arrivedSince(delegationId: String, mark: Long): Boolean =
        !(dispatchedWake != null && delegationId == LiveWakeSeed.id(callId)) && !closed && pending?.delegationId == delegationId &&
            segments.any { it.input && it.end <= pendingOffset && it.order >= mark }

    /** Formal text comes from this notice's current user turns. Earlier speech is model-only. */
    @Synchronized fun selectedTurn(delegationId: String, previous: List<LiveTextMessage>): SelectedLiveTurn? {
        if (closed || pending?.delegationId != delegationId || pendingOffset < 0) return null
        pendingText?.let { text ->
            val inCall = runs(segments.filter { it.end <= pendingOffset })
            val history = previous + inCall.drop(LiveReplayOverlap.count(previous, inCall))
            return SelectedLiveTurn(text, selectedContext(history))
        }
        if (discardedUserThrough > consumedThrough) return null
        val recentFrom = pendingOffset - 300_000
        val eligible = segments.filter { it.end <= pendingOffset }
        val fresh = runs(eligible.filter { it.end > consumedThrough && (it.input || it.end >= recentFrom) })
        val turns = listOfNotNull(initialUserText?.let { LiveTextMessage("user", it) }) + fresh
        val request = ArrayDeque<String>()
        var first = turns.size
        for (index in turns.indices.reversed()) {
            val turn = turns[index]
            val words = turn.text.trim()
            if (turn.role == "user" && words.isNotEmpty()) {
                request.addFirst(words)
                first = index
            } else if (request.isNotEmpty() && turn.role == "assistant") {
                val question = turns.getOrNull(index - 1)
                if (question?.role == "user" && question.text.trimEnd().endsWith('?') &&
                    !words.endsWith('?') && words.split(Regex("\\s+")).size >= 5) break
            }
        }
        val text = request.joinToString(" ")
        if (text.isBlank() || text.length > MAX_ROUTING_CHARS || !Charsets.UTF_8.newEncoder().canEncode(text)) return null
        val earlier = runs(eligible.filter { it.end <= consumedThrough && it.end >= recentFrom })
        val inCall = earlier + turns.take(first) + turns.drop(first).filter { it.role == "assistant" }
        val history = previous + inCall.drop(LiveReplayOverlap.count(previous, inCall))
        return SelectedLiveTurn(text, selectedContext(history))
    }

    private fun selectedContext(history: List<LiveTextMessage>): String {
        val lines = ArrayDeque<String>()
        var remaining = MAX_ROUTING_CHARS
        for (turn in history.asReversed()) {
            if (turn.text.isBlank() || !Charsets.UTF_8.newEncoder().canEncode(turn.text)) continue
            val label = if (turn.role == "user") "User: " else "Voice assistant: "
            val budget = remaining - label.length - 1
            if (budget < 4) break
            val words = turn.text.trim().toByteArray(Charsets.UTF_8)
            var start = (words.size - budget).coerceAtLeast(0)
            while (start < words.size && (words[start].toInt() and 0xc0) == 0x80) start++
            lines.addFirst(label + words.decodeToString(start, words.size))
            remaining -= label.length + words.size - start + 1
            if (start > 0) break
        }
        return lines.joinToString("\n")
    }
    /** The pending notice was answered without any work: a later notice does not replace it. */
    @Synchronized fun answered(delegationId: String) { if (pending?.delegationId == delegationId) pendingAnswered = true }
    @Synchronized fun confirm(delegationId: String, currentScope: String, sessionId: String, request: String): LiveBinding? {
        val p = pending ?: return null
        if (closed || currentScope != scope || p.delegationId != delegationId || sessionId.isBlank() ||
            request.isBlank() || request.length > 6000) return null
        val context = context(pendingOffset)
        pending = null // BEFORE a suspend/effect: never replay on unknown acceptance or a double tap.
        consumedThrough = pendingOffset; initialUserText = null; pendingAnswered = false
        return LiveBinding(callId, p.delegationId, sessionId, request.trim(), context)
    }
    @Synchronized fun dismiss() { pending = null; consumedThrough = pendingOffset; initialUserText = null; pendingAnswered = false }
    @Synchronized fun close() {
        closed = true; pending = null; waiting = null; segments.clear(); replaced.clear(); initialUserText = null
        voice.clear()
    }

    companion object {
        private val FRAMELESS_CAPTIONS = setOf("input_transcript.added", "output_transcript.added", "turn.done")
        const val EARLIER = "earlier"
        const val CURRENT = "current"
        const val AFTER_NOTICE = "after_notice"
        const val MAX_ROUTING_CHARS = 6000
    }
}

enum class LiveDialect { PUBLIC, FRAMELESS }

object LiveWire {
    fun dialect(response: JSONObject): LiveDialect = when (response.opt("protocol")) {
        "frameless_bidi" -> LiveDialect.FRAMELESS
        is String -> LiveDialect.PUBLIC
        else -> if (response.has("auth_fallback") || response.optJSONObject("session")?.has("model") == true ||
            (response.opt("release_id") as? String)?.isNotBlank() == true) LiveDialect.PUBLIC else LiveDialect.FRAMELESS
    }

    fun indicatesFrameless(error: JSONObject?): Boolean =
        error != null && error.opt("param") == "type" &&
            (error.opt("message") as? String)?.let { FRAMELESS_APPEND_TYPE.containsMatchIn(it) } == true

    private val FRAMELESS_APPEND_TYPE = Regex("""\bsession\.context\.append\b""")

    fun close(): String = JSONObject().put("type", "session.close").put("event_id", UUID.randomUUID().toString()).toString()
    fun instructions(text: String): String = append("instructions", null, text).first()
    /** The provider's acknowledgement that appended context reached the session timeline: never speech, playback or a read. */
    fun assistantTurnId(event: JSONObject): String? {
        if (event.opt("type") != "turn.created") return null
        val turn = event.optJSONObject("turn") ?: event
        if (turn.opt("role") != "assistant") return null
        return (turn.opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 200 }
    }

    fun appended(raw: String): String? {
        if (raw.length > 65536) return null
        val j = try { JSONObject(raw) } catch (_: Exception) { return null }
        if (j.optString("type") !in setOf("session.instructions.appended", "session.thinking.appended", "session.commentary.appended")) return null
        return (j.opt("client_event_id") as? String)?.takeIf { it.isNotBlank() && it.length <= 200 }
    }
    /** The start of a documented append's context delivery, never a playback boundary. */
    fun appendedStartMs(raw: String): Long? {
        if (appended(raw) == null) return null
        val event = JSONObject(raw)
        val start = event.opt("start_ms")
        val value = when (start) {
            is Int -> start.toLong()
            is Long -> start
            else -> return null
        }
        return value.takeIf { it >= 0 }
    }

    /** At most 480 UTF-8 bytes <= 480 byte tokens, conservatively below each append's 500-token limit. */
    fun append(kind: String, delegationId: String?, text: String, dialect: LiveDialect = LiveDialect.PUBLIC): List<String> {
        require(kind in setOf("instructions", "thinking", "commentary"))
        if (SilentControl.isWholeResponse(text)) return emptyList()
        return appendContent(kind, delegationId, text, dialect)
    }

    /** A caller's words remain input when they happen to spell a silent reply marker. */
    fun answerWakeSeed(text: String): List<String> = appendContent("commentary", null, text, LiveDialect.FRAMELESS)

    private fun appendContent(kind: String, delegationId: String?, text: String, dialect: LiveDialect): List<String> {
        if (text.isEmpty()) return emptyList()
        val pieces = ArrayList<String>(); val current = StringBuilder(); var bytes = 0
        text.codePoints().forEachOrdered { cp ->
            val s = String(Character.toChars(cp)); val size = s.toByteArray(Charsets.UTF_8).size
            if (bytes + size > 480) { pieces += current.toString(); current.setLength(0); bytes = 0 }
            current.append(s); bytes += size
        }
        if (current.isNotEmpty()) pieces += current.toString()
        return pieces.map { piece ->
            val id = UUID.randomUUID().toString()
            if (dialect == LiveDialect.FRAMELESS) frameless(kind, delegationId, piece, id)
            else JSONObject().put("type", "session.$kind.append").put("event_id", id)
                .put("delegation_id", delegationId ?: JSONObject.NULL).put("content", piece).toString()
        }
    }

    fun reframe(publicAppend: String): String {
        val event = JSONObject(publicAppend)
        val kind = event.getString("type").split('.')[1]
        return frameless(kind, event.opt("delegation_id") as? String, event.getString("content"), event.getString("event_id"))
    }

    private fun frameless(kind: String, id: String?, text: String, eventId: String): String {
        val delegation = id?.takeUnless(LiveWakeSeed::owns)
        return JSONObject()
            .put("type", if (delegation == null) "session.context.append" else "delegation.context.append")
            .put("event_id", eventId)
            .apply { if (delegation != null) put("delegation_item_id", delegation) }
            .put("channel", if (kind == "commentary") "speakable" else "commentary")
            .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", text)))
            .toString()
    }
}
