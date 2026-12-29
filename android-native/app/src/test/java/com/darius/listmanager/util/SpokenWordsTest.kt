package com.darius.listmanager.util

import com.darius.listmanager.data.local.entity.ProductEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenWordsTest {
    private fun product(id: Long, name: String, aliases: String? = null) = ProductEntity(id, name, 1, aliases)

    @Test
    fun wordsOfMoreProductsComeFirst() {
        val words = SpokenWords.from(
            listOf(
                product(1, "VOPSEA KELMIT ALBĂ 1L"),
                product(2, "Grund Kelmit 4x40 cm"),
                product(3, "Diluant Kelmit", aliases = "tiner,diluant|solvent"),
            ),
        )

        assertEquals("kelmit", words.first())
        // Diacritics stay, short words and numbers are left out, aliases count.
        assertEquals(setOf("kelmit", "albă", "diluant", "grund", "solvent", "tiner", "vopsea"), words.toSet())
    }

    @Test
    fun aWordRepeatedInOneNameCountsOnce() {
        val words = SpokenWords.from(
            listOf(product(1, "set set set"), product(2, "cuie mari"), product(3, "cuie mici")),
            limit = 1,
        )

        assertEquals(listOf("cuie"), words)
    }
}
