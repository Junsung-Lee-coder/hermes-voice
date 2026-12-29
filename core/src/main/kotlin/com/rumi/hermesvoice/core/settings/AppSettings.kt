package com.rumi.hermesvoice.core.settings

import com.rumi.hermesvoice.core.KeyValueStore
import com.rumi.hermesvoice.core.headset.VoiceOutput
import com.rumi.hermesvoice.core.ResponsePlaybackSettings
import com.rumi.hermesvoice.core.VoiceOrigin
import kotlin.math.abs
import kotlin.math.roundToLong
import org.json.JSONObject

/**
 * Where the foreground wake phrase listens. Phone-owned; OFF by default. Each device listens only
 * while its own app is visibly in the foreground; a device the mode excludes never listens or
 * responds to a wake phrase (push-to-talk is unaffected).
 */
enum class WakeLocation(val label: String) {
    OFF("Off"), WATCH("Watch"), PHONE("Phone"), BOTH("Both");

    fun listensOn(device: VoiceOrigin): Boolean = when (device) {
        VoiceOrigin.WATCH -> this == WATCH || this == BOTH
        VoiceOrigin.PHONE -> this == PHONE || this == BOTH
    }

    companion object {
        fun parse(raw: String?): WakeLocation? = values().firstOrNull { it.name == raw }

        /** Settings saved before the selector existed had only a Watch opt-in switch. */
        fun fromLegacyWatchOptIn(enabled: Boolean): WakeLocation = if (enabled) WATCH else OFF
    }
}

/** Which switch lets a device wait for the wake phrase now: the foreground [WakeLocation] (app on screen) or its own background standby. */
enum class WakeGate { FOREGROUND, STANDBY }

/**
 * The shared VAD's trailing-silence setting: how long a hands-free request may pause before it is
 * sent, on both devices. Phone-owned; [DEFAULT_SECONDS] unless the user picks another of [choices].
 */
object VadSilence {
    const val DEFAULT_SECONDS = 2.0
    const val MIN_SECONDS = 0.5
    const val MAX_SECONDS = 10.0
    const val STEP_SECONDS = 0.5

    val choices: List<Double> = (1..20).map { it * STEP_SECONDS }

    /** [seconds] if it is a finite value in range on the 0.5 s grid, else null. */
    fun validOrNull(seconds: Double?): Double? {
        if (seconds == null || !seconds.isFinite() || seconds < MIN_SECONDS || seconds > MAX_SECONDS) return null
        val steps = seconds / STEP_SECONDS
        return if (abs(steps - Math.rint(steps)) < 1e-9) Math.rint(steps) * STEP_SECONDS else null
    }

    fun millis(seconds: Double): Long = (seconds * 1000).roundToLong()

    fun label(seconds: Double): String = "%.1f s".format(java.util.Locale.ROOT, seconds)
}

/**
 * How long the Phone keeps following a delivered voice request for replies that arrive after the
 * first answer ("later replies"). Phone-owned whole minutes, [MIN_MINUTES]..[MAX_MINUTES] (3 days),
 * [DEFAULT_MINUTES] unless the user picks another. It is only a duration: it never grants the
 * separate later-reply consent, and it applies as a snapshot to each NEW delivered turn.
 */
object LaterReplyWindow {
    const val MIN_MINUTES = 1
    const val MAX_MINUTES = 4320
    const val DEFAULT_MINUTES = 30
    private const val MILLIS_PER_MINUTE = 60_000L

    enum class Unit(val label: String, val minutes: Int) {
        MINUTES("minutes", 1), HOURS("hours", 60), DAYS("days", 1440)
    }

    /** [minutes] if it is inside the valid range, else null. */
    fun validOrNull(minutes: Int?): Int? = minutes?.takeIf { it in MIN_MINUTES..MAX_MINUTES }

    /** Overflow-free whole-minutes → millis conversion; [minutes] must be valid. */
    fun millis(minutes: Int): Long = requireNotNull(validOrNull(minutes)) { "later reply window must be 1–4320 minutes" } * MILLIS_PER_MINUTE

    /**
     * A stored value: plain decimal digits only (no sign, fraction, exponent, hex, spaces or
     * separators) naming a valid minute count; anything else is null so the caller falls back.
     */
    fun parseStored(raw: String?): Int? {
        if (raw == null || raw.isEmpty() || raw.length > 6 || !raw.all { it in '0'..'9' }) return null
        return validOrNull(raw.toInt())
    }

    /** Result of reading a typed number in a [Unit]: the minutes, or why it was refused. */
    sealed class Entry {
        data class Valid(val minutes: Int) : Entry()
        data class Invalid(val reason: String) : Entry()
    }

    /** Strict typed entry: whole digits only, scaled by [unit], then range-checked without overflow. */
    fun fromEntry(text: String, unit: Unit): Entry {
        val digits = text.trim()
        if (digits.isEmpty()) return Entry.Invalid("Enter a whole number")
        if (digits.length > 7 || !digits.all { it in '0'..'9' }) return Entry.Invalid("Enter a whole number")
        val minutes = digits.toLong() * unit.minutes
        if (minutes < MIN_MINUTES) return Entry.Invalid("At least 1 minute")
        if (minutes > MAX_MINUTES) return Entry.Invalid("At most 3 days (4320 minutes)")
        return Entry.Valid(minutes.toInt())
    }

    /** The unit a stored [minutes] is shown in: the largest one that divides it exactly. */
    fun displayUnit(minutes: Int): Unit = when {
        minutes % Unit.DAYS.minutes == 0 -> Unit.DAYS
        minutes % Unit.HOURS.minutes == 0 -> Unit.HOURS
        else -> Unit.MINUTES
    }

    fun displayValue(minutes: Int): Int = minutes / displayUnit(minutes).minutes

    /** "30 minutes", "1 hour", "1 hour 30 minutes", "3 days": the exact configured duration in words. */
    fun describe(minutes: Int): String {
        val valid = validOrNull(minutes) ?: DEFAULT_MINUTES
        val days = valid / 1440
        val hours = valid % 1440 / 60
        val mins = valid % 60
        return listOf(days to "day", hours to "hour", mins to "minute").filter { it.first > 0 }
            .joinToString(" ") { (count, noun) -> "$count $noun" + if (count == 1) "" else "s" }
    }
}

/**
 * Phone-owned voice settings, replicated to the Watch over the Data Layer. The Watch never talks
 * to Hermes, so nothing here is a credential. Push-to-talk is always available; the wake phrase is
 * opt-in per device ([wakeLocation]). The Watch keeps a replica and applies a snapshot only when
 * it is valid and its [revision] is newer ([WatchSettingsReplica]).
 */
data class WatchSettings(
    val wakeLocation: WakeLocation = WakeLocation.OFF,
    val wakePatterns: String = WakePhrasePatterns.DEFAULT_PATTERNS,
    val hapticsEnabled: Boolean = true,
    /** Trailing silence that ends a hands-free request on either device (see [VadSilence]). */
    val vadSilenceSeconds: Double = VadSilence.DEFAULT_SECONDS,
    /** Phone wall-clock millis of the save; 0 for a legacy payload or a never-synced Watch. */
    val revision: Long = 0L,
    /** The Phone may wait for the wake phrase with its app hidden (a background standby). Default OFF. */
    val phoneBackgroundWakeEnabled: Boolean = false,
    /** The Watch may wait for the wake phrase with its app hidden (a background standby). Default OFF. */
    val watchBackgroundWakeEnabled: Boolean = false,
    /** The Phone's standby may keep recognizing with the Phone's screen off (subordinate to its standby switch). Default OFF. */
    val phoneBackgroundWakeScreenOffEnabled: Boolean = false,
    /** The Watch's standby may keep recognizing with the Watch's screen off or in ambient/AOD (subordinate to its standby switch). Default OFF. */
    val watchBackgroundWakeScreenOffEnabled: Boolean = false,
    /**
     * After a Watch-originated voice request is delivered to a routed conversation, the Watch selects that conversation for its
     * next visible visit. Effective only while voice routing is on (the Phone applies that gate); retained while routing is off. Default OFF.
     */
    val watchAutoNavigateToRouted: Boolean = false,
    /**
     * While the Phone has a private output, the Watch stays silent and refuses incoming speech clips.
     * Only the Phone's current output state writes this flag. The settings form preserves it. Default OFF.
     */
    val privateAudio: Boolean = false,
    /** Independent charging-only continuous wake requests; Phone-owned and OFF on migration. */
    val phoneWakeWhileCharging: Boolean = false,
    val watchWakeWhileCharging: Boolean = false,
    val phoneLiveEnabled: Boolean = false,
    val watchLiveEnabled: Boolean = false,
    val liveIdleSeconds: Int = 10,
    /** An automatic late-reply playback may also resume the conversational microphone. Default OFF, and never inferred from any other setting: OFF plays with no Live capture. */
    val lateReplyLiveMic: Boolean = false,
) {
    init {
        require(liveIdleSeconds in 1..60) { "Live idle grace must be 1–60 seconds" }
        require(VadSilence.validOrNull(vadSilenceSeconds) == vadSilenceSeconds) { "invalid trailing silence" }
    }

    /** Engine is selected by the ORIGIN, never the networking owner. Reading it never opens a microphone. */
    fun liveEnabled(device: VoiceOrigin): Boolean = if (device == VoiceOrigin.PHONE) phoneLiveEnabled else watchLiveEnabled

    /** Whether [device] has its background standby switched on. */
    fun backgroundWakeEnabled(device: VoiceOrigin): Boolean = when (device) {
        VoiceOrigin.PHONE -> phoneBackgroundWakeEnabled
        VoiceOrigin.WATCH -> watchBackgroundWakeEnabled
    }

    /** Whether [device]'s background recognition may continue with ITS OWN screen off. A request only: it never turns the standby on. */
    fun backgroundScreenOffEnabled(device: VoiceOrigin): Boolean = when (device) {
        VoiceOrigin.PHONE -> phoneBackgroundWakeScreenOffEnabled
        VoiceOrigin.WATCH -> watchBackgroundWakeScreenOffEnabled
    }

    /**
     * Whether [device] waits for the wake phrase hidden (background): "Listen on" selects it, its standby switch is on, and while
     * ITS OWN screen is not interactive also its screen-off preference. [screenInteractive] is that device's own screen only.
     */
    fun wakeWhileCharging(device: VoiceOrigin): Boolean = when (device) {
        VoiceOrigin.PHONE -> phoneWakeWhileCharging
        VoiceOrigin.WATCH -> watchWakeWhileCharging
    }

    fun standbyListens(device: VoiceOrigin, screenInteractive: Boolean, locallyCharging: Boolean = false): Boolean =
        wakeLocation.listensOn(device) && backgroundWakeEnabled(device) &&
            (screenInteractive || backgroundScreenOffEnabled(device) || (locallyCharging && wakeWhileCharging(device)))

    /** Whether [device] waits for the wake phrase under [gate]: "Listen on" selects it, and in the standby its own standby switch is on too. */
    fun listensIn(device: VoiceOrigin, gate: WakeGate): Boolean = when (gate) {
        WakeGate.FOREGROUND -> wakeLocation.listensOn(device)
        WakeGate.STANDBY -> wakeLocation.listensOn(device) && backgroundWakeEnabled(device)
    }

    /**
     * Whether [device] may wait for the wake phrase at all: "Listen on" ([wakeLocation]) selects it, the master gate in the
     * foreground and in the background alike. Only for deciding whether two devices could hear one phrase, so a claim is needed
     * (arbitration); it is never the gate that opens a window (that is [listensIn] for the device's current mode).
     */
    fun mayListen(device: VoiceOrigin): Boolean = wakeLocation.listensOn(device)

    /** Both devices may hear one spoken phrase, so a wake episode must be admitted from one of them (see WakeAdmission). */
    val arbitrationRequired: Boolean get() = mayListen(VoiceOrigin.PHONE) && mayListen(VoiceOrigin.WATCH)

    /** Whether the Watch listens for the wake phrase. */
    val watchWakeEnabled: Boolean get() = wakeLocation.listensOn(VoiceOrigin.WATCH)

    /**
     * `wake_phrase_enabled` mirrors the Watch part of [wakeLocation] for a Watch app that predates
     * the selector: it then listens exactly when the new mode lets the Watch listen.
     */
    fun toJson(): String = JSONObject()
        .put("wake_location", wakeLocation.name)
        .put("wake_phrase_enabled", watchWakeEnabled)
        .put("wake_patterns", wakePatterns)
        .put("haptics_enabled", hapticsEnabled)
        .put("vad_silence_seconds", vadSilenceSeconds)
        .put("revision", revision)
        .put("phone_background_wake_enabled", phoneBackgroundWakeEnabled)
        .put("watch_background_wake_enabled", watchBackgroundWakeEnabled)
        .put("phone_background_wake_screen_off_enabled", phoneBackgroundWakeScreenOffEnabled)
        .put("watch_background_wake_screen_off_enabled", watchBackgroundWakeScreenOffEnabled)
        .put("watch_auto_navigate_to_routed", watchAutoNavigateToRouted)
        .put("private_audio", privateAudio)
        .put("phone_wake_while_charging", phoneWakeWhileCharging)
        .put("watch_wake_while_charging", watchWakeWhileCharging)
        .put("phone_live_enabled", phoneLiveEnabled)
        .put("watch_live_enabled", watchLiveEnabled)
        .put("live_idle_seconds", liveIdleSeconds)
        .put("late_reply_live_mic", lateReplyLiveMic)
        .toString()

    companion object {
        /**
         * Strict: null for anything that is not a valid snapshot (not a JSON object, a known field of
         * the wrong type, an unknown wake location, a trailing silence that is NaN, infinite, off
         * the 0.5 s grid or outside 0.5–10 s, a negative revision). Missing fields are migrated: no
         * `wake_location` → the legacy Watch opt-in (true → WATCH, else OFF); no silence → 2.0 s.
         * A legacy `max_turn_seconds` is ignored: recordings have no total duration limit.
         */
        fun parse(raw: String?): WatchSettings? {
            val json = runCatching { JSONObject(raw ?: return null) }.getOrNull() ?: return null
            val location = when (val value = json.opt("wake_location")) {
                null -> when (val legacy = json.opt("wake_phrase_enabled")) {
                    null -> WakeLocation.OFF
                    is Boolean -> WakeLocation.fromLegacyWatchOptIn(legacy)
                    else -> return null
                }
                is String -> WakeLocation.parse(value) ?: return null
                else -> return null
            }
            val silence = when (val value = json.opt("vad_silence_seconds")) {
                null -> VadSilence.DEFAULT_SECONDS
                is Number -> VadSilence.validOrNull(value.toDouble()) ?: return null
                else -> return null
            }
            val patterns = when (val value = json.opt("wake_patterns")) {
                null, is String -> WakePhrasePatterns.normalize(value as String?)
                else -> return null
            }
            val haptics = when (val value = json.opt("haptics_enabled")) {
                null -> true
                is Boolean -> value
                else -> return null
            }
            val revision = when (val value = json.opt("revision")) {
                null -> 0L
                is Int, is Long -> (value as Number).toLong().takeIf { it >= 0 } ?: return null
                else -> return null
            }
            val phoneStandby = when (val value = json.opt("phone_background_wake_enabled")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val watchStandby = when (val value = json.opt("watch_background_wake_enabled")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val phoneScreenOff = when (val value = json.opt("phone_background_wake_screen_off_enabled")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val watchScreenOff = when (val value = json.opt("watch_background_wake_screen_off_enabled")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val watchNavigate = when (val value = json.opt("watch_auto_navigate_to_routed")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val privateAudio = when (val value = json.opt("private_audio")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val phoneCharging = when (val value = json.opt("phone_wake_while_charging")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val watchCharging = when (val value = json.opt("watch_wake_while_charging")) {
                null -> false
                is Boolean -> value
                else -> return null
            }
            val phoneLive = when (val value = json.opt("phone_live_enabled")) { null -> false; is Boolean -> value; else -> return null }
            val watchLive = when (val value = json.opt("watch_live_enabled")) { null -> false; is Boolean -> value; else -> return null }
            val idle = when (val value = json.opt("live_idle_seconds")) { null -> 10; is Int, is Long -> (value as Number).toLong().takeIf { it in 1L..60L }?.toInt() ?: return null; else -> return null }
            val lateMic = when (val value = json.opt("late_reply_live_mic")) { null -> false; is Boolean -> value; else -> return null }
            return WatchSettings(location, patterns, haptics, silence, revision, phoneStandby, watchStandby,
                phoneScreenOff, watchScreenOff, watchNavigate, privateAudio, phoneCharging, watchCharging, phoneLive, watchLive, idle, lateMic)
        }

        /** The Watch's own stored copy; a missing or unreadable one is the safe default (wake OFF). */
        fun fromJson(raw: String?): WatchSettings = parse(raw) ?: WatchSettings()

        /**
         * Whether the Watch should replace [current] with [incoming]: only a strictly newer Phone
         * snapshot wins (stale and equal-revision conflicts are ignored). A Watch that never synced,
         * or a legacy Phone that sends no revision, takes what it is given.
         */
        fun shouldApply(current: WatchSettings, incoming: WatchSettings): Boolean =
            current.revision == 0L || incoming.revision > current.revision
    }
}

enum class ReplicaUpdate { APPLIED, STALE, INVALID }

/**
 * The Watch's replica of the Phone-owned settings: starts from its stored copy and accepts a Data
 * Layer snapshot only if [WatchSettings.parse] validates it and it is newer, so an invalid,
 * stale or replayed snapshot can never re-enable a listener the Phone disabled.
 */
class WatchSettingsReplica(stored: String?) {
    @Volatile var current: WatchSettings = WatchSettings.fromJson(stored)
        private set

    @Synchronized
    fun offer(raw: String?): ReplicaUpdate {
        val incoming = WatchSettings.parse(raw) ?: return ReplicaUpdate.INVALID
        if (!WatchSettings.shouldApply(current, incoming)) return ReplicaUpdate.STALE
        current = incoming
        return ReplicaUpdate.APPLIED
    }
}

/**
 * Phone app settings. The two recipient-response switches are independent and default OFF.
 * Final answers and routing acknowledgements have no individual switch. They follow [voiceOutput],
 * which stays in the install-local store along with any selected device's name and address.
 */
class AppSettings(private val store: KeyValueStore, private val local: KeyValueStore = store) {
    var dashboardUrl: String
        get() = store.getString(KEY_DASHBOARD_URL).orEmpty()
        set(value) = store.putString(KEY_DASHBOARD_URL, value.trim())

    // Keep the saved selector exact for private Live admission. Ordinary REST/RPC wiring still trims it.
    var profile: String
        get() = store.getString(KEY_PROFILE).orEmpty()
        set(value) = store.putString(KEY_PROFILE, value)

    var playFirstResponse: Boolean
        get() = store.getBoolean(KEY_PLAY_FIRST, false)
        set(value) = store.putBoolean(KEY_PLAY_FIRST, value)

    var playMiddleResponses: Boolean
        get() = store.getBoolean(KEY_PLAY_MIDDLE, false)
        set(value) = store.putBoolean(KEY_PLAY_MIDDLE, value)

    /**
     * Where the wake phrase listens. Before the selector existed only a Watch opt-in was stored:
     * missing → migrated from it (true → WATCH, else OFF); an unreadable value → OFF.
     */
    var wakeLocation: WakeLocation
        get() {
            val raw = store.getString(KEY_WAKE_LOCATION)
                ?: return WakeLocation.fromLegacyWatchOptIn(store.getBoolean(KEY_WATCH_WAKE, false))
            return WakeLocation.parse(raw) ?: WakeLocation.OFF
        }
        set(value) {
            store.putString(KEY_WAKE_LOCATION, value.name)
            // Kept in step so an older build reading only the legacy switch never listens more.
            store.putBoolean(KEY_WATCH_WAKE, value.listensOn(VoiceOrigin.WATCH))
        }

    /** How many wake requests the Phone has answered (see [com.rumi.hermesvoice.core.wake.WakeAdmission]); kept across restarts. */
    var wakeEpoch: Long
        get() = store.getString(KEY_WAKE_EPOCH)?.toLongOrNull()?.takeIf { it >= 0 } ?: 0L
        set(value) = store.putString(KEY_WAKE_EPOCH, value.toString())

    /** Trailing silence for hands-free requests; a missing or invalid stored value reads as 2.0 s. */
    var vadSilenceSeconds: Double
        get() = VadSilence.validOrNull(store.getString(KEY_VAD_SILENCE)?.toDoubleOrNull()) ?: VadSilence.DEFAULT_SECONDS
        set(value) = store.putString(KEY_VAD_SILENCE,
            requireNotNull(VadSilence.validOrNull(value)) { "trailing silence must be 0.5–10 s in 0.5 s steps" }.toString())

    /**
     * Durable migration, idempotent: writes the migrated wake location and trailing silence when
     * missing or unreadable, so later reads never depend on the legacy key. Returns whether it wrote.
     */
    @Synchronized
    fun migrate(): Boolean {
        var changed = false
        if (WakeLocation.parse(store.getString(KEY_WAKE_LOCATION)) == null) {
            wakeLocation = wakeLocation
            changed = true
        }
        if (VadSilence.validOrNull(store.getString(KEY_VAD_SILENCE)?.toDoubleOrNull()) == null) {
            vadSilenceSeconds = VadSilence.DEFAULT_SECONDS
            changed = true
        }
        return changed
    }

    var watchWakePatterns: String
        get() = WakePhrasePatterns.normalize(store.getString(KEY_WATCH_WAKE_PATTERNS))
        set(value) = store.putString(KEY_WATCH_WAKE_PATTERNS, WakePhrasePatterns.normalize(value))

    var watchHapticsEnabled: Boolean
        get() = store.getBoolean(KEY_WATCH_HAPTICS, true)
        set(value) = store.putBoolean(KEY_WATCH_HAPTICS, value)

    /** Revision of the last saved Watch settings snapshot (see [WatchSettings.revision]). */
    val watchSettingsRevision: Long
        get() = maxOf(store.getString(KEY_WATCH_REVISION)?.toLongOrNull() ?: 0L, standbyRecord()?.revision ?: 0L)

    /** The stored standby record; null when it was never written or is unreadable (both switches then read OFF). */
    private fun standbyRecord(): WatchSettings? = WatchSettings.parse(store.getString(KEY_STANDBY_RECORD))

    /** Saves all shared voice settings as one snapshot with a strictly increasing revision, and returns it. */
    @Synchronized
    fun saveWatchSettings(settings: WatchSettings, nowMs: Long = System.currentTimeMillis()): WatchSettings =
        persistWatchSettings(settings, watchSettings().privateAudio, nowMs)

    /** Saves the private-output state ([WatchSettings.privateAudio]) as a new revisioned snapshot, everything else unchanged; returns it. */
    @Synchronized
    fun savePrivateAudio(active: Boolean, nowMs: Long = System.currentTimeMillis()): WatchSettings =
        persistWatchSettings(watchSettings(), active, nowMs)

    private fun persistWatchSettings(settings: WatchSettings, privateAudio: Boolean, nowMs: Long): WatchSettings {
        val before = watchSettings()
        wakeLocation = settings.wakeLocation
        watchWakePatterns = settings.wakePatterns
        watchHapticsEnabled = settings.hapticsEnabled
        vadSilenceSeconds = settings.vadSilenceSeconds
        val revision = maxOf(nowMs, watchSettingsRevision + 1)
        store.putString(
            KEY_STANDBY_RECORD,
            WatchSettings(
                revision = revision,
                phoneBackgroundWakeEnabled = settings.phoneBackgroundWakeEnabled,
                watchBackgroundWakeEnabled = settings.watchBackgroundWakeEnabled,
                phoneBackgroundWakeScreenOffEnabled = settings.phoneBackgroundWakeScreenOffEnabled,
                watchBackgroundWakeScreenOffEnabled = settings.watchBackgroundWakeScreenOffEnabled,
                watchAutoNavigateToRouted = settings.watchAutoNavigateToRouted,
                privateAudio = privateAudio,
                phoneWakeWhileCharging = settings.phoneWakeWhileCharging,
                watchWakeWhileCharging = settings.watchWakeWhileCharging,
                phoneLiveEnabled = settings.phoneLiveEnabled,
                watchLiveEnabled = settings.watchLiveEnabled,
                liveIdleSeconds = settings.liveIdleSeconds,
                lateReplyLiveMic = settings.lateReplyLiveMic,
            ).toJson(),
        )
        store.putString(KEY_WATCH_REVISION, revision.toString())
        return watchSettings().also { onWatchSettingsSaved(before, it) }
    }

    /** Told after every [saveWatchSettings] with the snapshot it replaced and the one it saved (the Phone's wake arbitration reads the change). */
    @Volatile var onWatchSettingsSaved: (before: WatchSettings, after: WatchSettings) -> Unit = { _, _ -> }

    /** A change also advances the Watch revision because it can change which Live modes are effective. */
    var voiceOutput: VoiceOutput
        get() = VoiceOutput.parse(runCatching { local.getString("voice_output") }.getOrNull())
        @Synchronized set(value) {
            if (value == voiceOutput) return
            local.putString("voice_output", value.encode())
            saveWatchSettings(watchSettings())
        }

    /** Use for Live decisions and publication. Read [watchSettings] for editing and saving preferences. */
    fun effectiveWatchSettings(): WatchSettings = voiceOutput.effective(watchSettings())

    /** Phone appearance; DARK unless the user picks another mode. Unknown stored values read as DARK. */
    var themeMode: ThemeMode
        get() = ThemeMode.parse(store.getString(KEY_THEME_MODE))
        set(value) = store.putString(KEY_THEME_MODE, value.name)

    /**
     * Voice routing (Phone-owned, on by default): on, the router picks or creates the conversation;
     * off, a voice request goes to the conversation selected on the device that sent it.
     */
    var routingEnabled: Boolean
        get() = store.getBoolean(KEY_ROUTING_ENABLED, true)
        set(value) = store.putBoolean(KEY_ROUTING_ENABLED, value)

    /**
     * Open the routed conversation on this Phone after a routed request was delivered (off by
     * default). Kept while routing is off, but applies only while routing is on ([autoNavigationApplies]).
     */
    var autoNavigateToRouted: Boolean
        get() = store.getBoolean(KEY_AUTO_NAVIGATE, false)
        set(value) = store.putBoolean(KEY_AUTO_NAVIGATE, value)

    val autoNavigationApplies: Boolean get() = routingEnabled && autoNavigateToRouted

    /**
     * "Use headset" is Phone-only and defaults to OFF. With Default output, a connected personal headset
     * takes spoken answers. The switch also selects its microphone when available, enables its controls
     * and tones, and permits extra replies when that headset receives speech. The switch itself is never
     * sent to the Watch. See [com.rumi.hermesvoice.core.headset.HeadsetPolicy].
     */
    var useHeadset: Boolean
        get() = store.getBoolean(KEY_USE_HEADSET, false)
        set(value) = store.putBoolean(KEY_USE_HEADSET, value)

    /**
     * Select the routed conversation on the Watch after a delivered Watch-originated routed request (off by default). Stored in the
     * revisioned Watch snapshot ([saveWatchSettings]); kept while routing is off, but applies only while routing is on.
     */
    val watchAutoNavigateToRouted: Boolean get() = standbyRecord()?.watchAutoNavigateToRouted ?: false

    val watchAutoNavigationApplies: Boolean get() = routingEnabled && watchAutoNavigateToRouted

    /**
     * Minutes the Phone keeps following a delivered request for later replies (see [LaterReplyWindow]); 30 when nothing valid is
     * stored. The setter refuses an out-of-range value, so the stored text is always a valid whole number of minutes.
     */
    var laterReplyWindowMinutes: Int
        get() = LaterReplyWindow.parseStored(store.getString(KEY_LATER_REPLY_WINDOW_MINUTES)) ?: LaterReplyWindow.DEFAULT_MINUTES
        set(value) = store.putString(KEY_LATER_REPLY_WINDOW_MINUTES,
            requireNotNull(LaterReplyWindow.validOrNull(value)) { "later reply window must be 1–4320 minutes" }.toString())

    /** The window as milliseconds, read now: a turn delivered after a change uses the new value, one already following keeps its own. */
    val laterReplyWindowMillis: Long get() = LaterReplyWindow.millis(laterReplyWindowMinutes)

    fun playback(): ResponsePlaybackSettings = ResponsePlaybackSettings(playFirstResponse, playMiddleResponses)

    fun watchSettings(): WatchSettings {
        val record = standbyRecord()
        return WatchSettings(
            wakeLocation,
            watchWakePatterns,
            watchHapticsEnabled,
            vadSilenceSeconds,
            maxOf(store.getString(KEY_WATCH_REVISION)?.toLongOrNull() ?: 0L, record?.revision ?: 0L),
            record?.phoneBackgroundWakeEnabled ?: false,
            record?.watchBackgroundWakeEnabled ?: false,
            record?.phoneBackgroundWakeScreenOffEnabled ?: false,
            record?.watchBackgroundWakeScreenOffEnabled ?: false,
            record?.watchAutoNavigateToRouted ?: false,
            record?.privateAudio ?: false,
            record?.phoneWakeWhileCharging ?: false,
            record?.watchWakeWhileCharging ?: false,
            record?.phoneLiveEnabled ?: false,
            record?.watchLiveEnabled ?: false,
            record?.liveIdleSeconds ?: 10,
            record?.lateReplyLiveMic ?: false,
        )
    }

    companion object {
        const val PREFERENCES_NAME = "hermes_voice_settings"
        const val KEY_DASHBOARD_URL = "dashboard_url"
        const val KEY_PROFILE = "profile"
        const val KEY_PLAY_FIRST = "play_first_response"
        const val KEY_PLAY_MIDDLE = "play_middle_responses"
        /** Legacy Watch opt-in; read only to migrate, then kept in step with [KEY_WAKE_LOCATION]. */
        const val KEY_WATCH_WAKE = "watch_wake_phrase_enabled"
        const val KEY_WAKE_LOCATION = "wake_location"
        const val KEY_VAD_SILENCE = "vad_silence_seconds"
        const val KEY_WAKE_EPOCH = "wake_epoch"
        const val KEY_WATCH_WAKE_PATTERNS = "watch_wake_patterns"
        const val KEY_WATCH_HAPTICS = "watch_haptics_enabled"
        const val KEY_WATCH_REVISION = "watch_settings_revision"
        /** One record holding both standby switches and the revision they were saved with, so they persist atomically. */
        const val KEY_STANDBY_RECORD = "background_wake_standby"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_ROUTING_ENABLED = "voice_routing_enabled"
        const val KEY_AUTO_NAVIGATE = "open_routed_conversation"
        const val KEY_USE_HEADSET = "use_headset"
        const val KEY_LATER_REPLY_WINDOW_MINUTES = "later_reply_window_minutes"
    }
}

/** Phone appearance choice. The Watch is always dark. */
enum class ThemeMode {
    DARK, LIGHT, SYSTEM;

    /** Whether to draw dark, given whether the system is currently in night mode. */
    fun isDark(systemDark: Boolean): Boolean = when (this) {
        DARK -> true
        LIGHT -> false
        SYSTEM -> systemDark
    }

    companion object {
        fun parse(raw: String?): ThemeMode = values().firstOrNull { it.name == raw } ?: DARK
    }
}

/** The bounded wake-phrase grammar (reused from the old Recorder Watch): whitespace-separated tokens, `*` wildcards. */
object WakePhrasePatterns {
    const val DEFAULT_PATTERNS: String = "루미 루미야 룸이 룸이야 루미봇 룸이봇 룸미 룸미야 룸미봇"
    const val MAX_PATTERN_TEXT_LENGTH: Int = 240
    const val MAX_PATTERN_COUNT: Int = 24
    const val MAX_PATTERN_LENGTH: Int = 40

    fun normalize(raw: String?): String {
        val canonical = raw.orEmpty().take(MAX_PATTERN_TEXT_LENGTH).trim().split(Regex("\\s+")).asSequence()
            .map { it.take(MAX_PATTERN_LENGTH) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_PATTERN_COUNT)
            .joinToString(" ")
        return canonical.ifBlank { DEFAULT_PATTERNS }
    }

    fun matches(configuredPatterns: String?, recognizedText: String): Boolean = requestAfterWake(configuredPatterns, recognizedText) != null

    /**
     * The words spoken after the first wake token in [recognizedText]: null when no whole token
     * matches a pattern, "" when nothing follows it. Leading punctuation and spaces are dropped.
     */
    fun requestAfterWake(configuredPatterns: String?, recognizedText: String): String? {
        val patterns = normalize(configuredPatterns).split(' ').map { it.lowercase() }
        val tokens = (RAW_TOKEN.findAll(recognizedText) + LEXICAL_TOKEN.findAll(recognizedText)).sortedBy { it.range.first }
        val wake = tokens.firstOrNull { token -> patterns.any { globMatches(it, token.value.lowercase()) } } ?: return null
        return recognizedText.substring(wake.range.last + 1).trimStart { !it.isLetterOrDigit() }.trimEnd()
    }

    /**
     * The request after a wake phrase that LEADS [recognizedText]: the first word, or the second
     * after one short greeting from [LEADING_GREETINGS] ("hey Hermes, …", "안녕, 루미! …"). Null for
     * no leading wake phrase, e.g. an ambient mention in the middle of a sentence; "" when nothing
     * follows it.
     */
    fun leadingRequest(configuredPatterns: String?, recognizedText: String): String? {
        val patterns = normalize(configuredPatterns).split(' ').map { it.lowercase() }
        for (stream in listOf(RAW_TOKEN, LEXICAL_TOKEN)) {
            val tokens = stream.findAll(recognizedText).take(2).toList()
            val first = tokens.getOrNull(0) ?: continue
            val greeting = LEXICAL_TOKEN.find(first.value)?.value?.lowercase() in LEADING_GREETINGS
            val wake = listOfNotNull(first, tokens.getOrNull(1)?.takeIf { greeting })
                .firstOrNull { token -> patterns.any { globMatches(it, token.value.lowercase()) } } ?: continue
            return recognizedText.substring(wake.range.last + 1).trimStart { !it.isLetterOrDigit() }.trimEnd()
        }
        return null
    }

    /** The only words allowed before a leading wake phrase. */
    val LEADING_GREETINGS: Set<String> = setOf("hey", "hi", "hello", "ok", "okay", "안녕", "저기")

    private val RAW_TOKEN = Regex("[^\\s]+")
    private val LEXICAL_TOKEN = Regex("[\\p{L}\\p{N}]+")

    /** Linear wildcard matcher; only '*' is syntax and it never crosses a whitespace token. */
    private fun globMatches(pattern: String, token: String): Boolean {
        var patternIndex = 0
        var tokenIndex = 0
        var starIndex = -1
        var retryTokenIndex = -1
        while (tokenIndex < token.length) {
            when {
                patternIndex < pattern.length && pattern[patternIndex] == token[tokenIndex] -> {
                    patternIndex += 1
                    tokenIndex += 1
                }
                patternIndex < pattern.length && pattern[patternIndex] == '*' -> {
                    starIndex = patternIndex
                    patternIndex += 1
                    retryTokenIndex = tokenIndex
                }
                starIndex >= 0 -> {
                    patternIndex = starIndex + 1
                    retryTokenIndex += 1
                    tokenIndex = retryTokenIndex
                }
                else -> return false
            }
        }
        while (patternIndex < pattern.length && pattern[patternIndex] == '*') patternIndex += 1
        return patternIndex == pattern.length
    }
}
