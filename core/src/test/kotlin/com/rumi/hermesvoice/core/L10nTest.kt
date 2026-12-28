package com.rumi.hermesvoice.core

import com.rumi.hermesvoice.core.l10n.AppLanguage
import com.rumi.hermesvoice.core.l10n.L10n
import com.rumi.hermesvoice.core.l10n.L10nCatalog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The catalog is whole, the two apps draw only texts it has, and the language follows the device's list. */
class L10nTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }
    private val slot = Regex("""\{\d(:t)?\}""")
    private val literal = """"((?:[^"\\]|\\.)*)""""

    private fun sources() = listOf("phone", "watch", "android-shared").flatMap { module ->
        File(root, "$module/src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
    }

    private fun unescape(text: String) = text.replace("\\n", "\n").replace("\\\"", "\"").replace("\\$", "$").replace("\\\\", "\\")

    @Test fun everyRowHasAllLanguagesAndTheSameSlots() {
        val problems = L10nCatalog.rows.flatMap { row ->
            listOf("ko" to row.ko, "ja" to row.ja, "zh" to row.zh).mapNotNull { (language, text) ->
                when {
                    text.isBlank() -> "$language blank: ${row.source}"
                    slot.findAll(text).map { it.value }.toSet() != slot.findAll(row.source).map { it.value }.toSet() -> "$language slots: ${row.source}"
                    else -> null
                }
            }
        }
        assertEquals(emptyList<String>(), problems)
        val twice = L10nCatalog.rows.groupBy { it.source }.filterValues { rows -> rows.map { Triple(it.ko, it.ja, it.zh) }.distinct().size > 1 }.keys
        assertEquals("one text, one translation", emptySet<String>(), twice)
    }

    @Test fun everyTranslatedLiteralIsInTheCatalog() {
        val known = L10nCatalog.rows.map { it.source }.toSet()
        // StatusText translates what it is given, so its literals need a row like those of tr.
        val call = Regex("""\b(?:tr|StatusText)\(\s*$literal""")
        val unknown = sources().flatMap { file -> call.findAll(file.readText()).map { unescape(it.groupValues[1]) }.filter { it !in known }.map { "${file.name}: $it" } }
        assertEquals(emptyList<String>(), unknown)
    }

    @Test fun noScreenTextIsDrawnUntranslated() {
        val bare = Regex("""(?:\bText\(|\bcontentDescription = |\bsetContentTitle\(|\bsetContentText\(|\baddAction\(0, ?|\bcreateChooser\(\w+, ?)$literal""")
        val left = sources().flatMap { file ->
            bare.findAll(file.readText()).map { it.groupValues[1] }
                .filter { text -> text.replace(Regex("""\$\{[^}]*\}|\$\w+"""), "").replace("Hermes Voice", "").any(Char::isLetter) }
                .map { "${file.name}: $it" }
        }
        assertEquals(emptyList<String>(), left)
    }

    @Test fun theFirstSupportedLanguageOfTheDeviceIsUsed() {
        for ((tags, language) in listOf(
            listOf("ko-KR") to AppLanguage.KOREAN, listOf("ja-JP") to AppLanguage.JAPANESE, listOf("en-GB") to AppLanguage.ENGLISH,
            listOf("zh-Hans-CN") to AppLanguage.CHINESE_SIMPLIFIED, listOf("zh-CN") to AppLanguage.CHINESE_SIMPLIFIED, listOf("zh") to AppLanguage.CHINESE_SIMPLIFIED,
            listOf("zh-Hans-HK") to AppLanguage.CHINESE_SIMPLIFIED, listOf("zh-Hant-TW", "ja-JP") to AppLanguage.JAPANESE, listOf("zh-TW") to AppLanguage.ENGLISH,
            listOf("fr-FR", "ko-KR") to AppLanguage.KOREAN, listOf("fr-FR") to AppLanguage.ENGLISH, emptyList<String>() to AppLanguage.ENGLISH,
        )) assertEquals("$tags", language, AppLanguage.of(tags))
    }

    @Test fun englishIsTheTextItselfAndUnknownWordsAreLeftAlone() {
        assertEquals("Anything at all", L10n.text("Anything at all", AppLanguage.ENGLISH))
        assertEquals("quarterly zebra memo", L10n.text("quarterly zebra memo", AppLanguage.KOREAN))
        assertEquals("a \$1 \\ b", L10n.text("{0} b", AppLanguage.ENGLISH, "a \$1 \\"))
        assertTrue(L10nCatalog.rows.isNotEmpty())
    }
}
