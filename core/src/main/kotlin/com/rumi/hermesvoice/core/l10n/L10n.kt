package com.rumi.hermesvoice.core.l10n

/** The languages both apps are shown in. Anything else falls back to English. */
enum class AppLanguage(val tag: String) {
    ENGLISH("en"), KOREAN("ko"), JAPANESE("ja"), CHINESE_SIMPLIFIED("zh-Hans");

    companion object {
        /** The first supported language of the user's ordered language list (BCP 47 tags). Traditional Chinese is not Simplified Chinese. */
        fun of(tags: List<String>): AppLanguage = tags.firstNotNullOfOrNull(::one) ?: ENGLISH

        private fun one(tag: String): AppLanguage? {
            val parts = tag.replace('_', '-').split('-')
            return when (parts[0].lowercase()) {
                "en" -> ENGLISH
                "ko" -> KOREAN
                "ja" -> JAPANESE
                "zh" -> {
                    val rest = parts.drop(1).map { it.lowercase() }
                    val traditional = "hant" in rest || ("hans" !in rest && rest.any { it in setOf("tw", "hk", "mo") })
                    if (traditional) null else CHINESE_SIMPLIFIED
                }
                else -> null
            }
        }
    }
}

/**
 * One displayed text: its English [source] (also its key) and the three translations. `{0}`, `{1}`… are values put in as they are (names,
 * counts, the user's own words); `{0:t}` is a value that is itself app text and is translated too.
 */
class L10nRow(val source: String, val ko: String, val ja: String, val zh: String) {
    fun of(language: AppLanguage): String = when (language) {
        AppLanguage.ENGLISH -> source
        AppLanguage.KOREAN -> ko
        AppLanguage.JAPANESE -> ja
        AppLanguage.CHINESE_SIMPLIFIED -> zh
    }
}

/**
 * The apps' own texts in the user's language. English stays the text the code keeps, compares, logs and sends between Phone and Watch;
 * it is translated only where it is shown, so each device uses its own language. Never call it with a conversation title, a message, a
 * transcript or anything else a person or Hermes wrote.
 */
object L10n {
    /** Told of a text with letters that has no row; set by tests only. */
    @Volatile var onMissing: ((String) -> Unit)? = null

    private val slot = Regex("""\{(\d)(:t)?\}""")

    private class Template(val row: L10nRow) {
        val slots = slot.findAll(row.source).map { it.groupValues[1] to it.groupValues[2].isNotEmpty() }.toList()
        val head = row.source.substringBefore('{')
        val tail = row.source.substringAfterLast('}')
        val literal = slot.replace(row.source, "").length
        val regex by lazy {
            var at = 0
            val pattern = StringBuilder()
            for (match in slot.findAll(row.source)) {
                pattern.append(Regex.escape(row.source.substring(at, match.range.first))).append("(.+?)")
                at = match.range.last + 1
            }
            Regex(pattern.append(Regex.escape(row.source.substring(at))).toString(), RegexOption.DOT_MATCHES_ALL)
        }
    }

    private val exact: Map<String, L10nRow> by lazy { L10nCatalog.rows.associateBy { it.source } }

    /** Most specific first, so a general row never takes a text a closer one describes. */
    private val templates: List<Template> by lazy { L10nCatalog.rows.filter { slot.containsMatchIn(it.source) }.map(::Template).sortedByDescending { it.literal } }

    /** [source] with its `{n}` filled in from [args], in [language]. */
    fun text(source: String, language: AppLanguage, vararg args: Any?): String {
        if (args.isNotEmpty()) {
            val row = exact[source]
            if (row == null) onMissing?.invoke(source)
            return fill(row?.of(language) ?: source, language) { args.getOrNull(it)?.toString().orEmpty() }
        }
        return shown(source, language) ?: source.also { if (language != AppLanguage.ENGLISH && it.any(Char::isLetter)) onMissing?.invoke(it) }
    }

    private fun shown(source: String, language: AppLanguage): String? {
        if (language == AppLanguage.ENGLISH || source.isBlank()) return source
        exact[source]?.let { return it.of(language) }
        for (template in templates) {
            if (!source.startsWith(template.head) || !source.endsWith(template.tail)) continue
            val match = template.regex.matchEntire(source) ?: continue
            val values = template.slots.mapIndexed { index, (name, _) -> name.toInt() to match.groupValues[index + 1] }.toMap()
            return fill(template.row.of(language), language) { values[it].orEmpty() }
        }
        if ('\n' in source) return source.lines().joinToString("\n") { text(it, language) }
        return null
    }

    private fun fill(template: String, language: AppLanguage, value: (Int) -> String): String = slot.replace(template) { match ->
        val raw = value(match.groupValues[1].toInt())
        if (match.groupValues[2].isEmpty()) raw else text(raw, language)
    }
}
