package com.rumi.hermesvoice.core.watchlink

import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Phone → Watch: delete the ordinary chats saved on the Watch. [id] names one confirmed press on the Phone. */
data class StorageDeleteRequest(val id: String) {
    init { require(isValidId(id)) { "invalid storage request" } }

    fun encode(): ByteArray = JSONObject().put("v", 1).put("id", id).toString().toByteArray(StandardCharsets.UTF_8)

    companion object {
        private val ID = Regex("[a-f0-9-]{36}")
        fun isValidId(id: String): Boolean = ID.matches(id)

        fun decode(bytes: ByteArray): StorageDeleteRequest? = runCatching {
            if (bytes.size > 256) return@runCatching null
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            if (json.opt("v") != 1) return@runCatching null
            StorageDeleteRequest(json.opt("id") as? String ?: return@runCatching null)
        }.getOrNull()
    }
}

/** Watch → Phone: whether the Watch's disk really let go of its saved chats for request [id]. */
data class StorageDeleteResult(val id: String, val deleted: Boolean) {
    init { require(StorageDeleteRequest.isValidId(id)) { "invalid storage result" } }

    fun encode(): ByteArray = JSONObject().put("v", 1).put("id", id).put("deleted", deleted).toString().toByteArray(StandardCharsets.UTF_8)

    companion object {
        fun decode(bytes: ByteArray): StorageDeleteResult? = runCatching {
            if (bytes.size > 256) return@runCatching null
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            if (json.opt("v") != 1) return@runCatching null
            StorageDeleteResult(json.opt("id") as? String ?: return@runCatching null, json.opt("deleted") as? Boolean ?: return@runCatching null)
        }.getOrNull()
    }
}

/** What the Phone knows after asking. Only [DELETED] is the Watch's own word that its chats are gone. */
enum class WatchStorageOutcome { DELETED, FAILED, UNREACHABLE, UNCONFIRMED }

/**
 * The Phone's side: finds the Watch ([node]), sends one request ([send], false when the Watch was not connected so nothing left the Phone)
 * and waits for the answer to that request from that node, for at most [timeoutMs]. One request at a time.
 */
class WatchStorageClient(
    private val node: suspend () -> String?,
    private val timeoutMs: Long = 15_000,
    private val send: suspend (node: String, request: ByteArray) -> Boolean,
) {
    private class Waiting(val id: String, val node: String) { val answer = CompletableDeferred<Boolean>() }

    private val one = Mutex()
    @Volatile private var waiting: Waiting? = null

    suspend fun delete(): WatchStorageOutcome = one.withLock {
        val target = withTimeoutOrNull(NODE_MS) { node() } ?: return@withLock WatchStorageOutcome.UNREACHABLE
        val asked = Waiting(UUID.randomUUID().toString(), target)
        waiting = asked
        try {
            withTimeoutOrNull(timeoutMs) {
                val left = try { send(target, StorageDeleteRequest(asked.id).encode()) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { return@withTimeoutOrNull WatchStorageOutcome.UNCONFIRMED }
                if (!left) WatchStorageOutcome.UNREACHABLE
                else if (asked.answer.await()) WatchStorageOutcome.DELETED else WatchStorageOutcome.FAILED
            } ?: WatchStorageOutcome.UNCONFIRMED
        } finally { waiting = null }
    }

    /** The Watch's answer; one for another request, from another node or after the wait ended changes nothing. */
    fun onResult(sourceNode: String, bytes: ByteArray) {
        val asked = waiting ?: return
        val result = StorageDeleteResult.decode(bytes) ?: return
        if (sourceNode == asked.node && result.id == asked.id) asked.answer.complete(result.deleted)
    }

    private companion object { const val NODE_MS = 5_000L }
}

/** The Watch's side: runs [delete] once per request, never two at a time, and answers a repeated request with what the first one did. */
class WatchStorageResponder(private val delete: suspend () -> Boolean) {
    private val one = Mutex()
    private val answered = LinkedHashMap<String, Boolean>()

    suspend fun answer(request: StorageDeleteRequest): StorageDeleteResult = one.withLock {
        val deleted = answered[request.id] ?: try { delete() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { false }
        answered[request.id] = deleted
        while (answered.size > KEPT) answered.remove(answered.keys.first())
        StorageDeleteResult(request.id, deleted)
    }

    private companion object { const val KEPT = 16 }
}
