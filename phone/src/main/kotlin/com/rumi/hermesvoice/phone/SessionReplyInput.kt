package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.SendDelivery
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.rumi.hermesvoice.core.voice.OutputOwner
import org.json.JSONArray
import org.json.JSONObject

/** This installation's app-observed user inputs, scoped to bodyScope (including login generation).
 * Not transcript inference, a task join, or knowledge of other clients. Under Default a pending typed submit
 * holds automatic session audio BEFORE dispatch; only positive admission commits TEXT. */
internal class SessionReplyInput(private val app: PhoneApp) {
    data class State(val text: Boolean, val pending: Boolean, val textRevision: Long, val safe: Boolean, val revision: Long = 0L, val owner: com.rumi.hermesvoice.core.voice.OutputOwner? = null) {
        val playable get() = safe && !text && !pending
    }
    private var scope: String? = null
    private var loaded = false
    private var text = false
    private var revision = 0L
    private var textRevision = 0L
    private var safe = true
    private var unreadable = false
    private var owner: com.rumi.hermesvoice.core.voice.OutputOwner? = null
    // false: active submit, true: possibly sent / process died before its acceptance was observed.
    private val pending = LinkedHashMap<String, Boolean>()
    data class Acceptance(val scope: String, val owner: OutputOwner, val revision: Long, val until: Long)
    private var followUntil = 0L
    private var committedAcceptance: Acceptance? = null
    private var version = 0L
    private var writtenVersion = 0L
    private var writerRunning = false
    private var writing = false
    private val writeLock = Any()

    @Synchronized fun durableAcceptance(): Acceptance? {
        load()
        return committedAcceptance
    }

    private fun acceptanceRecord(): Acceptance? {
        val namespace = scope ?: return null
        val device = owner ?: return null
        return followUntil.takeIf { it > 0 }?.let { Acceptance(namespace, device, revision, it) }
    }
    private fun load(current: String? = app.bodyScope()) {
        if (loaded && scope == current) return
        loaded = true; scope = current; text = false; revision = 0; textRevision = 0; safe = current != null; unreadable = false; owner = null; pending.clear(); followUntil = 0; committedAcceptance = null; version++
        try {
            val raw = app.localStore.getString(KEY)?.takeIf { it.isNotEmpty() } ?: return
            val j = JSONObject(raw)
            if (j.getString("scope") != current) return
            text = j.getBoolean("text"); revision = j.getLong("revision"); textRevision = j.getLong("text_revision")
            require(revision >= textRevision && textRevision >= 0)
            owner = com.rumi.hermesvoice.core.VoiceOrigin.values().firstOrNull { it.name == j.optString("owner") }?.let {
                com.rumi.hermesvoice.core.voice.OutputOwner(it, j.optString("watch").takeIf(String::isNotEmpty))
            }
            followUntil = j.optLong("follow_until", 0)
            val a = j.getJSONArray("pending")
            for (i in 0 until a.length()) pending[a.getString(i)] = true
            committedAcceptance = acceptanceRecord()
        } catch (_: Exception) { safe = false; unreadable = true }
    }
    private fun encoded() = JSONObject().put("scope", scope).put("text", text)
        .put("revision", revision).put("text_revision", textRevision).put("pending", JSONArray(pending.keys.toList()))
        .apply {
            owner?.let { put("owner", it.device.name).put("watch", it.watchFingerprint.orEmpty()) }
            if (followUntil > 0) put("follow_until", followUntil)
        }.toString()

    private data class Write(val version: Long, val scope: String?, val encoded: String, val acceptance: Acceptance?, val generation: Long)

    // Called under the input monitor. The ordinary no-owner apply path remains immediate.
    // Once a scoped acceptance requires durability, all subsequent writes are serialized.
    private fun save(durable: Boolean = false) {
        version++
        if (unreadable) return
        if (safe && !durable && followUntil == 0L && !writerRunning && !writing) {
            try {
                app.localStore.putString(KEY, encoded())
                writtenVersion = version
                committedAcceptance = null
                return
            } catch (_: Exception) { safe = false }
        }
        scheduleWriter()
    }

    private fun scheduleWriter() {
        if (writerRunning) return
        writerRunning = true
        app.appScope.launch(Dispatchers.IO) {
            while (true) {
                val ok = commitLatest()
                synchronized(this@SessionReplyInput) {
                    if (ok && writtenVersion == version) {
                        writerRunning = false
                        return@launch
                    }
                }
                if (!ok) delay(500)
            }
        }
    }

    // Disk IO is never under the input monitor. A newer snapshot supersedes an older
    // write, and only the authoritative full record can clear a storage refusal.
    private fun commitLatest(requiredScope: String? = null, requiredToken: String? = null): Boolean {
        var accepted: Acceptance? = null
        var recovery: Write? = null
        val committed = synchronized(writeLock) {
            val write = synchronized(this) {
                load()
                if (requiredToken != null && (scope != requiredScope || requiredToken !in pending || unreadable)) return false
                if (scope == null || unreadable) {
                    writtenVersion = version
                    return true
                }
                writing = true
                Write(version, scope, encoded(), acceptanceRecord(), app.inputDeliveryGeneration())
            }
            val ok = runCatching { app.localStore.commitString(KEY, write.encoded) }.getOrDefault(false)
            synchronized(this) {
                writing = false
                if (scope == write.scope && !ok) safe = false
                if (scope == write.scope && write.version == version) {
                    if (!safe && ok) recovery = write
                    safe = ok
                    if (ok) {
                        writtenVersion = write.version
                        committedAcceptance = write.acceptance
                        accepted = write.acceptance
                    }
                }
            }
            ok
        }
        // The pre-submit commit is the ordinary sender's only disk prerequisite.
        // Publishing a proactive window or waking return scheduling must not hold
        // the writer lock or delay a successful typed admission.
        accepted?.let { record ->
            app.mainScope.launch(Dispatchers.Main) {
                if (durableAcceptance() == record)
                    app.proactiveFollow.accepted(record.scope, record.owner, record.revision, record.until)
            }
        }
        recovery?.let { write ->
            app.mainScope.launch(Dispatchers.Main) {
                val authoritative = synchronized(this@SessionReplyInput) {
                    load()
                    scope == write.scope && safe &&
                        app.inputDeliveryGeneration() == write.generation
                }
                // A newer input can arrive before this main-thread wake. It still
                // needs scheduling, using the current input policy and generation.
                if (authoritative) app.live.inputModeChanged()
            }
        }
        return committed
    }
    @Synchronized fun state(currentScope: String? = app.bodyScope()): State {
        load(currentScope)
        val explicit = app.settings.voiceOutput.explicit
        // A typed input accepted with a chosen output is still the last input on return to Default.
        if (!explicit && text && textRevision < revision) {
            textRevision = revision
            save()
        }
        return State(!explicit && text, !explicit && pending.isNotEmpty(), textRevision, safe, revision, owner)
    }
    /** Serializes the actual packet handoff with typed admission/positive delivery. Already
     * accepted provider audio cannot be retracted; no later unsent piece borrows its permission. */
    @Synchronized fun withAudioPermission(send: () -> Boolean): Boolean = if (state().playable) send() else false
    /** The unsent queue owns this permission, not merely the current playable boolean.
     * A later voice cannot revive a packet admitted before automatic speech was suppressed. */
    data class AudioPermit(val namespace: String, val textRevision: Long, val current: () -> Boolean, val atHandoff: () -> Boolean, val readyAtHandoff: () -> Boolean, val onOffer: () -> Boolean)
    enum class Dispatch { READY, HOLD, DENIED }
    @Synchronized fun audioPermit(current: () -> Boolean = { true }, atHandoff: () -> Boolean = { true },
                                  readyAtHandoff: () -> Boolean = { true }, onOffer: () -> Boolean = { true }): AudioPermit? =
        if (state().playable) scope?.let { AudioPermit(it, textRevision, current, atHandoff, readyAtHandoff, onOffer) } else null
    /** [handoff] is synchronous (MessageClient.sendMessage), never its awaited Task.
     * Keep pending admission separate from denied debt: proven-unsent can release a hold.
     * Check the controller's output authority before taking the input monitor. */
    fun dispatch(permit: AudioPermit, handoff: () -> Unit): Dispatch {
        if (!permit.current()) return Dispatch.DENIED
        return synchronized(this) {
            val s = state()
            if (scope != permit.namespace || s.textRevision != permit.textRevision || s.text || !s.safe) return@synchronized Dispatch.DENIED
            if (s.pending) return@synchronized Dispatch.HOLD
            if (!permit.atHandoff()) return@synchronized Dispatch.DENIED
            if (!permit.readyAtHandoff()) return@synchronized Dispatch.HOLD
            if (!permit.onOffer()) return@synchronized Dispatch.DENIED
            handoff()
            Dispatch.READY
        }
    }
    @Synchronized fun beginTyped(namespace: String?): String? {
        load(); if (namespace == null || namespace != scope) return null
        val id = UUID.randomUUID().toString(); pending[id] = false; save(); return id
    }
    /** Called on IO before the actual submit. If the process dies after the wire effect but
     * before acceptance, the durable pending token still refuses automatic reply audio. */
    fun persistBeforeTyped(namespace: String?, id: String?): Boolean {
        if (namespace == null || id == null) return false
        val ok = commitLatest(namespace, id)
        return synchronized(this) {
            load()
            if (!ok && !unreadable) scheduleWriter()
            ok && safe && scope == namespace && id in pending
        }
    }
    @Synchronized fun acceptedTyped(namespace: String?, id: String?, owner: com.rumi.hermesvoice.core.voice.OutputOwner? = null) {
        load(); if (namespace == null || namespace != scope || id == null || !pending.containsKey(id)) return
        pending.remove(id); text = true; revision++; this.owner = owner
        if (!app.settings.voiceOutput.explicit) textRevision = revision
        followUntil = if (owner != null) app.proactiveFollow.wallNow() + app.settings.laterReplyWindowMillis else 0L
        save(durable = owner != null)
    }
    @Synchronized fun finishedTyped(namespace: String?, id: String?, result: ChatSendResult) {
        load(); if (namespace == null || namespace != scope || id == null || !pending.containsKey(id)) return
        if (result is ChatSendResult.Failed && result.delivery == SendDelivery.NOT_SENT) pending.remove(id)
        else pending[id] = true // no fabricated acceptance and never retry authority
        save()
    }
    @Synchronized fun voiceAccepted(namespace: String, owner: com.rumi.hermesvoice.core.voice.OutputOwner? = null): Long {
        load(); if (namespace != scope) return -1
        text = false; revision++
        // A deliberate new positive voice admission supplies a fresh boundary even
        // when the old input record could not be decoded.
        unreadable = false
        // A new positive voice input supersedes old UNKNOWN holds, not still-active typed submits.
        pending.entries.removeAll { it.value }; this.owner = owner
        followUntil = if (owner != null) app.proactiveFollow.wallNow() + app.settings.laterReplyWindowMillis else 0L
        save(durable = owner != null)
        return textRevision
    }
    private companion object { const val KEY = "session_reply_input_v1" }
}
