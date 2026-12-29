package com.rumi.hermesvoice.core.headset

/**
 * Reports whether speech is bound to an external Phone output on the first [refresh] and whenever that
 * state changes. The platform callback is held while "Use headset" is on or an external output is selected.
 * [close] releases it. No polling or service is needed.
 */
class PrivateAudioMonitor(private val policy: HeadsetPolicy, private val onChange: (Boolean) -> Unit) : AutoCloseable {
    private val lock = Any()
    private var watch: AutoCloseable? = null
    private var last: Boolean? = null
    private var closed = false

    /** Applies the setting as it is now (start or stop watching the devices) and reports the private state if it changed. */
    fun refresh() {
        val release: AutoCloseable?
        synchronized(lock) {
            if (closed) return
            val watchDevices = policy.enabled || policy.choice().requiresExternal
            release = if (!watchDevices) watch.also { watch = null } else null
            if (watchDevices && watch == null) watch = policy.watch(::evaluate)
        }
        release?.close()
        evaluate()
    }

    private fun evaluate() {
        val now = policy.route().privateEndpoint != null
        synchronized(lock) {
            if (closed || last == now) return
            last = now
        }
        onChange(now)
    }

    override fun close() {
        val release = synchronized(lock) {
            closed = true
            watch.also { watch = null }
        }
        release?.close()
    }
}
