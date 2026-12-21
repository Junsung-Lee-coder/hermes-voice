package com.rumi.hermesvoice.core.live

/** Monotonic dialogue idle policy with bounded holds and an absolute cost cap. */
class LiveLifetime(private val started: Long, private var idleMs: Long = 10_000, private val capMs: Long = ABSOLUTE_CAP_MS, waitingForConnection: Boolean = false) {
    companion object {
        const val ABSOLUTE_CAP_MS = 1_800_000L
        const val CONNECT_MS = 180_000L
        const val ICE_MS = 30_000L
        const val WAKE_SEED_WINDOW_MS = 150_000L
        const val REPORT_OUTPUT_GRACE_MS = 5_000L
    }

    private var lastDialogue = started
    private var wakeIdleUntil: Long? = null
    private var resultIdleUntil = Long.MIN_VALUE
    private var reportIdleUntil = Long.MIN_VALUE
    private var ended: String? = null
    private var connected = !waitingForConnection
    @Synchronized fun connected(now: Long) {
        if (!connected && ended == null) { connected = true; lastDialogue = maxOf(started, now) }
    }
    init { require(idleMs > 0 && capMs >= idleMs) }
    @Synchronized fun grace(seconds: Int) { require(seconds in 1..60); idleMs = seconds * 1000L }
    @Synchronized fun dialogue(now: Long) { if (expired(now) == null && now >= lastDialogue) lastDialogue = now }
    /** A text wake has a bounded window to classify the request and play its outcome. The absolute cap still applies. */
    @Synchronized fun holdWakeIdle(now: Long) { if (wakeIdleUntil == null) wakeIdleUntil = now + WAKE_SEED_WINDOW_MS }
    @Synchronized fun releaseWakeIdle(now: Long) {
        if (wakeIdleUntil == null) return
        wakeIdleUntil = null
        lastDialogue = maxOf(lastDialogue, now)
    }
    /** Let an in-flight Live result reach its bounded speech decision without counting it as dialogue. */
    @Synchronized fun holdResultIdle(until: Long) { resultIdleUntil = maxOf(resultIdleUntil, until) }
    /** The delayed report's own bounded retry deadline, independent of delegation holds. */
    @Synchronized fun holdReportIdle(until: Long) { reportIdleUntil = maxOf(reportIdleUntil, until) }
    @Synchronized fun releaseReportIdle() { reportIdleUntil = Long.MIN_VALUE }
    /** Something waiting since [since] has used half the idle grace, or that little is left before idle or the cap. A check is never activity. */
    @Synchronized fun runningOut(now: Long, since: Long): Boolean {
        val half = idleMs / 2
        return now - since >= half || now - lastDialogue >= half || now - started >= capMs - half
    }
    @Synchronized fun expired(now: Long): String? {
        if (ended == null) ended = when {
            now - started >= capMs -> "cap"
            connected && now >= maxOf(wakeIdleUntil ?: Long.MIN_VALUE, resultIdleUntil, reportIdleUntil) && now - lastDialogue >= idleMs -> "idle"
            else -> null
        }
        return ended
    }
}
