package com.rumi.hermesvoice.phone.live

import android.os.SystemClock
import android.util.Log
import com.rumi.hermesvoice.core.VoiceOrigin
import com.rumi.hermesvoice.core.wake.wakeDiagnosticTag

/** Correlates synchronous start checkpoints, including nested calls, on the calling thread only. */
internal object LiveStartTiming {
    private class Trace(val origin: VoiceOrigin, val claimTag: String)
    private val current = ThreadLocal<Trace>()

    fun <T> trace(origin: VoiceOrigin, claimId: String?, block: () -> T): T {
        val previous = current.get()
        current.set(Trace(origin, wakeDiagnosticTag(claimId)))
        return try { block() } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    fun after(step: String) {
        val trace = current.get() ?: return
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        Log.i(PHONE_LIVE_TAG, "wake timing start step=$step origin=${trace.origin} claim_tag=${trace.claimTag} " +
            "elapsed_ms=$elapsed wall_ms=$wall")
    }
}
