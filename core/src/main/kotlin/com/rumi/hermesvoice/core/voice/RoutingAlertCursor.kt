package com.rumi.hermesvoice.core.voice

import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.net.HistoryMessage
import org.json.JSONArray
import org.json.JSONObject

enum class RoutingAlertKind { USER, OWN, STRUCTURED, NONFINAL, ACTUAL, DUPLICATE, AMBIGUOUS, OVERFLOW }

enum class ProactiveDeliveryMode { SILENT, LIVE, TTS, NOTIFICATION }

fun proactiveDeliveryMode(typed: Boolean, live: Boolean, soundAllowed: Boolean): ProactiveDeliveryMode = when {
    typed -> ProactiveDeliveryMode.SILENT
    live -> ProactiveDeliveryMode.LIVE
    soundAllowed -> ProactiveDeliveryMode.TTS
    else -> ProactiveDeliveryMode.NOTIFICATION
}

/** A monotonic row frontier, plus bounded exceptions for assistant rows which may gain finality.
 * Only identities and frame attribution are kept, never message bodies. */
data class RoutingAlertCursor(
    val through: Long,
    val ownPrompt: Boolean,
    val pending: Map<Long, Boolean> = emptyMap(),
    val ambiguousPrompt: Boolean = false,
    val awaitingFinal: Boolean = false,
    val ambiguousPending: Set<Long> = emptySet(),
    val userBoundary: Long? = null,
    val pendingBoundaries: Map<Long, Long> = emptyMap(),
    val baselineThrough: Long = 0,
    val overlapPrompt: Boolean = false,
    val hardAmbiguousPending: Set<Long> = emptySet(),
) {
    data class Entry(val row: HistoryMessage, val kind: RoutingAlertKind, val cursor: RoutingAlertCursor)

    fun scan(rows: List<HistoryMessage>, isOwn: (HistoryMessage) -> Boolean = { false }): List<Entry> {
        var cursor = this
        val result = ArrayList<Entry>()
        var observedUser: HistoryMessage? = null
        val ordered = rows.distinctBy { it.rowId }.sortedBy { it.rowId }
        val users = ordered.filter { it.role == "user" && !it.queuedPrompt && !it.scaffold }.associateBy { it.rowId }
        val legacyBoundary = users.keys.lastOrNull { it <= through }
        for (row in ordered) {
            val earlier = row.rowId <= cursor.through
            val user = row.role == "user" && !row.queuedPrompt && !row.scaffold
            if (user) {
                observedUser = row
                // An existing frontier can predate recorded boundary addresses. Also
                // refresh a projected user row in place without reopening a terminal turn.
                if (earlier && (cursor.userBoundary == row.rowId ||
                        (cursor.userBoundary == null && cursor.awaitingFinal && row.rowId == legacyBoundary))) {
                    val ambiguous = cursor.overlapPrompt || (!row.routingOwnPrompt && (!row.rawKnown || row.hidden))
                    val repaired = cursor.copy(userBoundary = row.rowId, ownPrompt = row.routingOwnPrompt, ambiguousPrompt = ambiguous)
                    if (repaired != cursor) {
                        cursor = repaired
                        result += Entry(row, RoutingAlertKind.USER, cursor)
                        continue
                    }
                }
            }
            val boundary = row.completedUserRowId ?: if (earlier) {
                cursor.pendingBoundaries[row.rowId] ?: observedUser?.rowId
            } else cursor.userBoundary
            val matchingUser = boundary?.let(users::get)
            val exact = row.completedUserRowId != null && matchingUser != null
            val own = if (earlier) cursor.pending[row.rowId] else cursor.ownPrompt
            val attributedOwn = matchingUser?.routingOwnPrompt ?: (own == true)
            val hardAmbiguous = if (earlier) row.rowId in cursor.hardAmbiguousPending
                else cursor.overlapPrompt || (cursor.ownPrompt && !cursor.awaitingFinal)
            val projectionAmbiguous = matchingUser?.let { !it.routingOwnPrompt && (!it.rawKnown || it.hidden) }
            val ambiguous = if (exact) projectionAmbiguous == true else hardAmbiguous ||
                (projectionAmbiguous ?: if (earlier) row.rowId in cursor.ambiguousPending else cursor.ambiguousPrompt)
            val closesBoundary = row.terminalTurn && cursor.awaitingFinal && boundary == cursor.userBoundary &&
                (!ambiguous || exact) &&
                (boundary != null || !earlier)
            val repairOnly = earlier && (row.rowId <= cursor.baselineThrough || own == null) && closesBoundary
            var kind = when {
                row.rowId <= 0 || row.queuedPrompt -> RoutingAlertKind.DUPLICATE
                repairOnly -> RoutingAlertKind.NONFINAL
                own == null -> RoutingAlertKind.DUPLICATE
                earlier && row.rowId <= cursor.baselineThrough && row.terminalTurn -> RoutingAlertKind.OWN
                row.scaffold -> RoutingAlertKind.NONFINAL
                user -> RoutingAlertKind.USER
                row.role != "assistant" || !row.final -> RoutingAlertKind.NONFINAL
                isOwn(row) || (attributedOwn && !ambiguous) -> RoutingAlertKind.OWN
                RoutingContract.isStructuredDecision(row.text) -> RoutingAlertKind.STRUCTURED
                ambiguous || row.hidden || !row.rawKnown -> RoutingAlertKind.AMBIGUOUS
                else -> RoutingAlertKind.ACTUAL
            }
            if (kind != RoutingAlertKind.DUPLICATE) {
                val exceptions = cursor.pending.toMutableMap()
                val uncertain = cursor.ambiguousPending.toMutableSet()
                val boundaries = cursor.pendingBoundaries.toMutableMap()
                val hard = cursor.hardAmbiguousPending.toMutableSet()
                if (!repairOnly && (kind == RoutingAlertKind.AMBIGUOUS ||
                    (kind == RoutingAlertKind.NONFINAL && row.role == "assistant" && !row.terminalStep && !row.terminalTurn))) {
                    if (row.rowId !in exceptions && exceptions.size >= MAX_PENDING) {
                        kind = RoutingAlertKind.OVERFLOW
                    } else {
                        exceptions[row.rowId] = attributedOwn
                        if (boundary != null) boundaries[row.rowId] = boundary
                        if (ambiguous) uncertain += row.rowId else uncertain.remove(row.rowId)
                        if (hardAmbiguous && !exact) hard += row.rowId else hard.remove(row.rowId)
                    }
                } else {
                    exceptions.remove(row.rowId)
                    uncertain.remove(row.rowId)
                    boundaries.remove(row.rowId)
                    hard.remove(row.rowId)
                }
                val nextUser = kind == RoutingAlertKind.USER
                val nextOwn = if (nextUser) row.routingOwnPrompt else cursor.ownPrompt
                val overlap = if (nextUser) cursor.awaitingFinal && (cursor.ambiguousPrompt || cursor.ownPrompt != nextOwn)
                    else cursor.overlapPrompt
                val nextAmbiguous = if (nextUser) (!nextOwn && (!row.rawKnown || row.hidden)) || overlap else cursor.ambiguousPrompt
                cursor = cursor.copy(through = maxOf(cursor.through, row.rowId), ownPrompt = nextOwn,
                    pending = exceptions, ambiguousPrompt = nextAmbiguous,
                    awaitingFinal = if (nextUser) true else if (closesBoundary) false else cursor.awaitingFinal,
                    ambiguousPending = uncertain, userBoundary = if (nextUser) row.rowId else cursor.userBoundary,
                    pendingBoundaries = boundaries, overlapPrompt = overlap, hardAmbiguousPending = hard)
            }
            result += Entry(row, kind, cursor)
        }
        return result
    }

    companion object { private const val MAX_PENDING = 128 }
}

/** Durable pending custody, with an exact device recorded before an external offer. */
data class RoutingAlertDelivery(val row: HistoryMessage, val offeredOwner: OutputOwner? = null,
                                val offeredMode: ProactiveDeliveryMode? = null,
                                val notificationAttempt: String? = null,
                                val audioOffered: Boolean = offeredMode == ProactiveDeliveryMode.TTS || offeredMode == ProactiveDeliveryMode.LIVE,
                                val audioAttempt: String? = null,
                                val watchNotificationSends: Int = 0,
                                val watchNotificationRetryAt: Long = 0) {
    fun watchNotificationReady(now: Long): Boolean =
        watchNotificationSends < MAX_WATCH_NOTIFICATION_SENDS && now >= watchNotificationRetryAt

    companion object {
        const val MAX_WATCH_NOTIFICATION_SENDS = 3
        const val WATCH_NOTIFICATION_BACKOFF_MS = 5_000L
    }
}

/** One durable window for this installation. Frontier and pending reservation commit together. */
class RoutingAlertState(private val store: KeyValueStore) {
    private data class Saved(val scope: String, val until: Long, val router: String?, val cursor: RoutingAlertCursor?, val owner: OutputOwner?, val deliveries: List<RoutingAlertDelivery> = emptyList(), val revision: Long = -1)
    private var clearPending = false
    private var saved = read()

    private fun read(): Saved? = runCatching {
        val json = JSONObject(store.getString(KEY) ?: return@runCatching null)
        val router = json.optString("router").takeIf { it.isNotEmpty() }
        val cursor = router?.let {
            val pending = json.optJSONArray("pending") ?: JSONArray()
            RoutingAlertCursor(json.getLong("through"), json.getBoolean("own"),
                (0 until minOf(pending.length(), 128)).associate { i ->
                    val pair = pending.getJSONArray(i)
                    pair.getLong(0) to pair.getBoolean(1)
                }, json.optBoolean("ambiguous", true), json.optBoolean("awaiting"),
                (0 until pending.length()).mapNotNull { i -> pending.getJSONArray(i).let {
                    if (it.optBoolean(2)) it.getLong(0) else null
                } }.toSet(), json.optLong("boundary", -1).takeIf { it > 0 },
                (0 until pending.length()).mapNotNull { i -> pending.getJSONArray(i).let { pair ->
                    pair.optLong(3, -1).takeIf { it > 0 }?.let { pair.getLong(0) to it }
                } }.toMap(), json.optLong("baseline", 0), json.optBoolean("overlap", json.optBoolean("ambiguous", true)),
                (0 until pending.length()).mapNotNull { i -> pending.getJSONArray(i).let {
                    if (it.optBoolean(4, it.optBoolean(2))) it.getLong(0) else null
                } }.toSet())
        }
        Saved(json.getString("scope"), json.getLong("until"), router, cursor,
            VoiceOrigin.values().firstOrNull { it.name == json.optString("device") }?.let {
                OutputOwner(it, json.optString("watch").takeIf(String::isNotEmpty))
            }, json.optJSONArray("deliveries")?.let { array ->
                (0 until minOf(array.length(), MAX_DELIVERIES)).map { i ->
                    val record = array.getJSONObject(i)
                    RoutingAlertDelivery(HistoryMessage(record.getLong("row"), "assistant", record.getString("text"), 0.0,
                        messageUid = record.optString("uid"), finishReason = "stop"),
                        VoiceOrigin.values().firstOrNull { it.name == record.optString("device") }?.let {
                            OutputOwner(it, record.optString("watch").takeIf(String::isNotEmpty))
                        }, ProactiveDeliveryMode.values().firstOrNull { it.name == record.optString("mode") },
                        record.optString("attempt").takeIf(String::isNotBlank),
                        record.optBoolean("audio", record.optString("mode") in setOf("TTS", "LIVE")),
                        record.optString("audio_attempt").takeIf(String::isNotBlank),
                        record.optInt("watch_notification_sends").coerceAtLeast(0),
                        record.optLong("watch_notification_retry_at"))
                }
            }.orEmpty(), json.optLong("revision", -1))
    }.getOrNull()

    private fun write(value: Saved?): Boolean {
        val encoded = value?.let {
            JSONObject().put("scope", it.scope).put("until", it.until).put("revision", it.revision).put("router", it.router.orEmpty()).apply {
                it.owner?.let { owner -> put("device", owner.device.name).put("watch", owner.watchFingerprint.orEmpty()) }
                put("deliveries", JSONArray(it.deliveries.map { delivery ->
                    JSONObject().put("row", delivery.row.rowId).put("text", delivery.row.text).put("uid", delivery.row.messageUid)
                        .put("device", delivery.offeredOwner?.device?.name.orEmpty())
                        .put("watch", delivery.offeredOwner?.watchFingerprint.orEmpty())
                        .put("mode", delivery.offeredMode?.name.orEmpty())
                        .put("attempt", delivery.notificationAttempt.orEmpty()).put("audio", delivery.audioOffered)
                        .put("audio_attempt", delivery.audioAttempt.orEmpty())
                        .put("watch_notification_sends", delivery.watchNotificationSends)
                        .put("watch_notification_retry_at", delivery.watchNotificationRetryAt)
                }))
                it.cursor?.let { cursor ->
                    put("through", cursor.through).put("own", cursor.ownPrompt)
                    put("ambiguous", cursor.ambiguousPrompt).put("awaiting", cursor.awaitingFinal)
                    put("boundary", cursor.userBoundary ?: -1).put("baseline", cursor.baselineThrough).put("overlap", cursor.overlapPrompt)
                    put("pending", JSONArray(cursor.pending.map { (row, own) ->
                        JSONArray(listOf(row, own, row in cursor.ambiguousPending, cursor.pendingBoundaries[row] ?: -1, row in cursor.hardAmbiguousPending))
                    }))
                }
            }.toString()
        }.orEmpty()
        val ok = runCatching { store.commitString(KEY, encoded) }.getOrDefault(false)
        if (ok) saved = value
        return ok
    }

    @Synchronized fun accept(scope: String, now: Long, window: Long, owner: OutputOwner? = null,
                             retainCursor: Boolean = saved?.let { now < it.until } == true, revision: Long = -1): Boolean {
        if (!retryClear()) return false
        val previous = saved?.takeIf { it.scope == scope }
        if (revision >= 0 && previous != null && previous.revision >= revision) return true
        return write(Saved(scope, now + window, previous?.router, previous?.cursor?.takeIf { retainCursor },
            owner, previous?.deliveries.orEmpty(), revision))
    }

    @Synchronized fun active(scope: String?, now: Long): Boolean =
        !clearPending && scope != null && saved?.let { it.scope == scope && now < it.until } == true

    @Synchronized fun router(scope: String): String? = saved?.takeIf { !clearPending && it.scope == scope }?.router

    @Synchronized fun revokeRouter(scope: String, router: String): Boolean {
        val old = saved?.takeIf { !clearPending && it.scope == scope && it.router == router } ?: return false
        return write(old.copy(router = null, cursor = null, deliveries = emptyList()))
    }

    @Synchronized fun hasPending(scope: String): Boolean =
        saved?.takeIf { !clearPending && it.scope == scope }?.deliveries?.isNotEmpty() == true

    @Synchronized fun owner(scope: String?): OutputOwner? = saved?.takeIf { !clearPending && it.scope == scope }?.owner

    @Synchronized fun revision(scope: String?): Long = saved?.takeIf { !clearPending && it.scope == scope }?.revision ?: -1

    @Synchronized fun until(scope: String?): Long = saved?.takeIf { !clearPending && it.scope == scope }?.until ?: 0

    @Synchronized fun cursor(scope: String, router: String): RoutingAlertCursor? =
        saved?.takeIf { !clearPending && it.scope == scope && it.router == router }?.cursor

    @Synchronized fun baseline(scope: String, router: String, through: Long, own: Boolean,
                               ambiguous: Boolean = false, awaiting: Boolean = false, context: RoutingAlertCursor? = null): Boolean {
        val old = saved?.takeIf { !clearPending && it.scope == scope } ?: return false
        if (old.router == router && old.cursor != null) return true
        return write(old.copy(router = router, cursor = (context ?: RoutingAlertCursor(through, own, ambiguousPrompt = ambiguous, awaitingFinal = awaiting)).copy(through = through, baselineThrough = through), deliveries = old.deliveries.takeIf { old.router == router }.orEmpty()))
    }

    @Synchronized fun advance(scope: String, router: String, cursor: RoutingAlertCursor, actual: HistoryMessage? = null): Boolean {
        val old = saved?.takeIf { !clearPending && it.scope == scope && it.router == router } ?: return false
        if (cursor.through < (old.cursor?.through ?: 0)) return false
        val deliveries = if (actual == null || old.deliveries.any { it.row.rowId == actual.rowId }) old.deliveries
            else {
                if (old.deliveries.size >= MAX_DELIVERIES) return false
                (old.deliveries + RoutingAlertDelivery(actual)).sortedBy { it.row.rowId }
            }
        return write(old.copy(cursor = cursor, deliveries = deliveries))
    }

    @Synchronized fun pending(scope: String, router: String): List<RoutingAlertDelivery> =
        saved?.takeIf { !clearPending && it.scope == scope && it.router == router }?.deliveries.orEmpty()

    @Synchronized fun offer(scope: String, router: String, row: Long, owner: OutputOwner, mode: ProactiveDeliveryMode, notificationAttempt: String? = null, audioAttempt: String? = null,
                            watchNotificationNow: Long? = null): Boolean {
        val old = saved?.takeIf { !clearPending && it.scope == scope && it.router == router } ?: return false
        val delivery = old.deliveries.firstOrNull { it.row.rowId == row } ?: return false
        if (delivery.offeredOwner != null && delivery.offeredOwner != owner) return false
        if (audioAttempt != null && delivery.audioOffered && delivery.audioAttempt != audioAttempt) return false
        if (delivery.notificationAttempt != null && notificationAttempt != null && delivery.notificationAttempt != notificationAttempt) return false
        if (watchNotificationNow != null && (owner.device != VoiceOrigin.WATCH || notificationAttempt == null ||
                !delivery.watchNotificationReady(watchNotificationNow))) return false
        if (watchNotificationNow == null && delivery.offeredOwner != null && (notificationAttempt == null || delivery.notificationAttempt == notificationAttempt)) return true
        return write(old.copy(deliveries = old.deliveries.map {
            if (it.row.rowId == row) it.copy(offeredOwner = owner, offeredMode = it.offeredMode ?: mode,
                notificationAttempt = notificationAttempt ?: it.notificationAttempt,
                audioAttempt = audioAttempt ?: it.audioAttempt,
                audioOffered = it.audioOffered || (notificationAttempt == null && mode in setOf(ProactiveDeliveryMode.TTS, ProactiveDeliveryMode.LIVE)),
                watchNotificationSends = it.watchNotificationSends + if (watchNotificationNow != null) 1 else 0,
                watchNotificationRetryAt = watchNotificationNow?.let { now ->
                    now + (RoutingAlertDelivery.WATCH_NOTIFICATION_BACKOFF_MS shl it.watchNotificationSends)
                } ?: it.watchNotificationRetryAt)
            else it
        }))
    }

    @Synchronized fun releaseOffer(scope: String, router: String, row: Long, owner: OutputOwner, refusedAttempt: String? = null): Boolean {
        val old = saved?.takeIf { !clearPending && it.scope == scope && it.router == router } ?: return false
        val delivery = old.deliveries.firstOrNull { it.row.rowId == row && it.offeredOwner == owner } ?: return false
        if (refusedAttempt != null && (delivery.notificationAttempt != refusedAttempt || delivery.audioOffered)) return false
        return write(old.copy(deliveries = old.deliveries.map {
            if (it.row.rowId == row) it.copy(offeredOwner = null, offeredMode = null, notificationAttempt = null, audioOffered = false, audioAttempt = null) else it
        }))
    }

    @Synchronized fun releaseAudioOffer(scope: String, router: String, row: Long, owner: OutputOwner, attempt: String): Boolean {
        val delivery = pending(scope, router).firstOrNull { it.row.rowId == row && it.offeredOwner == owner } ?: return false
        if (!delivery.audioOffered || delivery.audioAttempt != attempt || delivery.notificationAttempt != null) return false
        return releaseOffer(scope, router, row, owner)
    }

    @Synchronized fun refuseNotification(scope: String, router: String, row: Long, owner: OutputOwner, attempt: String): Boolean {
        val old = saved?.takeIf { !clearPending && it.scope == scope && it.router == router } ?: return false
        val delivery = old.deliveries.firstOrNull {
            it.row.rowId == row && it.offeredOwner == owner && it.notificationAttempt == attempt
        } ?: return false
        if (!delivery.audioOffered) return releaseOffer(scope, router, row, owner, attempt)
        return write(old.copy(deliveries = old.deliveries.map {
            if (it.row.rowId == row) it.copy(notificationAttempt = null) else it
        }))
    }

    @Synchronized fun settle(scope: String, router: String, row: Long): Boolean {
        val old = saved?.takeIf { !clearPending && it.scope == scope && it.router == router } ?: return false
        return write(old.copy(deliveries = old.deliveries.filterNot { it.row.rowId == row }))
    }

    @Synchronized fun retryClear(): Boolean {
        if (!clearPending) return true
        val previous = saved
        // Retain only the applied acceptance revision. The input record may have
        // committed before revocation; it must not reactivate an explicitly ended window.
        if (!write(previous?.copy(until = 0, router = null, cursor = null, owner = null, deliveries = emptyList()))) return false
        clearPending = false
        return true
    }

    @Synchronized fun invalidate(scope: String? = null) {
        if (scope != null && saved?.scope != scope) return
        clearPending = true
    }
    @Synchronized fun clear(scope: String? = null) {
        invalidate(scope)
        retryClear()
    }
    companion object { private const val KEY = "routing_alert_window_v1"; const val MAX_DELIVERIES = 128 }
}
