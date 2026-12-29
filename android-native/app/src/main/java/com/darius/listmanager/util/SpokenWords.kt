package com.darius.listmanager.util

import com.darius.listmanager.data.local.entity.ProductEntity
import java.util.Locale

/**
 * The words of the catalog that the speech recognizer is told to expect. Brand and trade names
 * are what it mishears most, and they are on many products, so the most used words go first.
 */
object SpokenWords {
    /** Enough for the common words; the whole catalog would not fit in the request. */
    const val LIMIT = 500

    private const val SHORTEST = 4
    private val NOT_LETTERS = Regex("[^\\p{L}]+")

    fun from(products: List<ProductEntity>, limit: Int = LIMIT): List<String> {
        val romanian = Locale("ro", "RO")
        val productsWith = HashMap<String, Int>()
        for (product in products) {
            "${product.name} ${product.aliases.orEmpty()}".lowercase(romanian)
                .split(NOT_LETTERS)
                .filter { it.length >= SHORTEST }
                .toSet()
                .forEach { productsWith.merge(it, 1, Int::plus) }
        }
        return productsWith.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit)
            .map { it.key }
    }
}
