package com.darius.listmanager.util

import com.darius.listmanager.data.local.entity.ProductEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class ProductAliasesTest {
    private fun aliases(text: String?) =
        PreparedProduct(ProductEntity(1, "Produs", 1, text)).aliases.map { it.text }

    @Test
    fun bothSeparatorsSplitAliases() {
        assertEquals(listOf("bere", "ursus", "bere la sticla"), aliases("bere|ursus|bere la sticlă"))
        assertEquals(listOf("lapte", "zuzu"), aliases("lapte,zuzu"))
        assertEquals(listOf("lapte 1l", "zuzu"), aliases("lapte 1l, zuzu"))
    }

    @Test
    fun aDecimalCommaDoesNotSplitAnAlias() {
        assertEquals(listOf("surub 3.5x35", "surub gips"), aliases("surub 3,5x35,surub gips"))
    }

    @Test
    fun aStoredNullIsNoAlias() {
        assertEquals(emptyList<String>(), aliases(null))
        assertEquals(emptyList<String>(), aliases("null"))
    }

    @Test
    fun aDecimalScoresTheSameHoweverItIsWritten() {
        val comma = ProductEntity(1, "Surub 3,5x35", 1, null)
        val dot = comma.copy(name = "Surub 3.5x35")

        assertEquals(
            ProductRanker.rank("surub 3.5x35", listOf(dot)).single().score,
            ProductRanker.rank("șurub 3,5x35", listOf(comma)).single().score,
            0.0,
        )
    }
}
