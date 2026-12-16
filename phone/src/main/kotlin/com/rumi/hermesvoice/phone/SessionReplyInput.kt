package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.ChatSendResult
import com.rumi.hermesvoice.core.SendDelivery
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** This installation's app-observed user inputs, scoped to bodyScope (including login generation).
 * Not transcript inference, a task join, or knowledge of other clients. A pending typed submit
 * holds automatic session audio BEFORE dispatch; only positive admission commits TEXT. */
internal class SessionReplyInput(private val app: PhoneApp) {
    data class State(val text: Boolean, val pending: Boolean, val textRevision: Long, val safe: Boolean) {
        val playable get() = safe && !text && !pending
    }
    private var scope: String? = null
    private var loaded = false
    private var text = false
    private var revision = 0L
    private var textRevision = 0L
    private var safe = true
    // false: active submit, true: possibly sent / process died before its acceptance was observed.
    private val pending = LinkedHashMap<String, Boolean>()
    private fun load() {
        val current = app.bodyScope()
        if (loaded && scope == current) return
        loaded = true; scope = current; text = false; revision = 0; textRevision = 0; safe = current != null; pending.clear()
        try {
            val raw = app.localStore.getString(KEY)?.takeIf { it.isNotEmpty() } ?: return
            val j = JSONObject(raw)
            if (j.getString("scope") != current) return
            text = j.getBoolean("text"); revision = j.getLong("revision"); textRevision = j.getLong("text_revision")
            require(revision >= textRevision && textRevision >= 0)
            val a = j.getJSONArray("pending")
            for (i in 0 until a.length()) pending[a.getString(i)] = true
        } catch (_: Exception) { safe = false }
    }
    private fun save() {
        try {
            // Same private device-local store as return custody, never backed up. In-memory refusal
            // remains latched if storage throws; an unresolved persisted token is conservative on restart.
            app.localStore.putString(KEY, JSONObject().put("scope", scope).put("text", text)
                .put("revision", revision).put("text_revision", textRevision).put("pending", JSONArray(pending.keys.toList())).toString())
        } catch (_: Exception) { safe = false }
    }
    @Synchronized fun state(): State { load(); return State(text, pending.isNotEmpty(), textRevision, safe) }
    /** Serializes the actual packet handoff with typed admission/positive delivery. Already
     * accepted provider audio cannot be retracted; no later unsent piece borrows its permission. */
    @Synchronized fun withAudioPermission(send: () -> Boolean): Boolean = if (state().playable) send() else false
    /** The unsent queue owns this permission, not merely the current playable boolean.
     * A later voice cannot revive a packet admitted before a positive TEXT revision. */
    data class AudioPermit(val namespace: String, val textRevision: Long)
    enum class Dispatch { READY, HOLD, DENIED }
    @Synchronized fun audioPermit(): AudioPermit? = if (state().playable) scope?.let { AudioPermit(it, textRevision) } else null
    /** [handoff] is synchronous (MessageClient.sendMessage), never its awaited Task.
     * Keep pending admission separate from denied debt: proven-unsent can release a hold. */
    @Synchronized fun dispatch(permit: AudioPermit, handoff: () -> Unit): Dispatch {
        val s = state()
        if (scope != permit.namespace || s.textRevision != permit.textRevision || s.text || !s.safe) return Dispatch.DENIED
        if (s.pending) return Dispatch.HOLD
        handoff()
        return Dispatch.READY
    }
    @Synchronized fun beginTyped(namespace: String?): String? {
        load(); if (namespace == null || namespace != scope) return null
        val id = UUID.randomUUID().toString(); pending[id] = false; save(); return id
    }
    /** Called on IO before the actual submit. If the process dies after the wire effect but
     * before acceptance, the durable pending token still refuses automatic reply audio. */
    @Synchronized fun persistBeforeTyped(namespace: String?, id: String?): Boolean {
        load(); if (namespace == null || namespace != scope || id == null || !pending.containsKey(id)) return false
        val ok = try { app.localStore.commitString(KEY, JSONObject().put("scope", scope).put("text", text)
            .put("revision", revision).put("text_revision", textRevision).put("pending", JSONArray(pending.keys.toList())).toString()) }
            catch (_: Exception) { false }
        if (!ok) safe = false
        return ok && safe
    }
    @Synchronized fun acceptedTyped(namespace: String?, id: String?) {
        load(); if (namespace == null || namespace != scope || id == null || !pending.containsKey(id)) return
        pending.remove(id); text = true; textRevision = ++revision; save()
    }
    @Synchronized fun finishedTyped(namespace: String?, id: String?, result: ChatSendResult) {
        load(); if (namespace == null || namespace != scope || id == null || !pending.containsKey(id)) return
        if (result is ChatSendResult.Failed && result.delivery == SendDelivery.NOT_SENT) pending.remove(id)
        else pending[id] = true // no fabricated acceptance and never retry authority
        save()
    }
    @Synchronized fun voiceAccepted(namespace: String): Long {
        load(); if (namespace != scope) return -1
        text = false; revision++
        // A new positive voice input supersedes old UNKNOWN holds, not still-active typed submits.
        pending.entries.removeAll { it.value }; save(); return textRevision
    }
    private companion object { const val KEY = "session_reply_input_v1" }
}
