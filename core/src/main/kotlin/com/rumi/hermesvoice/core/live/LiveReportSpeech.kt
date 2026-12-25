package com.rumi.hermesvoice.core.live

import java.util.ArrayDeque

/**
 * One delayed report on one media generation. The append receipt only starts the
 * speech deadline. A quiet, listen-only call can attribute its first output to
 * its sole speakable update; a conversational call also needs report words.
 */
class LiveReportSpeech(
    private val text: String,
    private val symbol: String? = null,
    private val label: String = "",
    private var earlierReports: Collection<String> = emptyList(),
    private val repeatedOfferedBody: Boolean = false
) {
    private val extraSymbols = symbol?.let(::visiblePoints).orEmpty().toSet()
    private val reportWords = spokenForm(text, hasYear(text))
    private val report = comparable(reportWords)
    private val wholeBody = comparable(text).length <= 16 || report.length <= 16 ||
        reportWords.split(' ').all { it in cardinalWords }
    private data class Caption(val text: String, val startMs: Long?, val endMs: Long?, val input: Boolean = false)
    private val captions = ArrayDeque<Caption>()
    private var captionLength = 0
    private var appendStartMs: Long? = null
    private var timingPending = false
    private var untimedInput = false
    private var latestInputEndMs: Long? = null
    val waitingForAppendTiming: Boolean get() = timingPending
    val offeredBody: String get() = text
    val observedWords: String get() = captions.filterNot { it.input }.joinToString("") { it.text }
    var sent = false
    var observed = false
    var mediaSequence = 0L
    var exclusive = false
    val interrupted: Boolean get() = wholeBody &&
        (untimedInput || latestInputEndMs?.let { isNewInput(it) } == true)
    var ackedAt: Long? = null
    var retryPackets: List<String>? = null
    var retrySent = 0

    /** At the actual transport offer. */
    fun arm(sequence: Long, publicTiming: Boolean) {
        mediaSequence = sequence
        appendStartMs = null
        timingPending = publicTiming
        untimedInput = false
        latestInputEndMs = null
        newTurn()
    }

    /** The read is a second stimulus for the same debt, with its own watermark and timing. */
    fun exactReadObserver(sequence: Long, publicTiming: Boolean) =
        LiveReportSpeech(text, symbol, label, earlierReports, repeatedOfferedBody).apply {
            sent = true
            arm(sequence, publicTiming)
        }

    fun newTurn() {
        captions.clear()
        captionLength = 0
    }

    /** A corrected FRAMELESS final revises words from the current caption run.
     * Require some provisional output observed after this report's handoff. */
    fun correctCaption(final: String) {
        val hasProvisional = captions.any { !it.input && it.text.isNotBlank() }
        newTurn()
        if (hasProvisional) addCaption(Caption(final, null, null))
    }

    /** A correction spanning the offer may confirm only the provisional suffix
     * received by this observer. Neither version may join it to an earlier token. */
    fun retainCorrectedSuffix(provisional: String, final: String) {
        val suffix = observedWords.trim()
        if (suffix.isEmpty() || !endsWithWholeSuffix(provisional, suffix) || !endsWithWholeSuffix(final, suffix))
            newTurn()
    }

    private fun endsWithWholeSuffix(text: String, suffix: String): Boolean {
        val start = text.lastIndexOf(suffix)
        if (start < 0) return false
        if (suffix.first().isLetterOrDigit() && start > 0 &&
            text[start - 1].let { it.isLetterOrDigit() || it == '-' || it == '\'' }) return false
        return suffixEnding.matches(text.substring(start + suffix.length))
    }

    private fun isNewInput(endMs: Long?) = endMs == null || appendStartMs?.let { endMs >= it - TIMING_TOLERANCE_MS } != false

    fun newerInput(startMs: Long? = null, endMs: Long? = startMs) {
        val inputEnd = endMs ?: startMs
        if (!isNewInput(inputEnd)) return
        exclusive = false
        if (inputEnd == null) untimedInput = true
        else latestInputEndMs = maxOf(latestInputEndMs ?: inputEnd, inputEnd)
        // A timed input delivered before the ACK may precede the offer.
        // Keep its position until the append's timeline is known.
        if (timingPending && inputEnd != null) addCaption(Caption("", startMs, inputEnd, input = true))
        else newTurn()
    }

    /** The first piece's start is the earliest possible use of this update. */
    fun appended(startMs: Long?) {
        appendStartMs = startMs
        timingPending = false
    }

    private fun eligibleOutput(startMs: Long?, endMs: Long?): Boolean {
        val append = appendStartMs ?: return true
        if (startMs == null) return true
        // Provider intervals are approximate. Overlap is eligible, as is a
        // very small gap at the estimated end of an interval.
        return (endMs ?: startMs) >= append - TIMING_TOLERANCE_MS
    }

    private fun addCaption(caption: Caption) {
        captions.addLast(caption)
        captionLength += caption.text.length
        while ((captionLength > 12000 || captions.size > 4096) && captions.size > 1)
            captionLength -= captions.removeFirst().text.length
    }

    fun matches(fragment: String, startMs: Long? = null, endMs: Long? = startMs): Boolean {
        if (!sent || fragment.isEmpty() || !eligibleOutput(startMs, endMs)) return false
        if (exclusive && fragment.isNotBlank() && (!timingPending || startMs == null)) return true
        addCaption(Caption(fragment, startMs, endMs))
        return matchesAccumulated()
    }

    /** End-of-speech inference also completes an undelimited final token.
     * If a PUBLIC receipt never arrived, this is the receipt-order fallback. */
    fun matchesAccumulated(quiet: Boolean = false, preservingContext: Collection<String>? = null,
                           distinctAssistantFinal: Boolean = false): Boolean {
        if (!sent || interrupted) return false
        val eligible = captions.toList()
        val lastInput = eligible.indexOfLast { it.input && isNewInput(it.endMs ?: it.startMs) }
        val output = eligible.drop(lastInput + 1).filter { !it.input && eligibleOutput(it.startMs, it.endMs) }
        if (!quiet && timingPending && output.any { it.startMs != null }) return false
        val raw = output.joinToString("") { it.text }
        if (exclusive && raw.isNotBlank()) return true
        val complete = if (quiet) raw else raw.replace(incompleteToken, "")
        if (matchesBody(complete, distinctAssistantFinal)) return true
        return !quiet && preservingContext != null && terminalTokenUnambiguous(raw, preservingContext) &&
            matchesBody(raw, requireWholeBody = true)
    }

    /** At a preserving end the quiet timer cannot run. Complete an ordinary
     * word only if the available context has no longer token it could be part of.
     * An undelimited number is inherently extensible (including without prior speech). */
    private fun terminalTokenUnambiguous(raw: String, context: Collection<String>): Boolean {
        val incomplete = incompleteToken.find(raw)?.value ?: return false
        val token = tokens.findAll(incomplete.lowercase()).lastOrNull()?.value ?: return false
        if (incomplete.last() == '-' || incomplete.last() == '\'' || incomplete.any(Char::isDigit) || token in cardinalWords)
            return false
        val sources = earlierReports + context + listOf(text, label, raw.dropLast(incomplete.length))
        return sources.none { prior ->
            val rawWords = tokens.findAll(prior.lowercase()).map { it.value }
            val spokenWords = sequenceOf(prior, dollarsSpoken(prior)).flatMap { form ->
                spokenForm(form, hasYear(form), nameSymbols = true).split(' ').asSequence()
            }
            (rawWords + spokenWords).any { it.length > token.length && it.startsWith(token) }
        }
    }

    private data class Comparison(val body: String, val length: Int, val phrases: Set<String>,
                                  val labelWords: String, val aliases: List<String>,
                                  val introductions: List<String>, val unlabelled: Set<String>,
                                  val earlierContext: List<String>, val currencyBody: String,
                                  val allShared: Boolean)

    private val comparisons = HashMap<Boolean, Comparison>()
    private fun comparisonFor(years: Boolean) = comparisons.getOrPut(years) { comparison(years) }

    /** Another text is given to the call to speak: from here on the words it shares with this one prove nothing. What was heard stays. */
    fun alsoOffered(other: String) {
        earlierReports = earlierReports + other
        comparisons.clear()
    }

    /** Whether any words can tell this text from the others offered: some are its own, or (a short one) no other holds it whole. */
    val distinctive: Boolean get() = comparisonFor(hasYear(text)).let { !it.allShared && it.earlierContext.isEmpty() }

    private fun comparison(years: Boolean): Comparison {
        val body = comparable(spokenForm(text, years))
        val length = minOf(body.length, 16)
        val currencyBody = comparable(spokenForm(dollarsSpoken(text), years))
        val candidates = if (length == 0) emptySet() else
            (body.windowed(length) + currencyBody.windowed(length)).toSet()
        val earlier = if (length == 0) emptyList() else earlierReports.flatMap { prior ->
            // Include ordinary currency names for earlier tails, without
            // requiring formal symbol names in a mixed report's own match.
            listOf(prior, dollarsSpoken(prior)).distinct().flatMap { form ->
                listOf(false, true).flatMap { nameSymbols ->
                    val canonical = spokenForm(form, years, nameSymbols)
                    // A previous four-digit value can be read in two groups.
                    if (years) listOf(canonical)
                    else listOf(canonical, spokenForm(canonicalYear.replace(yearDigits.replace(form.lowercase()) { match ->
                        yearPair(match.value.toLong())
                    }) { match ->
                        val base = when (match.groupValues[1]) {
                            "one thousand eight hundred" -> 1800L
                            "one thousand nine hundred" -> 1900L
                            else -> 2000L
                        }
                        val tail = numberValue(match.groupValues[2]) + numberValue(match.groupValues[3])
                        val year = base + tail
                        if (tail == 0) match.value else yearPair(year)
                    }, false, nameSymbols))
                }
            }
        }.distinct()
        val distinct = candidates.toMutableSet()
        if (!wholeBody && length > 0) {
            for (prior in earlier) {
                comparable(prior).windowed(length).forEach { distinct.remove(it) }
                if (distinct.isEmpty()) break
            }
        }
        // When no distinctive window survives, only a complete body can
        // witness, subject to the same earlier-context exclusion as a short value.
        val allShared = !wholeBody && distinct.isEmpty()
        val phrases = distinct
        val labelWords = spokenForm(label, years)
        val labelText = comparable(labelWords)
        val aliasWords = if (labelWords.startsWith("a reply from conversation "))
            labelWords.removePrefix("a reply from conversation ") else labelWords.removePrefix("conversation ")
        val aliasText = comparable(aliasWords)
        val aliasWithoutArticle = comparable(aliasWords.removePrefix("the ").removePrefix("an ").removePrefix("a "))
        val introductions = listOf(labelText, labelText.replace("fromconversation", "fromtheconversation"),
            labelText.removePrefix("a"), labelText.replace("fromconversation", "fromtheconversation").removePrefix("a"))
            .filter { it.isNotEmpty() }.distinct()
        val unlabelled = if (wholeBody) phrases else phrases.filterNot { it in labelText }.toSet()
        // A shared whole short value is still eligible on its own. When the
        // caption includes extra words that identify a previous report's
        // longer tail, those occurrences are not evidence of a new value.
        val earlierContext = if (wholeBody || allShared)
            earlier.filter { containsWholeBody(it, body) || containsWholeBody(it, currencyBody) } else emptyList()
        return Comparison(body, length, phrases, labelWords, listOf(aliasText, aliasWithoutArticle).filter { it.isNotEmpty() }.distinct(),
            introductions, unlabelled, earlierContext, currencyBody, allShared)
    }

    private fun matchesBody(raw: String, distinctAssistantFinal: Boolean = false, requireWholeBody: Boolean = false): Boolean {
        // A year reading is ambiguous with a list of numbers. Enable the
        // alternate reading only with a four-digit value on a comparison side.
        val years = hasYear(text) || hasYear(raw)
        val baseComparison = comparisonFor(years)
        // Only a known new assistant turn's accepted final separates an
        // identical offered body from its previously spoken context.
        val comparison = if (distinctAssistantFinal && repeatedOfferedBody)
            baseComparison.copy(earlierContext = emptyList()) else baseComparison
        val body = comparison.body
        if (body.isEmpty()) return false
        val words = spokenForm(raw, years)
        val compact = comparable(words)
        if (compact.isEmpty()) return false
        val introductions = comparison.introductions.mapNotNull { introduction ->
            compact.indexOf(introduction).takeIf { it >= 0 }?.let { it until it + introduction.length }
        }
        val aliases = comparison.aliases.mapNotNull { alias ->
            val start = compact.indexOf(alias)
            if (start < 0) null else {
                val aliasWords = wholeTokensInRange(words, start, start + alias.length)
                if (containsWholeBody(aliasWords, body)) start until start + alias.length else null
            }
        }
        val consumed = (introductions + aliases).minWithOrNull(compareBy<IntRange> { it.last }.thenBy { it.first })
        if (consumed != null) {
            // The body can precede the conversation name. Consume only an
            // actual introduction or a rendered alias containing whole body tokens.
            val prefix = wholeTokensInRange(words, 0, consumed.first)
            if (containsWholeBody(prefix, body, comparison.earlierContext)) return true
            var remaining = consumed.last + 1
            val index = words.indexOfFirst { c -> c.isLetterOrDigit() && --remaining == 0 }
            // Discard any remainder of the alias's last token, rather than
            // making an interior substring into a new whole token.
            if (index >= 0) {
                val afterToken = words.indexOf(' ', index + 1).takeIf { it >= 0 } ?: words.length
                val suffix = words.substring(afterToken).trim()
                return containsBody(suffix, comparison, comparison.phrases, requireWholeBody)
            }
            return false
        }
        if (comparison.introductions.any { it.startsWith(compact) } || compact in comparison.aliases ||
            (comparison.labelWords.isNotEmpty() && containsWords(comparison.labelWords, words))) return false
        return containsBody(words, comparison, comparison.unlabelled, requireWholeBody)
    }

    private fun containsBody(words: String, comparison: Comparison, phrases: Set<String>, requireWholeBody: Boolean): Boolean {
        val body = comparison.body
        val aliases = comparison.aliases.filter { it != body && body in it }
        if (wholeBody || comparison.allShared || requireWholeBody || aliases.isNotEmpty()) {
            // A later complete alias (or repeated introduction) can still
            // contain the body. Only a separate occurrence may witness it.
            val compact = comparable(words)
            val introductions = comparison.introductions.filter { it != body && body in it }
            val blocked = (aliases + introductions).flatMap { phrase ->
                val ranges = ArrayList<IntRange>()
                var at = compact.indexOf(phrase)
                while (at >= 0) {
                    ranges += at until at + phrase.length
                    at = compact.indexOf(phrase, at + 1)
                }
                ranges
            }
            // A literal dollar amount and its complete natural reading are
            // the same short body even when an earlier report used the amount.
            if (comparison.currencyBody != body && compact == comparison.currencyBody) return true
            return containsWholeBody(words, body, comparison.earlierContext, blocked) ||
                (comparison.currencyBody != body &&
                    containsWholeBody(words, comparison.currencyBody, comparison.earlierContext, blocked))
        }
        return comparable(words).windowed(comparison.length).any { it in phrases }
    }

    private fun wholeTokensInRange(words: String, start: Int, end: Int): String {
        var offset = 0
        return words.split(' ').filter { word ->
            val inside = offset >= start && offset + word.length <= end
            offset += word.length
            inside
        }.joinToString(" ")
    }

    /** Spacing may vary, but an occurrence must occupy whole transcript tokens. */
    private fun containsWholeBody(words: String, body: String, earlier: List<String> = emptyList(),
                                  blocked: List<IntRange> = emptyList()): Boolean {
        if (body.isEmpty()) return false
        val parts = words.split(' ')
        var start = 0
        for (first in parts.indices) {
            val candidate = StringBuilder()
            for (index in first until parts.size) {
                candidate.append(parts[index])
                if (candidate.length >= body.length) {
                    if (candidate.toString() == body && blocked.none { start in it && start + body.length - 1 in it }) {
                        val preceding = parts.getOrNull(first - 1)
                        val following = parts.getOrNull(index + 1)
                        val sharedContext = earlier.any {
                            (preceding != null && containsWholeBody(it, preceding + body)) ||
                                (following != null && containsWholeBody(it, body + following))
                        }
                        if (!sharedContext) return true
                    }
                    break
                }
            }
            start += parts[first].length
        }
        return false
    }

    private fun spokenForm(text: String, years: Boolean, nameSymbols: Boolean = false): String {
        val named = buildString {
            for (point in text.codePoints().toArray()) {
                if (point in extraSymbols || ((nameSymbols || extraSymbols.isNotEmpty()) && Character.getType(point) in symbolTypes)) {
                    append(' ').append(symbolName(point)).append(' ')
                } else {
                    appendCodePoint(point)
                }
            }
        }
        val words = named.lowercase()
        val grouped = if (years) yearReading.replace(words) { match ->
            val century = small.indexOf(match.groupValues[1]).takeIf { it >= 0 } ?: 20
            val decade = match.groupValues[2]
            val unit = match.groupValues[3]
            val tail = when {
                decade in small -> small.indexOf(decade)
                decade == "oh" -> 0
                else -> tens.indexOf(decade) * 10
            } + small.indexOf(unit).coerceAtLeast(0)
            (century * 100 + tail).toString()
        } else words
        return tokens.findAll(grouped).joinToString(" ") { token ->
            val word = if (token.value == "okay") "ok" else token.value
            word.toLongOrNull()?.takeIf { it >= 0 }?.let(::cardinal) ?: word
        }.replace(numberAnd, "$1 ")
    }

    companion object {
        private val suffixEnding = Regex("[\\p{P}\\s\\p{Z}]*")
        private val incompleteToken = Regex("[\\p{L}\\p{N}]+(?:[-'][\\p{L}\\p{N}]*)?\\z")
        private val tokens = Regex("[\\p{L}]+|[\\p{N}]+")
        private val small = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
        private val tens = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
        private val scales = listOf(1_000_000_000_000_000_000L to "quintillion", 1_000_000_000_000_000L to "quadrillion",
            1_000_000_000_000L to "trillion", 1_000_000_000L to "billion", 1_000_000L to "million", 1000L to "thousand", 100L to "hundred")
        private val cardinalWords = (small + tens.drop(2) + scales.map { it.second }).toSet()
        private val numberWords = (small + tens.drop(2)).joinToString("|")
        private val yearDecades = (small.drop(10) + tens.drop(2) + "oh").joinToString("|")
        private val yearUnits = small.subList(1, 10).joinToString("|")
        private val yearReading = Regex("\\b(eighteen|nineteen|twenty)[ \t]+($yearDecades)(?:[ -]+($yearUnits))?\\b")
        private val yearDigits = Regex("\\b(?:18|19|20)[0-9]{2}\\b")
        private val canonicalYear = Regex("\\b(one thousand (?:eight|nine) hundred|two thousand)(?: (?:and )?($numberWords)(?:[ -]($yearUnits))?)?\\b")
        private fun yearPair(year: Long): String {
            val tail = year % 100
            return if (tail == 0L) cardinal(year) else cardinal(year / 100) + " " +
                if (tail < 10) "oh ${cardinal(tail)}" else cardinal(tail)
        }
        private val dollars = Regex("\\\$([0-9]+)")
        private fun dollarsSpoken(text: String) = dollars.replace(text) {
            val amount = it.groupValues[1]
            "$amount ${if (amount == "1") "dollar" else "dollars"}"
        }
        private fun numberValue(word: String): Int = when {
            word in small -> small.indexOf(word)
            word.isNotEmpty() && word in tens -> tens.indexOf(word) * 10
            else -> 0
        }
        private val fourDigitYear = Regex("\\b(?:18|19|20)[0-9]{2}\\b|\\b(?:one thousand (?:eight|nine) hundred|two thousand)\\b")
        private fun hasYear(text: String) = fourDigitYear.containsMatchIn(text.lowercase())
        private const val TIMING_TOLERANCE_MS = 5L
        private val numberAnd = Regex("\\b(hundred|thousand|million|billion|trillion|quadrillion|quintillion) and (?=(?:$numberWords)\\b)")
        private val symbolTypes = setOf(Character.MATH_SYMBOL.toInt(), Character.CURRENCY_SYMBOL.toInt(),
            Character.MODIFIER_SYMBOL.toInt(), Character.OTHER_SYMBOL.toInt())

        private fun comparable(words: String) = words.filter(Char::isLetterOrDigit)
        private fun containsWords(text: String, words: String) = " $words " in " $text "

        private fun cardinal(number: Long): String {
            if (number < 20) return small[number.toInt()]
            if (number < 100) {
                val units = number % 10
                return tens[(number / 10).toInt()] + if (units == 0L) "" else " ${cardinal(units)}"
            }
            val (scale, name) = scales.first { number >= it.first }
            val remainder = number % scale
            return "${cardinal(number / scale)} $name" + if (remainder == 0L) "" else " ${cardinal(remainder)}"
        }

        private fun visiblePoints(text: String): List<Int> {
            val points = text.codePoints().toArray().toList()
            return points.filterNot { Character.isWhitespace(it) || it == 0xFE0E || it == 0xFE0F || it == 0x200D }
                .ifEmpty { points }
        }

        private fun symbolName(point: Int): String = when (point) {
            0x2705, 0x2713, 0x2714 -> "check mark"
            else -> Character.getName(point)?.lowercase() ?: "Unicode ${point.toString(16)}"
        }

        /** Keep the literal answer visible and bound its accompanying spoken hint. */
        fun spokenSymbols(text: String): String = visiblePoints(text).take(64).joinToString(" ", transform = ::symbolName)
    }
}
