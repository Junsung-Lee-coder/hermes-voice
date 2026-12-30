package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.headset.VoiceRoute
import com.rumi.hermesvoice.core.headset.VoiceOutput
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import com.rumi.hermesvoice.core.HermesPlaybackException
import com.rumi.hermesvoice.core.SpokenRole
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.notify.ReplyAlert
import com.rumi.hermesvoice.core.voice.*
import com.rumi.hermesvoice.core.watchlink.WatchAckRegistry
import com.rumi.hermesvoice.core.watchlink.WatchLinkPaths
import com.rumi.hermesvoice.core.watchlink.WatchPlaybackSink
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.tasks.await
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal class PhoneOutputHandoff(private val app: PhoneApp) : TurnOutput {
    private val owners = OutputOwners(app.localStore, app::liveBodyScope)
    private var route: PlaybackRoute? = null
    private var lastTurnTarget: PlaybackTarget? = null
    private var acks: WatchAckRegistry? = null
    private var nodeHint: String? = null
    @Volatile private var lastWatch: String? = null
    internal var reachableNodes: suspend () -> List<String> = {
        Wearable.getCapabilityClient(app).getCapability(WatchLinkPaths.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE)
            .await().nodes.map { it.id }
    }

    override suspend fun reachableWatch(): PlaybackTarget? = reachableWatchNode()?.let { node ->
        target(outputDevice(VoiceOrigin.WATCH, node), node)
    }

    suspend fun reachableWatchNode(): String? = withTimeoutOrNull(3_000) {
        val nodes = try { reachableNodes() }
        catch (c: CancellationException) { throw c }
        catch (_: Exception) { return@withTimeoutOrNull null }
        val owner = current()
        val node = lastWatch?.takeIf { it in nodes } ?: nodes.firstOrNull { owner?.matches(it) == true }
            ?: nodes.firstOrNull() ?: return@withTimeoutOrNull null
        lastWatch = node
        node
    }

    fun outputOwner(last: OutputOwner): OutputOwner = when (app.settings.voiceOutput) {
        VoiceOutput.Watch -> outputDevice(VoiceOrigin.WATCH, lastWatch)
        VoiceOutput.Phone -> OutputOwner(VoiceOrigin.PHONE)
        else -> last
    }

    fun canUseWatchLive(node: String? = lastWatch) = !app.settings.voiceOutput.explicit || app.live.canReopenWatch(node)

    private var liveMode: Boolean? = null
    private val turnRevisions = java.util.WeakHashMap<VoiceTurnRequest, Long>()
    private val revision = MutableStateFlow(0L)
    // A Live setting change can reroute moved replies while same-origin playback continues.
    private val modeRevision = MutableStateFlow(0L)
    private val consentRevision = MutableStateFlow(0L)
    private val inputPolicyRevision = MutableStateFlow(0L)
    private lateinit var phoneSink: PlaybackSink

    @Volatile var admissionSequence = 0L
        private set

    fun current() = owners.current()
    @Synchronized fun knownNode(owner: OutputOwner): String? = nodeHint?.takeIf(owner::matches) ?: lastWatch?.takeIf(owner::matches)
    suspend fun watchNode(owner: OutputOwner): String? = knownNode(owner) ?: withTimeoutOrNull(3_000) {
        try {
            Wearable.getCapabilityClient(app).getCapability(WatchLinkPaths.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE)
                .await().nodes.firstOrNull { owner.matches(it.id) }?.id
        } catch (c: CancellationException) { throw c }
        catch (_: Exception) { null }
    }

    @Synchronized fun installed(route: PlaybackRoute, acks: WatchAckRegistry, phoneSink: PlaybackSink) {
        if (this.route !== route) lastTurnTarget = null
        this.route = route
        this.acks = acks
        this.phoneSink = phoneSink
        current()?.let { route.accept(target(it)); liveMode = app.settings.effectiveWatchSettings().liveEnabled(it.device) }
    }

    @Synchronized fun target(owner: OutputOwner, node: String? = knownNode(owner), onWatchSent: (() -> Unit)? = null): PlaybackTarget {
        if (owner.device == VoiceOrigin.PHONE) return PlaybackTarget(owner.device, phoneSink)
        val registry = acks
        fun sink(id: String) = registry?.let { WatchPlaybackSink(DataLayerWatchTransport(app, id), it, diag = app.diagnostics.log, onSent = onWatchSent) }
        val watch = node?.let(::sink) ?: object : PlaybackSink {
            override suspend fun play(audio: com.rumi.hermesvoice.core.SpokenAudio, cue: PlaybackCue) = playConfirmed(audio, cue) {}
            override suspend fun playConfirmed(audio: com.rumi.hermesvoice.core.SpokenAudio, cue: PlaybackCue, finished: () -> Unit) {
                val destination = watchNode(owner)?.let(::sink) ?: throw HermesPlaybackException("Watch unavailable")
                destination.playConfirmed(audio, cue, finished)
            }
            override suspend fun deliverReplyAlert(alert: ReplyAlert): Boolean =
                watchNode(owner)?.let(::sink)?.deliverReplyAlert(alert) == true
        }
        return PlaybackTarget(owner.device, watch)
    }

    @Synchronized fun playback(owner: OutputOwner, node: String?): PlaybackTarget =
        route?.current()?.takeIf { current() == owner && it.device == owner.device } ?: target(owner, node)

    @Synchronized fun voiceActivated(device: VoiceOrigin, node: String?, kind: OutputActivation, scope: String?,
                                     turnRoute: PlaybackRoute? = null, sink: PlaybackSink? = null) {
        if (scope == null || app.bodyScope() != scope || (turnRoute != null && route !== turnRoute)) return
        var moved = false
        // Handoff already has its monitor. Publish the accepted owner and
        // its sequence under the same Input gate as the actual packet offer.
        // The gate is released before route changes or owner notifications.
        val owner = synchronized(app.replyInput) {
            val nextOwner = owners.activated(device, node, kind) { next, change ->
                moved = true
                Log.i(TAG, "output_owner device=${next.device} kind=${change.name.lowercase()}")
            } ?: return
            admissionSequence++
            nextOwner
        }
        nodeHint = node
        if (device == VoiceOrigin.WATCH && node != null) lastWatch = node
        liveMode = app.settings.effectiveWatchSettings().liveEnabled(device)
        val output = if (sink == null) target(owner, node) else PlaybackTarget(device, sink)
        if (turnRoute != null) lastTurnTarget = output
        route?.accept(output)
        if (moved) policyChanged()
        app.mainScope.launch(Dispatchers.Main) { if (app.bodyScope() == scope) app.live.outputOwnerChanged(moved) }
    }

    @Synchronized override fun accepted(request: VoiceTurnRequest, route: PlaybackRoute) {
        turnRevisions[request] = app.replyInput.state().textRevision
        voiceActivated(request.origin, request.originNodeId.ifBlank { null },
            if (request.wakeTurn) OutputActivation.TURN_WAKE else OutputActivation.TURN, request.namespace, route, request.sink)
    }

    @Synchronized override fun submitted(request: VoiceTurnRequest) {
        turnRevisions[request] = app.replyInput.state().textRevision
    }

    override fun alreadyPlayed(reply: AutomaticReply) {
        heard(identity(reply.request.namespace, reply.session, reply.rowId, reply.messageUid), Any())
    }

    @Synchronized fun acceptedRequestOwner(turnId: String, origin: VoiceOrigin): OutputOwner? =
        turnRevisions.keys.firstOrNull { it.turnId == turnId }?.let(::turnOrigin)
            ?: current()?.takeIf { it.device == origin }
            ?: OutputOwner(VoiceOrigin.PHONE).takeIf { origin == VoiceOrigin.PHONE }

    fun turnOrigin(request: VoiceTurnRequest) = outputDevice(request.origin, request.originNodeId.ifBlank { null })

    fun liveTurnOwner(owner: OutputOwner?, origin: OutputOwner): OutputOwner? = owner?.takeIf {
        it != origin && app.settings.effectiveWatchSettings().liveEnabled(it.device) && app.headset.route() !is VoiceRoute.Blocked
    }

    override fun canOweLaterReplyToLive(request: VoiceTurnRequest): Boolean = request.sentByVoice && request.namespace != null &&
        request.namespace == app.bodyScope() && liveTurnOwner(current(), turnOrigin(request)) != null

    @Synchronized fun consentChanged() { consentRevision.value++ }

    @Synchronized fun inputPolicyChanged() { inputPolicyRevision.value++ }

    @Synchronized fun policyChanged() { revision.value++ }

    @Synchronized fun watchRevoked(node: String): Boolean {
        val owner = current() ?: return false
        if (owner.device != VoiceOrigin.WATCH || !owner.matches(node)) return false
        owners.clear()
        val target = lastTurnTarget
        if (target == null) route?.clear() else route?.accept(target)
        nodeHint = null
        liveMode = null
        policyChanged()
        return true
    }

    @Synchronized fun modeChanged(): Boolean {
        val updated = current()?.let { app.settings.effectiveWatchSettings().liveEnabled(it.device) }
        if (updated == liveMode) return false
        liveMode = updated
        modeRevision.value++
        return true
    }

    @Synchronized fun revalidateScope() {
        if (app.bodyScope() != null && current() == null) {
            route?.clear()
            lastTurnTarget = null
            nodeHint = null
            policyChanged()
        }
    }

    @Synchronized fun clear() {
        owners.clear()
        route?.clear()
        lastTurnTarget = null
        nodeHint = null
        lastWatch = null
        policyChanged()
        active.clear(); aliases.clear(); receipts.clear(); turnRevisions.clear(); receiptScope = null
        liveMode = null
        app.localStore.putString(RECEIPTS, "")
    }

    override suspend fun deliver(reply: AutomaticReply, play: suspend (Boolean, () -> Boolean, () -> Unit) -> Boolean): AutomaticReplyResult {
        val scope = reply.request.namespace ?: return AutomaticReplyResult.TEXT
        val source = if (reply.later) "turn_later" else "turn_reply"
        val identity = identity(scope, reply.session, reply.rowId, reply.messageUid)
        val inputRevision = synchronized(this) { turnRevisions[reply.request] } ?: app.replyInput.state().textRevision
        val startBy = SystemClock.elapsedRealtime() + VoiceTurnOrchestrator.LATER_DEFER_MAX_MS
        val origin = turnOrigin(reply.request)
        while (scope == app.bodyScope()) {
            val stamp = revision.value
            val modeStamp = modeRevision.value
            val consentStamp = consentRevision.value
            val inputStamp = inputPolicyRevision.value
            val typed = !reply.request.sentByVoice
            val owner = if (typed) null else current()
            val device = owner?.device ?: origin.device
            val moved = owner != null && owner != origin
            val liveOwner = liveTurnOwner(owner, origin)
            val ownOutput = origin.takeIf { !typed && !moved && !reply.later && reply.role == SpokenRole.FINAL }
            val later = moved || reply.later
            val policyCurrent = { stamp == revision.value && inputStamp == inputPolicyRevision.value &&
                (!moved || modeStamp == modeRevision.value) }
            val inputCurrent = { app.replyInput.state().let {
                it.textRevision == inputRevision && !it.text && !it.pending && (!moved || it.safe)
            } }
            val turnConsent = { reply.headsetOnly || app.headset.speaksLater(app.laterConsent.enabled) }
            if (!policyCurrent()) continue
            if ((liveOwner != null && reply.role != SpokenRole.FINAL) || (liveOwner == null && reply.later && !turnConsent())) {
                val reason = if (liveOwner != null) "interim" else "consent"
                decision(device, "text", source, reason); result(device, "text", false, reason)
                return AutomaticReplyResult.SILENT
            }
            val input = app.replyInput.state()
            if (input.pending && !input.text && input.textRevision == inputRevision && SystemClock.elapsedRealtime() < minOf(reply.until,startBy)) {
                delay(100)
                continue
            }
            if (!inputCurrent()) {
                decision(device, "text", source, "input"); result(device, "text", false, "input")
                return AutomaticReplyResult.TEXT
            }
            if (told(identity, ownOutput) || (identity != null && (ownOutput == null || !told(identity)) && withContext(Dispatchers.Main.immediate) {
                    app.live.follow.wasTold(scope, reply.session, reply.rowId, reply.messageUid, ownOutput)
                })) {
                decision(device, "text", source, "duplicate"); result(device, "text", false, "duplicate")
                return AutomaticReplyResult.DUPLICATE
            }
            if (!policyCurrent()) continue
            if (typed && app.live.active) {
                if (withContext(Dispatchers.Main.immediate) {
                        policyCurrent() && reply.liveOutputAllowed() && app.live.followsTypedReply(scope, reply.session)
                    }) return if (reply.role == SpokenRole.FINAL) AutomaticReplyResult.OWED else AutomaticReplyResult.SILENT
                // Watch Live does not hold a Phone microphone claim.
                if (SystemClock.elapsedRealtime() >= minOf(reply.until, startBy)) return AutomaticReplyResult.TEXT
                delay(100)
                continue
            }
            if (liveOwner != null) {
                val owed = withContext(Dispatchers.Main.immediate) {
                    if (!policyCurrent()) null
                    else if (!reply.liveOutputAllowed()) false
                    else app.live.follow.oweTurn(reply, liveOwner) { inputCurrent() && reply.liveOutputAllowed() }
                } ?: continue
                if (owed) return AutomaticReplyResult.OWED
                decision(device, "text", source, "unavailable"); result(device, "text", false, "unavailable")
                return AutomaticReplyResult.TEXT
            }
            if (later && !turnConsent()) {
                decision(device, "text", source, "consent"); result(device, "text", false, "consent")
                return if (reply.later) AutomaticReplyResult.SILENT else AutomaticReplyResult.TEXT
            }
            val token = Any()
            if (!claim(identity, token, ownOutput = ownOutput)) {
                if (SystemClock.elapsedRealtime() >= minOf(reply.until,startBy)) {
                    decision(device,"text",source,"busy"); result(device,"text",false,"busy")
                    return AutomaticReplyResult.TEXT
                }
                delay(100)
                continue
            }
            val played = AtomicBoolean(false)
            val current = { policyCurrent() && app.bodyScope() == scope && inputCurrent() &&
                (!later || turnConsent()) }
            val confirmed = { played.set(true); heard(identity, token) }
            val output = app.headset.route().device(device) ?: device
            decision(output, "turn", source, "ready")
            try {
                val complete = playUntilChanged(stamp, modeStamp.takeIf { moved },
                    consentStamp.takeIf { later && !app.headset.speaksExtra() }, inputStamp) {
                    play(later, current, confirmed)
                }
                if (complete == true && !played.get()) confirmed()
            } catch (e: com.rumi.hermesvoice.core.HermesException) {
                if (policyCurrent()) throw e
            } catch (e: java.io.IOException) {
                if (policyCurrent()) throw e
            } finally {
                release(identity, token)
                result(output, "turn", played.get(), if (played.get()) "played" else if (!current()) "changed" else "unplayed")
            }
            if (played.get()) return AutomaticReplyResult.PLAYED
            if (policyCurrent() && (!later || consentStamp == consentRevision.value)) return AutomaticReplyResult.TEXT
        }
        return AutomaticReplyResult.TEXT
    }

    private suspend fun playUntilChanged(stamp: Long, modeStamp: Long?, consentStamp: Long?, inputStamp: Long?, play: suspend () -> Boolean): Boolean? = supervisorScope {
        val playing = async { play() }
        val changed = async { revision.first { it != stamp } }
        val mode = modeStamp?.let { expected -> async { modeRevision.first { it != expected } } }
        val consent = consentStamp?.let { expected -> async { consentRevision.first { it != expected } } }
        val input = inputStamp?.let { expected -> async { inputPolicyRevision.first { it != expected } } }
        try {
            select<Boolean?> {
                playing.onAwait { it }
                changed.onAwait { null }
                if (mode != null) mode.onAwait { null }
                if (consent != null) consent.onAwait { null }
                if (input != null) input.onAwait { null }
            }
        } finally {
            changed.cancel()
            mode?.cancel()
            consent?.cancel()
            input?.cancel()
            playing.cancelAndJoin()
        }
    }

    // A Live speech receipt covers its output device. A completed TTS reply covers every route.
    internal data class Identity(val scope: String, val row: String?, val uid: String?)
    private data class Claim(val token: Any, val liveOutput: OutputOwner?)
    private data class Receipt(val expires: Long, val liveOutput: OutputOwner?) {
        fun covers(output: OutputOwner?) = output == null || liveOutput == null || liveOutput == output
    }
    private var receiptScope: String? = null
    private val active = HashMap<String, Claim>()
    private val aliases = HashMap<String, String>()
    private val receipts = LinkedHashMap<String, Receipt>()

    fun outputDevice(device: VoiceOrigin, node: String?) = OutputOwner(device, node?.takeIf { device == VoiceOrigin.WATCH }?.let(::hash))

    @Synchronized fun identity(scope: String?, session: String?, row: Long?, uid: String = ""): Identity? {
        if (scope == null || session == null || (row == null && uid.isBlank())) return null
        val identity = Identity(scope, row?.let { hash("$session|row|$it") }, uid.takeIf { it.isNotBlank() }?.let { hash("uid|$it") })
        if (loadReceipts(scope) && identity.row != null && identity.uid != null) aliases[identity.row] = identity.uid
        return identity
    }

    private fun keys(id: Identity) = listOfNotNull(id.row, id.uid ?: id.row?.let(aliases::get))
    private fun loadReceipts(scope: String): Boolean {
        if (scope != app.liveBodyScope()) return false
        if (receiptScope == scope) return true
        receiptScope = scope
        active.clear(); aliases.clear(); receipts.clear()
        val lines = app.localStore.getString(RECEIPTS)?.lineSequence()?.iterator() ?: return true
        if (lines.hasNext() && lines.next() == scope) for (line in lines) {
            val parts = line.split(' ')
            val time = parts.getOrNull(1)?.toLongOrNull() ?: continue
            val device = VoiceOrigin.values().firstOrNull { it.name == parts.getOrNull(2) }
            val output = device?.let { OutputOwner(it, parts.getOrNull(3)?.ifEmpty { null }) }
            if (time > System.currentTimeMillis()) receipts[parts[0]] = Receipt(time, output)
        }
        return true
    }

    @Synchronized fun told(id: Identity?, output: OutputOwner? = null): Boolean = id != null && loadReceipts(id.scope) &&
        keys(id).any { key -> receipts[key]?.let { it.expires > System.currentTimeMillis() && it.covers(output) } == true }

    @Synchronized fun claim(id: Identity?, token: Any, liveOutput: OutputOwner? = null, ownOutput: OutputOwner? = null): Boolean {
        if (id == null) return true
        // A same-device own final can proceed while a different device's Live call holds its append.
        if (!loadReceipts(id.scope) || told(id, ownOutput) || keys(id).any { key ->
            active[key]?.let { it.token !== token && (ownOutput == null || it.liveOutput == null || it.liveOutput == ownOutput) } == true
        }) return false
        keys(id).forEach { active[it] = Claim(token, liveOutput) }
        return true
    }

    @Synchronized fun heard(id: Identity?, token: Any, liveOutput: OutputOwner? = null) {
        if (id == null || !loadReceipts(id.scope)) return
        val now = System.currentTimeMillis()
        receipts.entries.removeIf { it.value.expires <= now }
        for (key in keys(id)) if (liveOutput == null || receipts[key]?.let { it.liveOutput == null } != true)
            receipts[key] = Receipt(now + RECEIPT_WINDOW, liveOutput)
        release(id, token)
        app.localStore.putString(RECEIPTS, (sequenceOf(id.scope) + receipts.asSequence().map { (key, receipt) ->
            val output = receipt.liveOutput
            if (output == null) "$key ${receipt.expires}" else "$key ${receipt.expires} ${output.device} ${output.watchFingerprint.orEmpty()}"
        }).joinToString("\n"))
    }

    @Synchronized fun release(id: Identity?, token: Any) {
        if (id != null && receiptScope == id.scope) for (key in keys(id)) if (active[key]?.token === token) active.remove(key)
    }

    fun decision(device: VoiceOrigin, mode: String, source: String, reason: String) =
        Log.i(TAG, "followup_target device=$device mode=$mode source=$source reason=$reason")
    fun notice(device: VoiceOrigin, kind: String, delayed: Boolean) =
        Log.i(TAG, "followup_notice device=$device kind=$kind delayed=$delayed")
    fun context(device: VoiceOrigin) =
        Log.i(TAG, "followup_context device=$device mode=live acked=true")

    fun retry(device: VoiceOrigin) =
        Log.i(TAG, "followup_retry device=$device mode=live reason=no_output")

    fun result(device: VoiceOrigin, mode: String, played: Boolean, reason: String) =
        Log.i(TAG, "followup_result device=$device mode=$mode played=$played reason=$reason")

    private companion object {
        const val TAG = "HermesVoiceHandoff"
        const val RECEIPTS = "voice_output_receipts_v1"
        const val RECEIPT_WINDOW = 3 * 24 * 60 * 60 * 1_000L
        fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }
}
