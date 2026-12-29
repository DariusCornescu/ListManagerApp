package com.darius.listmanager.util

/**
 * Splits a spoken phrase that may contain several products said in one breath
 * ("lalele pâine albă ouă") into individual product segments.
 *
 * The word-window scoring is injected via [scoreOf] (backed by the catalog
 * matcher at runtime), which keeps this object pure and unit-testable without a
 * database.
 */
object PhraseSegmenter {
    private val boundaryTokens = setOf("|", "si", "plus", "apoi", "iar", "dupa", "care")
    private val fillerTokens = setOf(
        "adaug", "adauga", "adaugam", "pune", "punem", "vreau", "as", "vrea",
        "dori", "doresc", "sa", "poti", "pui", "te", "rog", "mai", "inca",
        "avem", "am", "nevoie", "imi", "trebuie", "da-mi", "noteaza", "trece",
        "ia", "de", "bucata", "bucati", "cutie", "cutii", "bax", "baxuri",
        "sticla", "sticle", "kilogram", "kilograme", "kg", "litru", "litri",
    )

    // Fillers that may also open a product's name ("cutie carton") or belong to its count.
    private val packagingTokens = setOf(
        "bucata", "bucati", "cutie", "cutii", "bax", "baxuri", "sticla", "sticle",
        "kilogram", "kilograme", "kg", "litru", "litri",
    )

    // Counted packages: "ouă 10 bucăți" is ten.
    private val countedTokens = setOf("bucata", "bucati", "buc", "cutie", "cutii", "bax", "baxuri", "sticla", "sticle")

    // "3,5" is a decimal, not two items.
    private val DECIMAL_COMMA = Regex("(?<=\\d),(?=\\d)")
    // "20 * 175", "4 x 40", "6 pe 100", "40 x 30 x 20": a size, written as one token so its
    // numbers are not read as counts. The recognizer may also write "pe" as "/" ("3,5/35").
    private val DIMENSION = Regex(
        "\\d+(?:\\.\\d+)?(?:\\s*(?:[x×*/]|\\bpe\\b)\\s*\\d+(?:\\.\\d+)?)+",
        RegexOption.IGNORE_CASE,
    )
    private val DIMENSION_SEPARATOR = Regex("\\s*(?:[x×*/]|\\bpe\\b)\\s*", RegexOption.IGNORE_CASE)
    private val DIMENSION_TOKEN = Regex("^\\d+(?:\\.\\d+)?(?:x\\d+(?:\\.\\d+)?)+$")
    // "cameră pe 26 pe 175": the first "pe" introduces the size and is not part of any name.
    private val PE_BEFORE_SIZE = Regex("\\bpe\\s+(?=\\d+(?:\\.\\d+)?x\\d)", RegexOption.IGNORE_CASE)
    // "500ml", "1.5l", "40x60cm": says how much of a product, never which one.
    private val AMOUNT_TOKEN = Regex(
        "^\\d+(?:\\.\\d+)?(?:x\\d+(?:\\.\\d+)?)*(?:ml|cl|l|g|gr|kg|mm|cm|m|w|v)$|^\\d+\\.\\d+$",
        RegexOption.IGNORE_CASE,
    )
    private val UNIT_TOKENS = setOf("kg", "kilogram", "kilograme", "litru", "litri", "l", "ml", "g", "gr", "cm", "mm", "m")
    private val LIST_SEPARATORS = Regex("[,;:\\n]+")
    private val WHITESPACE = Regex("\\s+")

    private fun joinDimensions(text: String): String =
        DIMENSION.replace(text) { it.value.split(DIMENSION_SEPARATOR).joinToString("x") }

    private fun tokenize(text: String): List<String> = joinDimensions(text.replace(DECIMAL_COMMA, "."))
        .replace(PE_BEFORE_SIZE, "")
        .replace(LIST_SEPARATORS, " | ")
        .trim()
        .split(WHITESPACE)
        .map { it.trim('.', '!', '?') }
        .filter { it.isNotBlank() }

    private fun isAmount(token: String): Boolean = AMOUNT_TOKEN.matches(token) || isDimension(token)

    /** How the counts of a phrase follow their products: not at all, or with or without a unit. */
    private enum class CountsFollow { NO, WITH_UNIT, BARE }

    /**
     * "pâine 2 lapte 3": a phrase that opens with a product and closes with a count has each
     * count after its product. One that opens with a count has them before.
     */
    private fun countsFollow(tokens: List<String>): CountsFollow {
        val words = tokens.map(TextNorm::normalize)
        fun isPolite(word: String) = word in fillerTokens && word !in packagingTokens
        val from = words.indexOfFirst { !isPolite(it) }
        val to = words.indexOfLast { !isPolite(it) }
        if (from < 0 || from == to || SpokenQuantity.isQuantityToken(words[from])) return CountsFollow.NO
        return when {
            words[to] in countedTokens && SpokenQuantity.isQuantityToken(words[to - 1]) -> CountsFollow.WITH_UNIT
            words[to].toIntOrNull()?.let { it > 0 } == true ||
                SpokenQuantity.unambiguousNumberWords(listOf(words[to])) != null -> CountsFollow.BARE
            else -> CountsFollow.NO
        }
    }

    /** [number] tokens of a count, out of [used] with its unit. A [measure] is not a count. */
    private class CountAfter(val number: Int, val used: Int, val measure: Boolean)

    /**
     * A count said after its product: "2" in "pâine 2 și lapte 3", "10 bucăți" in "ouă 10
     * bucăți", or the measure "5 kg" in "adeziv 5 kg". Unless the counts of the whole phrase
     * [follow] their products, it is null when nothing ends or separates the phrase there,
     * because in "pâine 2 cutii lapte" the count belongs to the milk.
     */
    private fun countAfterProduct(tokens: List<String>, at: Int, product: Part?, follow: CountsFollow): CountAfter? {
        if (product == null || SpokenQuantity.hasExplicitPrefix(product.text)) return null
        val rest = tokens.subList(at, tokens.size)
        // A package after "o" or "nouă" leaves no doubt that they count.
        val packageFollows = follow == CountsFollow.WITH_UNIT &&
            rest.getOrNull(1)?.let { TextNorm.normalize(it) in countedTokens } == true
        val used = if (rest.first().toIntOrNull()?.let { it > 0 } == true) {
            1
        } else {
            SpokenQuantity.unambiguousNumberWords(rest.map(TextNorm::normalize))?.second
                ?: if (packageFollows && SpokenQuantity.isQuantityToken(rest.first())) 1 else return null
        }
        fun endsAt(index: Int) = index >= rest.size || TextNorm.normalize(rest[index]) in boundaryTokens
        return when {
            endsAt(used) -> CountAfter(used, used, measure = false)
            follow == CountsFollow.WITH_UNIT && TextNorm.normalize(rest[used]) in countedTokens ->
                CountAfter(used, used + 1, measure = false)
            follow != CountsFollow.NO && TextNorm.normalize(rest[used]) in UNIT_TOKENS ->
                CountAfter(used + 1, used + 1, measure = true)
            follow == CountsFollow.BARE -> CountAfter(used, used, measure = false)
            !endsAt(used + 1) -> null
            TextNorm.normalize(rest[used]) in countedTokens -> CountAfter(used, used + 1, measure = false)
            TextNorm.normalize(rest[used]) in UNIT_TOKENS -> CountAfter(used + 1, used + 1, measure = true)
            else -> null
        }
    }

    internal fun isDimension(token: String): Boolean = DIMENSION_TOKEN.matches(token)

    private fun isPlainWord(token: String): Boolean = token.length >= 3 && token.all { it.isLetter() }

    /**
     * One part of an utterance. [matched] is false for words no product was found for, and
     * [continues] tells that nothing separated it from the part before: no "și", no comma,
     * no count.
     */
    internal data class Part(val text: String, val matched: Boolean, val continues: Boolean)

    /** The texts of [parts]. */
    fun segment(
        text: String,
        threshold: Double,
        maxWindow: Int = 4,
        strays: (window: String, word: String, rest: String) -> Boolean = { _, _, _ -> false },
        isOneProduct: (window: String) -> Boolean = { false },
        namesAPack: (window: String, count: String) -> Boolean = { _, _ -> false },
        scoreOf: (String) -> Double
    ): List<String> =
        parts(text, threshold, maxWindow, strays, isOneProduct, namesAPack, scoreOf).map { it.text }

    /**
     * Greedily segment [text]. At each position, evaluate windows of 1..[maxWindow]
     * words and pick the one with the highest [scoreOf] that clears [threshold];
     * on ties the longer window wins, so full product names ("pâine albă") beat
     * their prefixes ("pâine"). Consecutive words that match nothing are grouped
     * into a single leftover segment (resolved later, usually as Unknown).
     *
     * [strays] tells whether a word at the edge of a window rides along without being part of
     * its match: the window's product does not contain the word, and the [rest] of the window
     * is matched by that same product. Such a word is left out when that helps: at the start
     * when unmatched words come right before it and the rest scores higher on its own
     * ("perie sârmă săpun vase" must not take "sârmă" into "săpun vase"), at the end when the
     * word starts a product of its own ("cui" in "roată 26x175 cui 3x35").
     *
     * [namesAPack] tells that the window's product has that count of pieces in its own name.
     *
     * [isOneProduct] tells that a single product has all the words of a window. Such a window
     * is not cut, even when its first word alone scores higher because it is some product's
     * alias: "surub metric cap" is not "surub" and something else.
     *
     * Words that join products ("și", "plus") or only introduce them ("vreau") are dropped
     * unless the match is better with them, as in "sare și piper".
     */
    internal fun parts(
        text: String,
        threshold: Double,
        maxWindow: Int = 4,
        strays: (window: String, word: String, rest: String) -> Boolean = { _, _, _ -> false },
        isOneProduct: (window: String) -> Boolean = { false },
        namesAPack: (window: String, count: String) -> Boolean = { _, _ -> false },
        scoreOf: (String) -> Double
    ): List<Part> {
        val tokens = tokenize(text)
        if (tokens.isEmpty()) return emptyList()

        val segments = mutableListOf<Part>()
        val leftover = mutableListOf<String>()
        // Whether something separated the next part from the one before it.
        var separated = true
        // After "de", what comes next describes the part before it: "suc de mere".
        var describes = false
        fun add(text: String, matched: Boolean) {
            val before = segments.lastOrNull()
            if (describes && before != null) {
                segments[segments.lastIndex] =
                    before.copy(text = "${before.text} de $text", matched = before.matched || matched)
            } else {
                segments.add(Part(text, matched, continues = !separated))
            }
            describes = false
            separated = false
        }
        var quantityPrefix: String? = null
        var i = 0
        val follow = countsFollow(tokens)

        /**
         * How many of the [len] words at [from] name the product, without a count the window
         * took in: "pensule 4 bucăți" is four, unless the product is sold as "4 buc". A bare
         * number stays, since it may as well be a size: "wd 40".
         */
        fun nameLength(from: Int, len: Int): Int {
            if (follow != CountsFollow.WITH_UNIT) return len
            val at = (from + 1 until from + len).firstOrNull { at ->
                SpokenQuantity.isQuantityToken(tokens[at]) &&
                    tokens.getOrNull(at + 1)?.let { TextNorm.normalize(it) in countedTokens } == true
            } ?: return len
            val window = tokens.subList(from, from + len).joinToString(" ")
            // With more of the name after the package, the count is inside the name.
            val closes = at + 2 >= from + len
            val inTheName = if (closes) namesAPack(window, tokens[at]) else isOneProduct(window)
            return if (inTheName) len else at - from
        }

        fun isJoiner(at: Int) = TextNorm.normalize(tokens[at]) in boundaryTokens
        fun isFiller(at: Int) = TextNorm.normalize(tokens[at]) in fillerTokens
        fun bestScoreFrom(at: Int): Double =
            (1..minOf(maxWindow, tokens.size - at)).maxOfOrNull { scoreOf(tokens.subList(at, at + it).joinToString(" ")) }
                ?: Double.NEGATIVE_INFINITY

        /** Whether the word at [i] only leads to the product after it: "si" in "si lapte". */
        fun onlyLeadsOn(): Boolean {
            val opensProduct = quantityPrefix == null && TextNorm.normalize(tokens[i]) in packagingTokens
            if (opensProduct || (!isJoiner(i) && !isFiller(i))) return false
            val next = (i + 1 until tokens.size).firstOrNull { !isJoiner(it) && !isFiller(it) } ?: return false
            return bestScoreFrom(next).let { it >= threshold && it >= bestScoreFrom(i) }
        }

        while (i < tokens.size) {
            val afterAnotherPart = quantityPrefix == null && (leftover.isNotEmpty() || (segments.isNotEmpty() && !separated))
            if (afterAnotherPart && i + 1 < tokens.size && TextNorm.normalize(tokens[i]) == "de" && !isJoiner(i + 1)) {
                if (leftover.isNotEmpty()) {
                    add(leftover.joinToString(" "), matched = false)
                    leftover.clear()
                }
                describes = true
                i++
                if (SpokenQuantity.isQuantityToken(tokens[i])) {
                    // "cuie de 5" says which nails, not how many.
                    add(tokens[i], matched = false)
                    i++
                }
                continue
            }
            // Words no product was found for keep their own count when counts follow.
            val unmatched = leftover.takeIf { follow != CountsFollow.NO && it.isNotEmpty() }
                ?.let { Part(it.joinToString(" "), matched = false, continues = !separated) }
            val countAfter = if (quantityPrefix == null && (leftover.isEmpty() || unmatched != null)) {
                val product = unmatched
                    ?: segments.lastOrNull()?.takeIf { !separated && (it.matched || follow != CountsFollow.NO) }
                countAfterProduct(tokens, i, product, follow)
            } else {
                null
            }
            if (countAfter != null) {
                if (unmatched != null) {
                    add(unmatched.text, matched = false)
                    leftover.clear()
                }
                val said = tokens.subList(i, i + countAfter.number).joinToString(" ")
                if (countAfter.measure) {
                    // To be compared with the product's own.
                    add(said, matched = false)
                } else {
                    val product = segments.last()
                    segments[segments.lastIndex] = product.copy(text = "$said ${product.text}")
                    separated = true
                }
                i += countAfter.used
                continue
            }
            if (quantityPrefix == null && SpokenQuantity.isQuantityToken(tokens[i])) {
                if (leftover.isNotEmpty()) {
                    add(leftover.joinToString(" "), matched = false)
                    leftover.clear()
                }
                separated = true
                // A count may be several words: "douazeci si cinci", "doua sute".
                val used = SpokenQuantity.leadingTokenCount(tokens.subList(i, tokens.size)).coerceAtLeast(1)
                quantityPrefix = tokens.subList(i, i + used).joinToString(" ")
                i += used
                continue
            }

            if (onlyLeadsOn()) {
                if (leftover.isNotEmpty()) {
                    add(leftover.joinToString(" "), matched = false)
                    leftover.clear()
                }
                separated = true
                i++
                continue
            }

            var bestLen = 0
            var bestScore = Double.NEGATIVE_INFINITY
            val maxLen = minOf(maxWindow, tokens.size - i)
            for (len in 1..maxLen) {
                val window = tokens.subList(i, i + len).joinToString(" ")
                // An amount alone names no product, however well "3l" matches one.
                val s = if (tokens.subList(i, i + len).all(::isAmount)) 0.0 else scoreOf(window)
                if (s > bestScore || (s == bestScore && len > bestLen)) {
                    bestScore = s
                    bestLen = len
                }
            }
            if (bestScore >= threshold) {
                bestLen = (maxLen downTo bestLen + 1).firstOrNull { len ->
                    // A number at the end may count the next product: "iaurt natural 2 pâine".
                    !SpokenQuantity.isQuantityToken(tokens[i + len - 1]) &&
                        (i until i + len).none(::isJoiner) && isOneProduct(tokens.subList(i, i + len).joinToString(" "))
                } ?: bestLen
                bestLen = nameLength(i, bestLen)
            }
            fun window(from: Int, len: Int) = tokens.subList(from, from + len).joinToString(" ")
            // A word that only rides along in front of a better match belongs with the
            // unmatched words before it ("perie | sârmă săpun vase" -> "perie sârmă"). Codes and
            // two-letter bits are left alone: they name one variant even when a sibling wins.
            val strayFirstWord = leftover.isNotEmpty() && bestLen > 1 && isPlainWord(tokens[i]) &&
                scoreOf(window(i + 1, bestLen - 1)) > bestScore &&
                strays(window(i, bestLen), tokens[i], window(i + 1, bestLen - 1))
            if (bestLen > 0 && bestScore >= threshold && !strayFirstWord) {
                // A last word that is not part of the product and starts one of its own goes to it.
                while (bestLen > 1) {
                    val last = i + bestLen - 1
                    if (isDimension(tokens[last]) || scoreOf(window(i, bestLen - 1)) < threshold) break
                    if (!strays(window(i, bestLen), tokens[last], window(i, bestLen - 1))) break
                    // ...really starts it, not only rides along in front of it.
                    val startsAProduct = (1..minOf(maxWindow, tokens.size - last)).any { len ->
                        scoreOf(window(last, len)) >= threshold &&
                            (len == 1 || !strays(window(last, len), tokens[last], window(last + 1, len - 1)))
                    }
                    if (!startsAProduct) break
                    bestLen--
                }
                if (leftover.isNotEmpty()) {
                    add(leftover.joinToString(" "), matched = false)
                    leftover.clear()
                }
                // A size right after a product describes that product ("cameră 26x1.75"),
                // unless a misheard size would push the match under the threshold.
                if (i + bestLen < tokens.size && isDimension(tokens[i + bestLen])) {
                    val withSize = tokens.subList(i, i + bestLen + 1).joinToString(" ")
                    if (scoreOf(withSize) >= threshold) bestLen++
                }
                val matched = tokens.subList(i, i + bestLen).joinToString(" ")
                add(listOfNotNull(quantityPrefix, matched).joinToString(" "), matched = true)
                quantityPrefix = null
                i += bestLen
            } else if (TextNorm.normalize(tokens[i]) in boundaryTokens) {
                if (leftover.isNotEmpty()) {
                    add(leftover.joinToString(" "), matched = false)
                    leftover.clear()
                }
                separated = true
                i++
            } else if (TextNorm.normalize(tokens[i]) in fillerTokens) {
                i++
            } else {
                quantityPrefix?.let {
                    leftover.add(it)
                    quantityPrefix = null
                }
                leftover.add(tokens[i])
                i++
            }
        }
        quantityPrefix?.let { leftover.add(it) }
        if (leftover.isNotEmpty()) add(leftover.joinToString(" "), matched = false)
        return segments
    }
}
