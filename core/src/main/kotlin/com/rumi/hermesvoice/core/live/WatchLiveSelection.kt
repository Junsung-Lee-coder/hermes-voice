package com.rumi.hermesvoice.core.live

import com.rumi.hermesvoice.core.voice.DestinationAllowlist
import org.json.JSONObject

/** Selection carried by v1 Live Start and selection controls, using the Watch turn's account namespace. */
data class WatchLiveSelection(val target: String?, val revision: Long, val account: String?) {
    fun writeTo(message: JSONObject): JSONObject = message
        .put("target", target ?: JSONObject.NULL)
        .put("sel_gen", revision)
        .put("capture_account", account ?: JSONObject.NULL)

    /** A selected Start cannot be admitted after evidence that its selection changed. */
    fun conflictsWithStart(update: WatchLiveSelection): Boolean =
        update.account != account || update.revision > revision ||
            (update.revision == revision && update.target != target)

    companion object {
        const val UPDATE = "selection"
        const val CHECK_CONTROL = "live_control"
        private val accountPattern = Regex("[a-f0-9]{64}")

        fun hasEnvelope(message: JSONObject): Boolean =
            message.has("target") || message.has("sel_gen") || message.has("capture_account")

        /** An explicit null target is different from a missing or invalid selection envelope. */
        fun read(message: JSONObject): WatchLiveSelection? {
            if (!message.has("target") || !message.has("capture_account")) return null
            val target = when (val raw = message.opt("target")) {
                JSONObject.NULL -> null
                is String -> raw.takeIf(DestinationAllowlist::isValidSessionId) ?: return null
                else -> return null
            }
            val revision = when (val raw = message.opt("sel_gen")) {
                is Int, is Long -> (raw as Number).toLong().takeIf { it >= 0 } ?: return null
                else -> return null
            }
            val account = when (val raw = message.opt("capture_account")) {
                JSONObject.NULL -> null
                is String -> raw.takeIf(accountPattern::matches) ?: return null
                else -> return null
            }
            return WatchLiveSelection(target, revision, account)
        }
    }
}
