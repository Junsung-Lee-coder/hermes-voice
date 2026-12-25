package com.rumi.hermesvoice.core.live

/** Monotonic dialogue idle policy with bounded holds and an absolute cost cap. */
class LiveLifetime(private val started: Long, private var idleMs: Long = 10_000, private val capMs: Long = ABSOLUTE_CAP_MS, waitingForConnection: Boolean = false) {
    companion object {
        const val ABSOLUTE_CAP_MS = 1_800_000L
        const val CONNECT_MS = 180_000L
        const val ICE_MS = 30_000L
        const val WAKE_SEED_WINDOW_MS = 150_000L
        const val REPORT_OUTPUT_GRACE_MS = 5_000L
        /** The most a call reopened for a reply may outlast its idle grace, in all, while it reads history down to that reply. */
        const val HISTORY_SCAN_WINDOW_MS = 30_000L
    }

    private var lastDialogue = started
    private var wakeIdleUntil: Long? = null
    private var resultIdleUntil = Long.MIN_VALUE
    private var reportIdleUntil = Long.MIN_VALUE
    private var scanUntil: Long? = null
    private var scanning = false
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
    /** A reopened call is still reading down to the reply it was opened for. One window per call, fixed at the first hold.
     *  True when this began a hold, so the device that hosts the media can be told once. */
    @Synchronized fun holdScanIdle(now: Long): Boolean {
        if (scanUntil == null) scanUntil = now + HISTORY_SCAN_WINDOW_MS
        if (scanning) return false
        scanning = true
        return true
    }
    /** The reader arrived inside the window: the reply gets the ordinary idle grace to be offered. Without a hold this does nothing.
     *  True when this ended a hold. */
    @Synchronized fun releaseScanIdle(now: Long): Boolean {
        if (!scanning) return false
        // Decided while the hold still counts: a long read must not end the call in the instant it arrives.
        if (expired(now) == null && now < scanUntil!!) lastDialogue = maxOf(lastDialogue, now)
        scanning = false
        return true
    }
    /** Something waiting since [since] has used half the idle grace, or that little is left before idle or the cap. A check is never activity. */
    @Synchronized fun runningOut(now: Long, since: Long): Boolean {
        val half = idleMs / 2
        return now - since >= half || now - lastDialogue >= half || now - started >= capMs - half
    }
    @Synchronized fun expired(now: Long): String? {
        if (ended == null) ended = when {
            now - started >= capMs -> "cap"
            connected && now >= maxOf(wakeIdleUntil ?: Long.MIN_VALUE, resultIdleUntil, reportIdleUntil,
                if (scanning) scanUntil!! else Long.MIN_VALUE) && now - lastDialogue >= idleMs -> "idle"
            else -> null
        }
        return ended
    }
}
