package com.darius.listmanager.util

import com.darius.listmanager.data.local.entity.ProductEntity

/**
 * Whether the best match may be used without asking.
 *
 * A high score is not enough: "surub 4x400" scores 0.92 against "Surub 4x40", and with
 * several kinds of 4x40 screws the highest score is only the shortest name. The match has to
 * account for everything that was said, and be the only product that does.
 */
internal object AutoAddPolicy {
    /** Words that join others and are often said, or left out, regardless of the name. */
    private val JOINING_WORDS = setOf(
        "de", "cu", "la", "pe", "din", "pentru", "in", "si", "sau", "fara", "buc", "bucata", "bucati", "set",
    )

    private const val THRESHOLD = 0.82

    /** Whether [name] says it holds [count] pieces: "Pensule set 4 buc" and "4". */
    fun isSoldAs(name: String, count: String): Boolean =
        Regex("(?<![\\d.x])${Regex.escape(count)}\\s*(buc|bucati|bucata|cutii|cutie|bax|baxuri|sticle)\\b")
            .containsMatchIn(TextNorm.normalize(name))

    /** Enough for the only product with every word said: long names score low. */
    private const val ONLY_COMPLETE_THRESHOLD = 0.60

    // Variants that differ only in a supplier code ("... - SET A", "... - SET B") can tie.
    // Adding one of them without asking would be a guess.
    private const val MARGIN = 0.05

    /**
     * The first of [ranked] when it may be used without asking, else null. [complete] are the
     * products [withEveryWord] of the first hypothesis.
     */
    fun sureMatch(
        ranked: List<RankedProduct>,
        hypotheses: List<String>,
        catalog: PreparedCatalog,
        complete: Set<Long> = withEveryWord(hypotheses.first(), catalog),
    ): RankedProduct? {
        val top = ranked.firstOrNull() ?: return null
        if (top.score >= ONLY_COMPLETE_THRESHOLD && complete.singleOrNull() == top.product.id) return top
        val runnerUp = ranked.getOrNull(1)?.score
        val clearlyAhead = runnerUp == null || top.score - runnerUp >= MARGIN
        return top.takeIf { it.score >= THRESHOLD && clearlyAhead && isSure(hypotheses, it.product, catalog) }
    }

    /**
     * [hypotheses] are what the recognizer may have heard, best first, without the count.
     * One of them must fit [match] in full. The numbers of the first must fit in any case:
     * when it heard another size, a less likely guess does not settle it.
     */
    fun isSure(hypotheses: List<String>, match: ProductEntity, catalog: PreparedCatalog): Boolean {
        val spoken = hypotheses.map(::PreparedText)
        val product = PreparedProduct(match)
        if (spoken.any { product.isCalled(it) } && product.hasNumbersOf(spoken.first())) {
            return spoken.none { said ->
                product.isCalled(said) &&
                    catalog.sharingWordsWith(said).any { it.product.id != match.id && it.isCalled(said) }
            }
        }
        if (!product.hasNumbersOf(spoken.first())) return false
        val fitting = spoken.filter { said ->
            product.hasNumbersOf(said) && meaningfulWords(said).all { word ->
                // "mere" may be a misheard "miere", but not when the catalog has "mere" too.
                product.hasWordForm(word) || (product.mentions(word) && !catalog.hasWord(word))
            }
        }
        return fitting.isNotEmpty() && fitting.none { said ->
            catalog.sharingWordsWith(said).any { it.product.id != match.id && fitsExactly(it, said) }
        }
    }

    /** Whether [match] has every word of [spokenText], misheard or not. Numbers are not checked. */
    fun hasEveryWord(spokenText: String, match: ProductEntity): Boolean {
        val product = PreparedProduct(match)
        return meaningfulWords(heard(spokenText)).all(product::mentions)
    }

    /** Whether [spokenText] is several words and some product has every one of them. */
    fun isInOneProduct(spokenText: String, catalog: PreparedCatalog): Boolean {
        val said = heard(spokenText)
        return meaningfulWords(said).size >= 2 && catalog.sharingWordsWith(said).any { fitsExactly(it, said) }
    }

    /**
     * The products with every word and number of [spokenText], when it is more than one word.
     * Long names score low against a few of their words, yet these are what was said.
     */
    fun withEveryWord(spokenText: String, catalog: PreparedCatalog): Set<Long> {
        val said = heard(spokenText)
        if (meaningfulWords(said).size < 2) return emptySet()
        return catalog.sharingWordsWith(said).filter { fitsExactly(it, said) }.map { it.product.id }.toSet()
    }

    /**
     * Whether [spokenText] opens with the word that says what [match] is, "ceai" in "Ceai
     * verde", or is what it is called. Aliases may list the words of a name in another order,
     * so only a whole one counts.
     */
    fun startsLike(spokenText: String, match: ProductEntity): Boolean {
        val product = PreparedProduct(match)
        val said = heard(spokenText)
        val first = meaningfulWords(said).firstOrNull() ?: return false
        return product.isCalled(said) || product.startsWithWord(first)
    }

    private fun heard(spokenText: String) = PreparedText(TextNorm.normalize(spokenText))

    /** The words a product must have. Amounts are compared as numbers, but "h7" is a word. */
    private fun meaningfulWords(said: PreparedText): List<String> =
        TextNorm.joinUnits(said.text).split(' ').filter { word ->
            word.isNotEmpty() && word !in JOINING_WORDS && !word.first().isDigit()
        }

    /** A rival has the words themselves: a near miss of the recognizer does not make one. */
    private fun fitsExactly(product: PreparedProduct, said: PreparedText): Boolean =
        product.hasNumbersOf(said) && meaningfulWords(said).all(product::hasWord)
}
