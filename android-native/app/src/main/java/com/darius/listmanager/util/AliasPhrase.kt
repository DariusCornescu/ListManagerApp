package com.darius.listmanager.util

import com.darius.listmanager.data.local.entity.ProductEntity
import java.text.Normalizer
import java.util.Locale

/** What to suggest as an alias when someone picks a product for a spoken phrase. */
object AliasPhrase {
    private const val MIN_LENGTH = 3
    private const val MAX_LENGTH = 80
    private val WHITESPACE = Regex("\\s+")
    private val DECIMAL_COMMA = Regex("(?<=\\d),(?=\\d)")
    private val MARKS = Regex("\\p{Mn}+")

    /**
     * The product part of [spokenText], or null when there is nothing worth suggesting: the
     * server would refuse it, or [product] is already called that.
     *
     * The words are kept as said. [SpokenQuantity.productText] rewrites them for matching
     * ("șurub pe lemn" becomes "surubxlemn"), which is no name for a person to read.
     */
    fun of(spokenText: String, product: ProductEntity): String? {
        var words = spokenText.trim().split(WHITESPACE)
        if (SpokenQuantity.hasExplicitPrefix(spokenText)) {
            var rest = words.drop(SpokenQuantity.leadingTokenCount(words))
            // "douăzeci de ouă": "de" joins the count to the product.
            if (rest.firstOrNull().equals("de", ignoreCase = true)) rest = rest.drop(1)
            if (rest.isNotEmpty()) words = rest
        }
        val phrase = Normalizer.normalize(words.joinToString(" "), Normalizer.Form.NFC)
            .replace(DECIMAL_COMMA, ".")

        // "," and "|" separate aliases.
        val usable = phrase.codePointCount(0, phrase.length) in MIN_LENGTH..MAX_LENGTH &&
            phrase.any(Char::isLetter) &&
            phrase.none { it == ',' || it == '|' || it.isISOControl() }
        if (!usable) return null

        val names = listOf(product.name.replace(DECIMAL_COMMA, ".")) +
            product.aliases.orEmpty().split(',', '|')
        val key = key(phrase)
        return phrase.takeUnless { names.any { key(it) == key } }
    }

    /** How the server compares phrases: ignoring case, spacing and diacritics. */
    fun key(phrase: String): String =
        Normalizer.normalize(phrase.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(MARKS, "")
            .trim()
            .replace(WHITESPACE, " ")
}
