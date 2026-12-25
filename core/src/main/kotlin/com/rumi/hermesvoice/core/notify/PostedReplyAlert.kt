package com.rumi.hermesvoice.core.notify

import com.rumi.hermesvoice.core.voice.DestinationAllowlist

/** Metadata from an active reply notification. A present but malformed session extra forbids the legacy fallback. */
class PostedReplyAlert(
    private val tag: String?,
    private val sessionId: String?,
    private val identity: String?,
    private val hasSessionExtra: Boolean = sessionId != null,
) {
    // Watch proactive notifications also use id 7 and the reply channels.
    val isLegacy: Boolean
        get() = tag != null && !tag.endsWith("#proactive") && ReplyAlert.isValidIdentity(tag)

    /** Only the oldest identity-tagged notifications need a read-only content intent lookup. */
    fun belongsTo(storedSessionId: String, legacyIntentMatches: (ReplyAlert) -> Boolean): Boolean {
        if (!DestinationAllowlist.isValidSessionId(storedSessionId)) return false
        if (tag == sessionTag(storedSessionId)) return sessionId == storedSessionId
        if (!isLegacy) return false
        if (hasSessionExtra) return sessionId == storedSessionId
        return legacyIntentMatches(ReplyAlert(requireNotNull(tag), storedSessionId))
    }

    /** Revoking one answer cannot dismiss a replacement occupying the same session tag. */
    fun shows(alert: ReplyAlert): Boolean =
        if (isLegacy) tag == alert.identity && (!hasSessionExtra || sessionId == alert.storedSessionId)
        else tag == sessionTag(alert.storedSessionId) && sessionId == alert.storedSessionId && identity == alert.identity

    companion object {
        /** The slash is outside the identity alphabet. Keep the full session id so distinct sessions cannot collide. */
        fun sessionTag(storedSessionId: String): String = "reply/$storedSessionId"
    }
}
