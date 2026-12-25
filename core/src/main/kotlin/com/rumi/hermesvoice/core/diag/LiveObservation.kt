package com.rumi.hermesvoice.core.diag

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout

/** Phone LIVE_SETUP_FAILED.n = id for setup waits, or Watch step for a forwarded refusal.
 * Catalogue retains its existing page count and step duration. Watch retains its existing step numbers.
 * Other ms values are time since Talk. Field history always carries the bound separately.
 */
enum class LiveBound(val id: Int) {
    NONE(0), CONNECT(10001), ICE_GATHER(10002), SESSION_STARTED(10003), INPUT_COMMUNICATION(10004),
    INPUT_ROUTE(10005), AUDIO_CHANNEL(10006), RELAY_CONNECT(10007), DIRECT_CONNECT(10008),
    WATCH_ANSWER(10009), HEARTBEAT(10010), CONTROL_LEASE(10011), WATCH_ADMISSION(10012),
    CHANNEL_OPEN(10013), CHANNEL_STREAMS(10014), SETUP_DEADLINE(10015), PROVIDER_IO(10016),
    INPUT_HOLD(10017), INPUT_ADMISSION(10018), INPUT_STOP(10019), WATCH_OPEN(10020),
    PHONE_ADMISSION(10021), WATCH_SELECTION(10022);
    val wire get() = name.lowercase()
}

/** Use the original coroutine timer and exception. A parent timeout must not be labelled as the inner wait. */
suspend fun <T> liveWait(bound: LiveBound, ms: Long, block: suspend CoroutineScope.() -> T): T {
    try {
        return withTimeout(ms, block)
    } catch (error: TimeoutCancellationException) {
        val context = currentCoroutineContext()
        if (context.isActive) context[DiagTrace]?.let { if (it.expired == LiveBound.NONE) it.expired = bound }
        throw error
    }
}

/** Captured per call, including by the native peer and OkHttp callbacks. No call or session identifier. */
class LiveObservation(private val origin: DiagOrigin, private val start: Long, private val now: () -> Long) {
    @Volatile private var httpStatus: Int? = null
    fun elapsed() = (now() - start).coerceAtLeast(0)
    fun event(name: String, vararg fields: Pair<String, Any?>, error: Throwable? = null) {
        FieldTrace.current?.event(name, "origin" to origin.wire, "ms" to elapsed(), *fields, error = error)
    }
    fun stage(stage: DiagStage, step: Int? = null) = event("live_step", "stage" to stage.wire, "step" to step)
    fun milestone(word: String, status: Int? = null) {
        if (word == "post_response") httpStatus = status
        event("live_step", "milestone" to word, "status" to status)
    }
    fun failed(stage: DiagStage, bound: LiveBound, result: DiagClassified, error: Throwable? = null,
               step: Int? = null, pages: Int? = null) {
        event("live_setup_failed", "stage" to stage.wire, "bound" to bound.wire, "step" to step,
            "pages" to pages, "fail" to result.fail.wire, "cause" to result.cause.wire, "status" to (result.status ?: httpStatus),
            "transport" to FieldTrace.current?.transport, error = error)
    }
}
