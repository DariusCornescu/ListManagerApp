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
            product.hasNumbersOf(said) && meaningfulWords(said).all(product::mentions)
        }
        return fitting.isNotEmpty() && fitting.none { said ->
            catalog.sharingWordsWith(said).any { it.product.id != match.id && fitsExactly(it, said) }
        }
    }

    /** Whether [match] has every word of [spokenText], misheard or not. Numbers are not checked. */
    fun hasEveryWord(spokenText: String, match: ProductEntity): Boolean {
        val product = PreparedProduct(match)
        return meaningfulWords(PreparedText(spokenText)).all(product::mentions)
    }

    /** Whether [spokenText] opens with the word that says what [match] is: "ceai" in "Ceai verde". */
    fun startsLike(spokenText: String, match: ProductEntity): Boolean {
        val product = PreparedProduct(match)
        val first = meaningfulWords(PreparedText(spokenText)).firstOrNull() ?: return false
        return product.startsWithWord(first)
    }

    private fun meaningfulWords(said: PreparedText): List<String> =
        said.text.split(' ').filter { word -> word !in JOINING_WORDS && word.none(Char::isDigit) }

    /** A rival has the words themselves: a near miss of the recognizer does not make one. */
    private fun fitsExactly(product: PreparedProduct, said: PreparedText): Boolean =
        product.hasNumbersOf(said) && meaningfulWords(said).all(product::hasWord)
}
