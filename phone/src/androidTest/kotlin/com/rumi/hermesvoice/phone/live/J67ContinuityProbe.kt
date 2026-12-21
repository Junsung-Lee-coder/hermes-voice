package com.rumi.hermesvoice.phone.live

import android.content.Context
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rumi.hermesvoice.core.live.LivePriorVoice
import com.rumi.hermesvoice.core.live.LiveTextMessage
import com.rumi.hermesvoice.core.live.LiveReplayOverlap
import com.rumi.hermesvoice.core.live.LiveStartupBudget
import com.rumi.hermesvoice.core.auth.HermesDashboardEndpoint
import com.rumi.hermesvoice.core.settings.AppSettings
import com.rumi.hermesvoice.phone.KeystoreTokenStore
import com.rumi.hermesvoice.phone.SharedPreferencesKeyValueStore
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Run with am instrument --no-restart against an already running Phone process to avoid PhoneApp startup. */
@RunWith(AndroidJUnit4::class)
class J67ContinuityProbe {
    @Test
    fun probe() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val result = runCatching { inspect(runner.targetContext) }.getOrElse {
            Bundle().apply { putBoolean("check_completed", false) }
        }
        runner.sendStatus(2, result)
        assertTrue("Continuity probe could not complete", result.getBoolean("check_completed"))
    }

    private fun inspect(context: Context): Bundle {
        val store = KeystoreTokenStore(context)
        val auth = store.loadReadOnly()
        val result = Bundle()
        result.putBoolean("check_completed", true)
        val scoped = auth != null && auth.provider.isNotBlank() && auth.userId.isNotBlank()
        result.putBoolean("account_available", scoped)
        if (!scoped || auth == null) return result
        val settings = AppSettings(SharedPreferencesKeyValueStore(
            context.getSharedPreferences(AppSettings.PREFERENCES_NAME, Context.MODE_PRIVATE)))
        val account = hash("${HermesDashboardEndpoint.parse(settings.dashboardUrl)}|${settings.profile}|${auth.provider}|${auth.userId}")
        val scope = hash("$account|${store.displayGeneration()}")
        val root = File(context.applicationInfo.dataDir, "no_backup")
        val archive = File(root, "live_transcripts_v1")
        val archiveDirectories = listOf(account, scope).distinct().filterNot { Files.isSymbolicLink(archive.toPath()) }
            .map { File(archive, it) }
            .filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
        val checked = archiveDirectories.flatMap { directory ->
            directory.listFiles().orEmpty().filter {
                it.name.matches(Regex("call-[a-f0-9]{16}\\.jsonl")) && it.isFile &&
                    !Files.isSymbolicLink(it.toPath()) && it.length() in 1..1_048_576
            }
        }.sortedByDescending { it.name }.take(256)
        result.putInt("archive_checked_count", checked.size)
        val archiveMatches = IntArray(cues.size)
        val archiveFragmented = IntArray(cues.size)
        val recalled = IntArray(recallCues.size)
        var callOrdinal = 0
        for (file in checked.asReversed()) {
            val fragments = readCall(file) ?: continue
            callOrdinal++
            val call = fragments.map { it.message }
            fixtures.forEachIndexed { index, fixture ->
                result.putArchiveFixture(index + 1, callOrdinal, fixture, fragments)
            }
            val byRole = call.groupBy { it.role }
            val joined = byRole.mapValues { (_, parts) -> parts.joinToString("") { it.text } }
            cues.forEachIndexed { index, cue ->
                val single = byRole[cue.role].orEmpty().any { cue.matches(it.text) }
                if (single || cue.matches(joined[cue.role].orEmpty())) {
                    archiveMatches[index]++
                    if (!single) archiveFragmented[index]++
                }
            }
            recallCues.forEachIndexed { index, cue ->
                if (cue.matches(joined["assistant"].orEmpty()) && !cue.matches(joined["user"].orEmpty()))
                    recalled[index]++
            }
        }
        recallCues.forEachIndexed { index, cue ->
            result.putInt("archive_${cue.name}_recall_call_count", recalled[index])
        }
        cues.forEachIndexed { index, cue ->
            result.putInt("archive_${cue.name}_call_count", archiveMatches[index])
            result.putInt("archive_${cue.name}_fragmented_call_count", archiveFragmented[index])
        }
        val replay = LiveTextHistory(root).preview(scope, "")
        result.putCues("stored", replay)
        val pending = LiveStartupInput.withoutWatchWakeCatalogue(replay, null)
        result.putCues("watch_without_catalogue_preview", voiceRows(pending))
        result.putFixtureRows("watch_pending", priorVoiceRows(pending), replay)
        val verified = LiveStartupInput.prepare(emptyList(), null, replay, null, priorVoiceBlock = true)
        val entries = priorVoiceRows(verified)
        result.putInt("verified_empty_catalogue_preview_prior_voice_entry_count", entries.size)
        result.putInt("verified_empty_catalogue_preview_top_level_voice_count", voiceRows(verified).size)
        result.putCues("verified_empty_catalogue_preview", entries)
        val startup = LiveStartupInput.prepare(null, null, replay, null)
        val startupRows = voiceRows(startup)
        result.putCues("startup", startupRows)
        result.putFixtureRows("replay", replay)
        result.putFixtureRows("startup", startupRows, replay)
        result.putFixtureRows("watch_verified", entries, replay)
        result.putInt("startup_message_count", startup.history.length())
        return result
    }

    private fun priorVoiceRows(startup: LivePreparedStartup): List<LiveTextMessage> =
        (0 until startup.history.length()).flatMap { index ->
            LivePriorVoice.entries(LiveStartupBudget.text(startup.history.getJSONObject(index)))
        }

    private data class ArchiveFragment(val message: LiveTextMessage, val startMs: Long, val endMs: Long)

    private fun Bundle.putArchiveFixture(
        fixtureOrdinal: Int,
        callOrdinal: Int,
        cue: Cue,
        fragments: List<ArchiveFragment>,
    ) {
        val byRole = fragments.withIndex().groupBy { it.value.message.role }
        val matches = byRole.mapValues { (_, rows) ->
            cue.fixtureOccurrences(rows.joinToString("") { it.value.message.text })
        }
        if (matches.values.none { it > 0 }) return
        val prefix = "archive_fixture_${fixtureOrdinal}_call_$callOrdinal"
        putInt("${prefix}_ordinal", callOrdinal)
        for ((direction, role) in directions) {
            val rows = byRole[role].orEmpty()
            val occurrences = matches[role] ?: 0
            val texts = rows.map { it.value.message.text }
            val rowOccurrences = texts.map(cue::fixtureOccurrences)
            val pairs = rows.zipWithNext()
            val key = "${prefix}_$direction"
            putInt("${key}_occurrences", occurrences)
            putInt("${key}_fragment_count", rows.size)
            putInt("${key}_matching_fragment_count", rowOccurrences.count { it > 0 })
            putInt("${key}_fragment_occurrences", rowOccurrences.sum())
            putBoolean("${key}_spans_fragments", occurrences > rowOccurrences.sum())
            putInt("${key}_intervening_fragment_count", pairs.sumOf { (a, b) -> b.index - a.index - 1 })
            putInt("${key}_time_gap_count", pairs.count { (a, b) ->
                a.value.endMs >= 0 && b.value.startMs > a.value.endMs
            })
            putInt("${key}_repeated_fragment_count",
                texts.size - texts.map(LiveReplayOverlap::normalizedText).distinct().size)
            putBoolean("${key}_repeated_keyword", occurrences > 1 || rowOccurrences.sum() > 1)
        }
    }

    private fun Bundle.putFixtureRows(
        stage: String,
        rows: List<LiveTextMessage>,
        replay: List<LiveTextMessage>? = null,
    ) {
        fixtures.forEachIndexed { index, cue ->
            for ((direction, role) in directions) {
                val prefix = "${stage}_fixture_${index + 1}_$direction"
                val roleRows = rows.withIndex().filter { it.value.role == role }
                val matches = roleRows.withIndex().filter { cue.fixtureOccurrences(it.value.value.text) > 0 }
                putInt("${prefix}_matching_row_count", matches.size)
                matches.forEachIndexed { matchIndex, (roleIndex, entry) ->
                    val key = "${prefix}_match_${matchIndex + 1}"
                    putInt("${key}_role_ordinal", roleIndex + 1)
                    putInt("${key}_occurrences", cue.fixtureOccurrences(entry.value.text))
                    val earlier = matches.subList(0, matchIndex)
                    putBoolean("${key}_exact_prior_row", earlier.any { it.value.value == entry.value })
                    putBoolean("${key}_equivalent_prior_row",
                        earlier.any { LiveReplayOverlap.same(it.value.value, entry.value) })
                    if (replay != null) {
                        putInt("${key}_exact_replay_row_count", replay.count { it == entry.value })
                        putInt("${key}_equivalent_replay_row_count",
                            replay.count { LiveReplayOverlap.same(it, entry.value) })
                    }
                    val previous = earlier.lastOrNull()?.value?.index ?: entry.index - 1
                    val between = rows.subList(previous + 1, entry.index)
                    putInt("${key}_intervening_user_count", between.count { it.role == "user" })
                    putInt("${key}_intervening_assistant_count", between.count { it.role == "assistant" })
                }
            }
        }
    }

    private fun voiceRows(startup: LivePreparedStartup): List<LiveTextMessage> =
        (0 until startup.history.length()).mapNotNull { index ->
            val row = startup.history.getJSONObject(index)
            val role = row.optString("role")
            if (role == "user" || role == "assistant") LiveTextMessage(role, LiveStartupBudget.text(row))
            else null
        }

    private fun Bundle.putCues(prefix: String, rows: List<LiveTextMessage>) {
        putInt("${prefix}_user_count", rows.count { it.role == "user" })
        putInt("${prefix}_assistant_count", rows.count { it.role == "assistant" })
        putInt("${prefix}_adjacent_duplicate_count", rows.zipWithNext().count { (a, b) -> LiveReplayOverlap.same(a, b) })
        for (cue in cues) {
            val texts = rows.filter { it.role == cue.role }.map { it.text }
            val count = texts.count(cue::matches)
            putInt("${prefix}_${cue.name}_count", count)
            putBoolean("${prefix}_${cue.name}_fragmented", count == 0 && cue.matches(texts.joinToString("")))
            putInt("${prefix}_${cue.name}_normalized_count", texts.count(cue::matchesNormalized))
            putBoolean("${prefix}_${cue.name}_duplicate", texts.sumOf(cue::occurrences) > 1)
        }
    }

    private fun readCall(file: File): List<ArchiveFragment>? = runCatching {
        file.useLines { lines ->
            val rows = lines.iterator()
            if (!rows.hasNext()) return@useLines null
            val header = JSONObject(rows.next())
            if (header.optInt("v") != 1 || header.optString("scope") != file.parentFile?.name ||
                header.optLong("call", -1) != file.name.substring(5, 21).toLong(16)) return@useLines null
            rows.asSequence().mapNotNull { line ->
                val row = runCatching { JSONObject(line) }.getOrNull() ?: return@mapNotNull null
                if (row.has("source") && row.opt("source") != "provider") return@mapNotNull null
                val text = row.opt("t") as? String ?: return@mapNotNull null
                val role = when (row.opt("i")) {
                    true -> "user"
                    false -> "assistant"
                    else -> return@mapNotNull null
                }
                ArchiveFragment(LiveTextMessage(role, text), row.optLong("a", -1), row.optLong("b", -1))
            }.toList()
        }
    }.getOrNull()

    private class Cue(val name: String, val role: String, private val alternatives: List<List<String>>) {
        fun matches(text: String): Boolean = occurrences(text) > 0
        fun matchesNormalized(text: String): Boolean = occurrences(text, compact = false) > 0
        fun occurrences(text: String): Int = occurrences(text, compact = true)

        // The two fixture cues have single-phrase alternatives. Count mixed spellings together.
        private val fixturePattern = alternatives.takeIf { groups -> groups.all { it.size == 1 } }
            ?.joinToString("|") { Regex.escape(key(it.single(), compact = true)) }
            ?.let { Regex(it) }

        fun fixtureOccurrences(text: String): Int =
            requireNotNull(fixturePattern).findAll(key(text, compact = true)).count()

        private fun occurrences(text: String, compact: Boolean): Int {
            val candidate = key(text, compact)
            return alternatives.maxOf { words ->
                words.minOf { word -> Regex(Regex.escape(key(word, compact))).findAll(candidate).count() }
            }
        }

        private fun key(value: String, compact: Boolean): String {
            val normalized = LiveReplayOverlap.normalizedText(Normalizer.normalize(value, Normalizer.Form.NFKC))
                .lowercase(Locale.ROOT)
            return if (compact) normalized.replace(" ", "") else normalized
        }
    }

    private val recallCues = listOf(
        Cue("blue_apple", "assistant", listOf(listOf("파란 사과"), listOf("blue apple"))),
        Cue("golden_key", "assistant", listOf(listOf("황금 열쇠"), listOf("golden key"))),
    )

    private val cues = listOf(
        Cue("blue_apple_user", "user", listOf(listOf("파란 사과"), listOf("blue apple"))),
        Cue("blue_apple_assistant", "assistant", listOf(listOf("파란 사과"), listOf("blue apple"))),
        Cue("golden_key_user", "user", listOf(listOf("황금 열쇠"), listOf("golden key"))),
        Cue("golden_key_assistant", "assistant", listOf(listOf("황금 열쇠"), listOf("golden key"))),
        Cue("japan_question", "user", listOf(listOf("일본", "수도"), listOf("japan", "capital"))),
        Cue("tokyo_answer", "assistant", listOf(listOf("도쿄"), listOf("동경"), listOf("tokyo"))),
    )

    // Fixture 1 tracks the historical answer. Fixture 2 tracks the seeded recall phrase.
    private val fixtures = listOf(cues.last(), recallCues.last())
    private val directions = listOf("input" to "user", "output" to "assistant")

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
