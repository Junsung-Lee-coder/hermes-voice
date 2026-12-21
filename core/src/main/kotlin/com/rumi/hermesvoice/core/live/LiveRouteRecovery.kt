package com.rumi.hermesvoice.core.live

/** Main-thread recovery for an open Live route. [reassert] reports whether it requested the device. */
class LiveRouteRecovery(
    private val now: () -> Long,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val status: () -> Status,
    private val reassert: () -> Boolean,
    private val pause: (Boolean) -> Unit,
    private val report: (Event, Action) -> Unit,
    initialRequestAt: Long? = null
) {
    enum class Status { READY, MOVED, REMOVED, POLICY_CHANGED }
    enum class Event(val label: String) { COMM_MOVED("comm_moved"), DEVICES("devices"), NOISY("noisy"), REMOVED("removed") }
    enum class Action(val label: String) { REASSERT("reassert"), RESUMED("resumed"), IGNORED("ignored"), ENDED("ended") }

    private var since: Long? = null
    private var lastRequestAt = initialRequestAt
    private var cause = Event.DEVICES
    private var stopped = false
    private var checking = false
    private val retry = Runnable { check(cause, fromTimer = true) }

    fun check(event: Event, knownStatus: Status? = null) = check(event, fromTimer = false, knownStatus = knownStatus)

    private fun check(event: Event, fromTimer: Boolean, knownStatus: Status? = null) {
        if (stopped || checking) return
        checking = true
        try {
            val time = now()
            val start = since
            if (event == Event.NOISY && !fromTimer) {
                if (start == null) {
                    startOutage(event, time)
                    if (!stopped) retryAt(time + CONVERGENCE_WAIT_MS)
                }
                if (!stopped) report(event, Action.IGNORED)
                return
            }
            val state = knownStatus ?: status()
            if (state == Status.POLICY_CHANGED || (start != null && time - start >= RECOVERY_MS)) {
                stop()
                report(if (state == Status.POLICY_CHANGED) event else cause, Action.ENDED)
                return
            }
            if (start != null && cause == Event.NOISY && time - start < CONVERGENCE_WAIT_MS) {
                report(event, Action.IGNORED)
                return
            }
            if (state == Status.READY) {
                if (start == null) report(event, Action.IGNORED) else resume(event)
                return
            }
            if (start == null) {
                startOutage(event, time)
                if (stopped) return
            }
            val requestDue = lastRequestAt?.plus(CONVERGENCE_WAIT_MS)
            var nextCheckAt = time + CONVERGENCE_WAIT_MS
            if (state == Status.MOVED && requestDue != null && time < requestDue) {
                nextCheckAt = requestDue
                if (!fromTimer) report(event, Action.IGNORED)
            } else if (state == Status.MOVED && reassert()) {
                val requestedAt = now()
                lastRequestAt = requestedAt
                if (stopped) return
                // Even if readback converged synchronously, the observer sees both edges.
                if (status() == Status.READY) {
                    resume(event)
                    return
                }
                report(event, Action.REASSERT)
                nextCheckAt = requestedAt + CONVERGENCE_WAIT_MS
            } else if (!fromTimer) report(event, Action.IGNORED)
            retryAt(minOf(nextCheckAt, (start ?: time) + RECOVERY_MS))
        } finally {
            checking = false
        }
    }

    private fun startOutage(event: Event, time: Long) {
        since = time
        cause = event
        pause(true)
    }

    private fun retryAt(time: Long) {
        cancel(retry)
        schedule(retry, (time - now()).coerceAtLeast(0))
    }

    private fun resume(kind: Event) {
        since = null
        cancel(retry)
        report(kind, Action.RESUMED)
        pause(false)
    }

    fun stop() {
        stopped = true
        since = null
        cancel(retry)
    }

    companion object {
        const val RECOVERY_MS = 10_000L
        const val CONVERGENCE_WAIT_MS = 3_000L
    }
}
