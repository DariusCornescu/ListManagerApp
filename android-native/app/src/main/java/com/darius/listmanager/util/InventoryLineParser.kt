package com.darius.listmanager.util

import kotlin.math.roundToLong

/**
 * Result of parsing one spoken inventory line ("lapte zuzu 5 4 lei 50").
 * Missing/unparseable fields are null; the UI shows them blank for manual fill.
 */
data class ParsedInventoryLine(
    val nameText: String,
    val quantity: Double?,
    val priceBani: Long?
)

/**
 * Pure parser for spoken inventory lines in the fixed order
 * product -> quantity -> price (Romanian speech-recognizer output).
 *
 * Only the TRAILING numeric region of the line is interpreted as qty/price;
 * tokens like "2l" or "1.5%" are not pure numbers, so numbers inside product
 * names never leak into the amounts. First trailing amount = quantity, second
 * = price; a single amount carrying a money marker (lei/bani) is the price.
 * Number WORDS in the trailing region count as digits ("lapte cinci 4 lei"), because the
 * recognizer often returns them that way. Words that are also ordinary Romanian ("o", "un",
 * "nouă" as in "pâine nouă") stay part of the name.
 *
 * Units said after a number belong to it: "lapte 2 litri 5 lei" is quantity 2. A size the
 * product is sold in stays in the name: always for grams and the like ("suc 500 ml 10"), and
 * for litres or kilos when a quantity still follows ("lapte 1 litru 5 4 lei", "cola 2 litri 6
 * sticle"). A size said after the quantity ("apă 6 sticle de 2 litri 3 lei") joins the name too.
 *
 * With a [nameScorer] (catalog match score in 0..1), the split becomes
 * catalog-aware: the name may swallow leading tokens of the numeric region
 * when a longer candidate matches the catalog with high confidence, so names
 * ending in a bare number ("cuie de 5") keep it instead of losing it to the
 * quantity. Without a scorer (or no confident match) behavior is unchanged.
 */
object InventoryLineParser {

    /** Said after a number, these mean how many. "Bucata" is not here: "5 bucata" is a price. */
    private val COUNT_UNITS = setOf("buc", "bucată", "bucati", "bucăți")
    private val FILLER = COUNT_UNITS + setOf(
        "de", "la", "bucata",
        // "5 lei litrul"
        "litrul", "kilogramul", "kilul", "metrul",
    )
    private val CURRENCY = setOf("lei", "leu", "ron")
    private val SUBUNIT = setOf("bani", "ban")
    private val COMMA_WORD = setOf("virgula", "virgulă")
    private val AND = setOf("si", "și")

    /** Said after the number, these describe the product, never how many there are. */
    private val SIZE_UNITS = setOf("ml", "cl", "g", "gr", "gram", "grame", "mm", "cm", "w", "v")
    private val MEASURE_UNITS = setOf(
        "l", "litru", "litri", "kg", "kil", "kile", "kilogram", "kilograme", "m", "metru", "metri",
    )
    /** Also products of their own ("saci menajeri"), so they count only when no name follows. */
    private val PACK_UNITS = setOf(
        "cutie", "cutii", "sticla", "sticlă", "sticle", "pachet", "pachete", "bax", "baxuri",
        "sac", "saci", "punga", "pungă", "pungi", "doza", "doză", "doze", "borcan", "borcane",
        "rola", "rolă", "role", "set", "seturi", "naveta", "navetă", "navete", "palet", "paleți", "paleti",
    )

    private val NUMBER = Regex("^\\d+([.,]\\d+)?$")

    /** Minimum catalog score for a longer name candidate to override the default split. */
    private const val CATALOG_OVERRIDE_THRESHOLD = 0.82

    /** [counted] marks "6 sticle" or "10 bucăți", which can never be a price. */
    private data class Amount(val value: Double, val money: Boolean, val counted: Boolean)

    fun parse(text: String, nameScorer: ((String) -> Double)? = null): ParsedInventoryLine? {
        val tokens = withSizeBeforeQuantity(
            withSpokenDecimalsJoined(
                withTrailingNumberWordsAsDigits(
                    text.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
                )
            )
        )
        if (tokens.isEmpty()) return null

        // 1. Trailing numeric region: scan from the end while tokens are pure
        //    numbers or known money/unit/filler words.
        var start = tokens.size
        while (start > 0 && isRegionToken(tokens, start - 1)) start--
        if (tokens.subList(start, tokens.size).none { isNumber(it) }) {
            // no numbers at the end -> the whole line is a product name
            return ParsedInventoryLine(tokens.joinToString(" "), quantity = null, priceBani = null)
        }

        // 1b. Catalog-aware override: let the name grow into the numeric region
        //     ("cuie" -> "cuie de 5") when a candidate matches the catalog with
        //     high confidence. Ties prefer the longer name.
        var splitAt = afterSizeInName(tokens, start)
        if (nameScorer != null && start < tokens.size) {
            var bestScore = 0.0
            var bestAt = -1
            for (i in start..tokens.size) {
                val candidate = tokens.subList(0, i).joinToString(" ")
                if (candidate.isBlank()) continue
                val score = nameScorer(candidate)
                if (score >= bestScore) {
                    bestScore = score
                    bestAt = i
                }
            }
            if (bestScore >= CATALOG_OVERRIDE_THRESHOLD && bestAt > splitAt) {
                splitAt = bestAt
            }
        }

        val region = tokens.subList(splitAt, tokens.size)
        val nameText = tokens.subList(0, splitAt).joinToString(" ")
        if (region.none { isNumber(it) }) {
            // the catalog consumed every trailing number ("cuie de 5" alone)
            return ParsedInventoryLine(nameText, quantity = null, priceBani = null)
        }

        // 2. Collapse the region into amounts (left to right).
        val amounts = amountsIn(region)

        // 3. Fixed order: first = quantity, second = price. A single
        //    money-marked amount is the price (qty missing).
        val quantity: Double?
        val priceLei: Double?
        when {
            amounts.size >= 2 -> {
                quantity = amounts[0].value
                priceLei = amounts.drop(1).firstOrNull { !it.counted }?.value
            }
            amounts.size == 1 && amounts[0].money -> { quantity = null; priceLei = amounts[0].value }
            amounts.size == 1 -> { quantity = amounts[0].value; priceLei = null }
            else -> { quantity = null; priceLei = null }
        }

        return ParsedInventoryLine(
            nameText = nameText,
            quantity = quantity,
            priceBani = priceLei?.let { (it * 100).roundToLong() }
        )
    }

    /** Where the name ends when "1 litru" in "lapte 1 litru 5 4 lei" is the size, not the quantity. */
    private fun afterSizeInName(tokens: List<String>, start: Int): Int {
        val number = (start until tokens.size).first { isNumber(tokens[it]) }
        if (tokens.getOrNull(number + 1) !in MEASURE_UNITS) return start
        val afterUnit = number + 2
        val rest = amountsIn(tokens.subList(afterUnit, tokens.size))
        return if (rest.size >= 2 || rest.firstOrNull()?.counted == true) afterUnit else start
    }

    /** "1 virgulă 5" -> "1,5". */
    private fun withSpokenDecimalsJoined(tokens: List<String>): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val fraction = tokens.getOrNull(i + 2)
            if (isWhole(tokens[i]) && tokens.getOrNull(i + 1) in COMMA_WORD && fraction != null && isWhole(fraction)) {
                result += "${tokens[i]},$fraction"
                i += 3
            } else {
                result += tokens[i]
                i++
            }
        }
        return result
    }

    /**
     * Moves a size said after the quantity next to the name, where [parse] expects it:
     * "suc 6 sticle de 500 ml 4 lei" -> "suc 500 ml 6 sticle 4 lei". Left alone when what
     * follows could make the first number part of the name ("cablu 3 2,5 mm 10").
     */
    private fun withSizeBeforeQuantity(tokens: List<String>): List<String> {
        for (quantity in 1 until tokens.size) {
            if (!isNumber(tokens[quantity])) continue
            val unit = tokens.getOrNull(quantity + 1)?.takeIf { it in COUNT_UNITS || it in PACK_UNITS }
            var size = if (unit != null) quantity + 2 else quantity + 1
            if (tokens.getOrNull(size) == "de") size++
            val isSize = size + 1 < tokens.size && isNumber(tokens[size]) &&
                (tokens[size + 1] in SIZE_UNITS || tokens[size + 1] in MEASURE_UNITS)
            if (!isSize) continue

            val rest = tokens.subList(size + 2, tokens.size)
            val after = amountsIn(rest)
            val onlyThePriceFollows = rest.indices.all { isRegionToken(tokens, size + 2 + it) } &&
                (after.isEmpty() || after.size == 1 && (unit != null || after[0].money))
            if (onlyThePriceFollows) {
                return tokens.subList(0, quantity) + tokens.subList(size, size + 2) +
                    listOf(tokens[quantity], unit ?: "buc") + rest
            }
        }
        return tokens
    }

    private fun amountsIn(region: List<String>): List<Amount> {
        val amounts = mutableListOf<Amount>()
        var i = 0
        while (i < region.size) {
            val t = region[i]
            if (!isNumber(t)) { i++; continue }
            var value = numberOf(t)
            var money = false
            var consumed = 1
            val next = region.getOrNull(i + 1)
            val next2 = region.getOrNull(i + 2)
            when {
                // "4 lei (și) 50 (de) (bani)" -> 4.50, "4 lei" -> 4.00
                next != null && next in CURRENCY -> {
                    money = true
                    consumed = 2
                    val fraction = if (next2 in AND) i + 3 else i + 2
                    if (region.getOrNull(fraction)?.let(::isNumber) == true) {
                        value += numberOf(region[fraction]) / 100.0
                        consumed = subunitAfter(region, fraction + 1) - i
                    }
                }
                // "50 (de) bani" -> 0.50
                subunitAfter(region, i + 1) > i + 1 -> {
                    value /= 100.0
                    money = true
                    consumed = subunitAfter(region, i + 1) - i
                }
            }
            amounts.add(Amount(value, money, counted = next in COUNT_UNITS || next in PACK_UNITS))
            i += consumed
        }
        return amounts
    }

    /** The index after "bani" or "de bani" at [from], or [from] when neither is there. */
    private fun subunitAfter(tokens: List<String>, from: Int): Int {
        val at = if (tokens.getOrNull(from) == "de") from + 1 else from
        return if (tokens.getOrNull(at) in SUBUNIT) at + 1 else from
    }

    /** Whether the token at [i] can belong to the quantity and price at the end of a line. */
    private fun isRegionToken(tokens: List<String>, i: Int): Boolean {
        val t = tokens[i]
        val next = tokens.getOrNull(i + 1)
        val afterNumber = i > 0 && isNumber(tokens[i - 1])
        return when {
            isNumber(t) -> next !in SIZE_UNITS
            t in FILLER || t in CURRENCY || t in SUBUNIT || t in COMMA_WORD -> true
            // "2 kg", or "5 lei kg"
            t in MEASURE_UNITS -> afterNumber || (i > 0 && tokens[i - 1] in CURRENCY)
            t in PACK_UNITS -> {
                val following = tokens.drop(i + 1).firstOrNull { it !in FILLER }
                afterNumber && (following == null || isNumber(following) || following in AND)
            }
            // "4 lei și 50 de bani", but not "4 lei și 3 pâini"
            t in AND -> i > 0 && tokens[i - 1] in CURRENCY && next != null && isNumber(next) &&
                (i + 2 == tokens.size || subunitAfter(tokens, i + 2) > i + 2)
            else -> false
        }
    }

    /**
     * Rewrites number words at the end of a line as digits, leaving the name alone. A number
     * word followed by a plain word ("lapte cinci stele") is part of the name.
     */
    private fun withTrailingNumberWordsAsDigits(tokens: List<String>): List<String> {
        fun isRegionWord(t: String) =
            isNumber(t) || t in FILLER || t in CURRENCY || t in SUBUNIT || t in COMMA_WORD ||
                t in SIZE_UNITS || t in MEASURE_UNITS || t in PACK_UNITS

        val result = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val normalized = tokens.subList(i, tokens.size).map(TextNorm::normalize)
            val spoken = SpokenQuantity.unambiguousNumberWords(normalized)
            if (spoken != null) {
                val (value, used) = spoken
                val after = tokens.subList(i + used, tokens.size)
                val restIsRegion = after.indices.all { index ->
                    val rest = normalized.subList(used + index, normalized.size)
                    isRegionWord(after[index]) || SpokenQuantity.unambiguousNumberWords(rest) != null ||
                        isInsideSpokenNumber(normalized, used + index)
                }
                if (restIsRegion) {
                    result += value.toString()
                    i += used
                    continue
                }
            }
            result += tokens[i]
            i++
        }
        return result
    }

    /** "si" or a word that continues a number, such as the "cinci" in "douazeci si cinci". */
    private fun isInsideSpokenNumber(normalized: List<String>, index: Int): Boolean =
        normalized[index] == "si" && index + 1 < normalized.size &&
            (isNumber(normalized[index + 1]) ||
                SpokenQuantity.unambiguousNumberWords(normalized.subList(index + 1, normalized.size)) != null)

    /**
     * Split one fluently-spoken utterance into raw line segments, so dictation
     * needs NO forced pauses: a new line starts where, after the numeric region
     * of the previous line, a plain word appears again ("lapte 2 6 lei pâine 3"
     * -> ["lapte 2 6 lei", "pâine 3"]). Money/unit/filler words count as region only
     * AFTER a number was seen, so fillers inside names ("lapte de vacă") don't
     * split. An "și" between two lines belongs to neither. The last segment may still
     * be incomplete (mid-speech).
     */
    fun segmentLines(text: String): List<String> {
        val tokens = text.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()

        val segments = mutableListOf<String>()
        fun add(line: List<String>) {
            val words = if (segments.isNotEmpty() && line.first() in AND) line.drop(1) else line
            if (words.isNotEmpty()) segments.add(words.joinToString(" "))
        }
        var segStart = 0
        var inRegion = false
        for (i in tokens.indices) {
            // "6 sticle de 500 ml": a size said after the quantity is still this line.
            val regionToken = isRegionToken(tokens, i) ||
                (tokens[i] in SIZE_UNITS && i > 0 && isNumber(tokens[i - 1]))
            when {
                isNumber(tokens[i]) -> inRegion = inRegion || regionToken
                inRegion && regionToken -> {
                    // still part of the current line's numeric region
                }
                else -> {
                    // a plain word: starts/continues a name; if numbers already
                    // ended a line, this word begins the NEXT line
                    if (inRegion) {
                        add(tokens.subList(segStart, i))
                        segStart = i
                        inRegion = false
                    }
                }
            }
        }
        add(tokens.subList(segStart, tokens.size))
        return segments
    }

    /** [segmentLines] + [parse] per segment: one fluent breath -> many lines. */
    fun parseMultiple(
        text: String,
        nameScorer: ((String) -> Double)? = null
    ): List<ParsedInventoryLine> =
        segmentLines(text).mapNotNull { parse(it, nameScorer) }

    private fun isNumber(t: String) = NUMBER.matches(t)

    private fun isWhole(t: String) = t.all { it in '0'..'9' }

    private fun numberOf(t: String) = t.replace(',', '.').toDouble()
}
