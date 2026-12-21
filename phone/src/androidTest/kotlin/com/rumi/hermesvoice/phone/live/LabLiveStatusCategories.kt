package com.rumi.hermesvoice.phone.live

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Lab-owned observation of fixed status categories. No status text is retained. */
internal class LabLiveStatusCategories {
    private val firstMs = linkedMapOf<String, Long>()
    private var collector: Job? = null
    @Volatile private var failed = false

    fun start(state: StateFlow<PhoneLiveState>) {
        if (collector != null) return
        runCatching {
            // Observe the initial value and resume on publication, including brief terminal
            // statuses. This independent job is cancelled by the lab's finally, without joining.
            collector = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    state.collect { observe(it.status) }
                } catch (_: CancellationException) {
                    // Normal end of observation.
                } catch (_: Throwable) {
                    failed = true
                }
            }
        }.onFailure { failed = true }
    }

    @Synchronized
    private fun observe(status: String) {
        val category = when {
            "Live catalog/current input exceeds context budget" in status -> "budget"
            "Live context contains invalid text" in status -> "invalid_text"
            "Live conversation catalog is incomplete" in status -> "catalog_incomplete"
            "Live conversation catalog could not be verified" in status -> "catalog_unverified"
            "the selected chat could not be verified" in status -> "selected_unverified"
            status.isEmpty() -> "empty"
            else -> "other_nonempty"
        }
        if (category !in firstMs && firstMs.size < 8) firstMs[category] = SystemClock.elapsedRealtime()
    }

    /** Both arrays use the same insertion order. Supply the report's elapsed-time origin. */
    @Synchronized
    fun appendTo(report: JSONObject, originMs: Long = 0L) {
        runCatching {
            report.put("live_status_categories", JSONArray(firstMs.keys.toList()))
                .put("live_status_first_ms", JSONArray(firstMs.values.map { it - originMs }))
            if (failed || firstMs.isEmpty()) report.put("live_status_categories_error", "observation_failed")
        }.onFailure {
            runCatching { report.put("live_status_categories_error", "observation_failed") }
        }
    }

    fun stop() {
        runCatching { collector?.cancel() }.onFailure { failed = true }
        collector = null
    }
}
