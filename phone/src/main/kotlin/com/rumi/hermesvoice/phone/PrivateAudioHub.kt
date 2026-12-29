package com.rumi.hermesvoice.phone

import com.rumi.hermesvoice.core.diag.FieldTrace
import android.util.Log
import com.rumi.hermesvoice.core.headset.HeadsetPolicy
import com.rumi.hermesvoice.core.headset.PrivateAudioMonitor
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.core.watchlink.PrivateAudioLedger
import com.rumi.hermesvoice.core.watchlink.PrivateAudioReceipt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Keeps the core and the Watch informed when a headset or another external Phone output takes speech.
 * [PrivateAudioMonitor] observes device changes while needed. Each report reaches the core immediately
 * and each privacy change is saved and published as a revisioned Watch settings snapshot.
 * Local privacy takes effect even when an unreachable Watch leaves a receipt pending in [ledger].
 */
class PrivateAudioHub(
    private val settings: AppSettings,
    private val policy: HeadsetPolicy,
    private val scope: CoroutineScope,
    private val publish: suspend (WatchSettings) -> Unit,
    private val onCore: (Boolean) -> Unit,
) : AutoCloseable {
    val ledger = PrivateAudioLedger()
    private val reportLock = Any()
    private var reportGeneration = 0L
    private val monitor = PrivateAudioMonitor(policy) { report() }

    /** Applies the setting as it is now and reports the private state if it changed (call at start and after each toggle). */
    fun refresh() {
        FieldTrace.current?.event("use_headset", "value" to settings.useHeadset)
        monitor.refresh()
    }

    /** The Watch's receipt of a snapshot; true only when it confirms the current private snapshot. */
    fun onReceipt(bytes: ByteArray): Boolean {
        val receipt = PrivateAudioReceipt.parse(bytes) ?: return false
        return ledger.received(receipt).also { confirmed ->
            FieldTrace.current?.event("private_receipt", "value" to receipt.suppressed, "revision" to receipt.revision, "confirmed" to confirmed)
        }
    }

    override fun close() = monitor.close()

    private fun report(): Unit = synchronized(reportLock) {
        // Read the actual local output again: a queued older device report is not current authority.
        val active = policy.route().privateEndpoint != null
        val generation = ++reportGeneration
        FieldTrace.current?.event("private_output", "value" to active)
        onCore(active)
        // onCore may synchronously handle a newer device loss. Its report wins over this older callback.
        if (generation != reportGeneration) return@synchronized
        if (active != (policy.route().privateEndpoint != null)) {
            report()
            return@synchronized
        }
        if (!active && !settings.watchSettings().privateAudio) return@synchronized
        val snapshot = settings.savePrivateAudio(active)
        ledger.published(snapshot.revision, active)
        scope.launch {
            runCatching { publish(settings.voiceOutput.effective(snapshot)) }.onFailure { Log.w(TAG, "private-audio snapshot not delivered: ${it.javaClass.simpleName}") }
        }
        Unit
    }

    private companion object {
        const val TAG = "HermesVoicePrivate"
    }
}
