package com.rumi.hermesvoice.phone.live

import java.util.concurrent.atomic.AtomicBoolean

/** Shared by the recorder and private player of one Phone call. Never accept free-form details. */
internal class PhoneMediaFailure(private val emit: (String) -> Unit) {
    enum class Reason {
        FORMAT, SCOPE, PERMISSION, INPUT_MISSING_PRE, INPUT_DIFFERENT_PRE,
        INPUT_MISSING_POST, INPUT_DIFFERENT_POST, INPUT_OPEN, INPUT_CHECK, INPUT_RELEASE,
        READ_ERROR, READ_SHORT, OUTPUT_POLICY, OUTPUT_REFUSED, OUTPUT_ROUTING,
        OUTPUT_DEVICE_REMOVED, OUTPUT_NOISY, OUTPUT_PROBE_LIMIT
    }
    private val reported = AtomicBoolean()
    fun report(reason: Reason, count: Int? = null) {
        publish(reason, if (count == null) "" else " count=$count")
    }
    fun format(format: Int, channels: Int, rate: Int, capacity: Int) {
        publish(Reason.FORMAT, " format=$format channels=$channels rate=$rate capacity=$capacity")
    }
    private fun publish(reason: Reason, detail: String) {
        if (reported.compareAndSet(false, true)) runCatching { emit("stage=PHONE_MEDIA reason=$reason$detail") }
    }
}
