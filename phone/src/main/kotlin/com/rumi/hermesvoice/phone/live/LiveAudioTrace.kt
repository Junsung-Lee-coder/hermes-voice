package com.rumi.hermesvoice.phone.live

import com.rumi.hermesvoice.core.diag.DiagCode
import com.rumi.hermesvoice.core.diag.DiagConn
import com.rumi.hermesvoice.core.diag.DiagFail
import com.rumi.hermesvoice.core.diag.DiagLog
import com.rumi.hermesvoice.core.diag.DiagOrigin
import com.rumi.hermesvoice.core.diag.DiagStage

/**
 * One Phone Live call's content-free audio route/focus attribution, written to the existing diagnostics ring and so kept by its private
 * journal and its export ([DiagCode.LIVE_AUDIO_STEP], [DiagCode.LIVE_AUDIO_SIGNAL], [DiagCode.LIVE_AUDIO_END]): fixed numbers, the raw
 * platform focus-change code, the call's coarse [phase] and the time since its Talk. Each step is kept once per call, an identical signal
 * once and at most [MAX_SIGNALS] signals, the end once; nothing is recorded per frame. Recording never throws into its caller and does no
 * I/O on the caller's thread (the journal writes on its own), so a failure here never delays or prevents the call's teardown.
 */
internal class LiveAudioTrace(private val log: DiagLog, private val origin: DiagOrigin, private val talkAtMs: Long, private val now: () -> Long) {
    /** [DiagCode.LIVE_AUDIO_STEP]'s n is the ordinal: append only. */
    enum class Step { ROUTE_FOCUS_GRANTED, ROUTE_FOCUS_REFUSED, OUTPUT_SHARED_FOCUS, OUTPUT_OWN_FOCUS_GRANTED, OUTPUT_OWN_FOCUS_REFUSED,
        MEDIA_SILENCED, OUTPUT_OWN_FOCUS_ABANDONED, OUTPUT_RELEASED_SHARED_FOCUS, ROUTE_FOCUS_ABANDONED }
    /** [DiagCode.LIVE_AUDIO_SIGNAL]'s n and [DiagCode.LIVE_AUDIO_END]'s first cause are the ordinal: append only. */
    enum class Signal { ROUTE_FOCUS, ROUTE_DEVICES, ROUTE_NOISY, ROUTE_COMMUNICATION_DEVICE, OUTPUT_FOCUS, OUTPUT_ROUTING,
        OUTPUT_DEVICE_REMOVED, OUTPUT_NOISY, OUTPUT_PROBE_LIMIT, OUTPUT_REFUSED }
    /** [DiagStage.LIVE_ROUTE] while the call sets up, [DiagStage.LIVE_START] once the provider started, [DiagStage.PLAYBACK] once its
     *  first frame reached the private output. */
    @Volatile var phase: DiagStage = DiagStage.LIVE_ROUTE
    private var steps = 0
    private val seen = HashSet<Int>()
    private var first: Signal? = null
    private var firstCode: Int? = null
    private var firstPhase: DiagStage? = null
    private var ended = false

    @Synchronized fun step(step: Step) {
        val bit = 1 shl step.ordinal
        if ((steps and bit) != 0) return
        steps = steps or bit
        if (step == Step.OUTPUT_SHARED_FOCUS || step == Step.OUTPUT_OWN_FOCUS_GRANTED) phase = DiagStage.PLAYBACK
        record(DiagCode.LIVE_AUDIO_STEP, step.ordinal, null, null, phase)
    }

    /** One callback or refusal an owner of this call's audio received. [active]: that owner was still open, so it acts on a [loss] for
     *  this call (the first such is the call's first accepted cause); otherwise it is recorded as stale and ignored. A gain is recorded with
     *  its code and never acted on. */
    @Synchronized fun signal(signal: Signal, code: Int? = null, active: Boolean, loss: Boolean = true) {
        val raw = code?.takeIf { it in FOCUS_CODES }
        if (active && loss && first == null) { first = signal; firstCode = raw; firstPhase = phase }
        val key = (signal.ordinal * 16 + (raw?.plus(8) ?: 0)) * 2 + (if (active) 0 else 1)
        if (key in seen || seen.size >= MAX_SIGNALS) return
        seen += key
        record(DiagCode.LIVE_AUDIO_SIGNAL, signal.ordinal, raw, if (active) null else DiagFail.STALE, phase)
    }

    /** The call's end, once: after its media were silenced and its route closed. */
    @Synchronized fun ended() {
        if (ended) return
        ended = true
        record(DiagCode.LIVE_AUDIO_END, first?.ordinal ?: NONE, firstCode, null, firstPhase ?: phase)
    }

    private fun record(code: DiagCode, n: Int, status: Int?, fail: DiagFail?, stage: DiagStage) {
        try {
            // A stale record names its connectivity as unknown rather than sampling it: no platform query from an audio callback.
            log.record(code, origin, n = n, ms = (now() - talkAtMs).coerceAtLeast(0), fail = fail, stage = stage, status = status,
                conn = if (fail != null) DiagConn.UNKNOWN else null)
        } catch (_: Exception) {
        }
    }

    companion object {
        /** [DiagCode.LIVE_AUDIO_END]'s n when the call accepted no audio loss. */
        const val NONE = 10
        const val MAX_SIGNALS = 8
        /** The focus changes a listener is given: AUDIOFOCUS_GAIN, _LOSS, _LOSS_TRANSIENT, _LOSS_TRANSIENT_CAN_DUCK. Any other value is not kept. */
        val FOCUS_CODES = setOf(1, -1, -2, -3)
    }
}
