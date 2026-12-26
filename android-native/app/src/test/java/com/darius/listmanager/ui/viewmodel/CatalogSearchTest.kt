package com.darius.listmanager.ui.viewmodel

import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/** Typed search, on the catalog screen and when adding a product. */
class CatalogSearchTest {
    private val products = listOf(
        ProductEntity(1, "Diblu 14x40", 1),
        ProductEntity(2, "Surub autoforant 4x40", 1),
        ProductEntity(3, "Surub 3,5 X 35 gips", 1),
        ProductEntity(4, "Set surub 14x40", 1),
        ProductEntity(5, "Surub 4x40", 1),
        ProductEntity(6, "Surub 4x400", 1, "șurub lung"),
    )
    private val catalog = listOf(DistributorWithProducts(DistributorEntity(1, "Metalica"), products))
    private val keys = products.associate { it.id to productSearchKey(it) }

    private fun found(query: String) = filterCatalog(catalog, query, keys).flatMap { it.products }
    private fun ranked(query: String) = found(query).sortedBy { searchRank(it, searchWords(query)) }.map { it.id }

    @Test
    fun everyWordIsNeededInAnyOrder() {
        assertEquals(listOf(2L, 4L, 5L, 6L), found("surub 4x40").map { it.id })
        assertEquals(listOf(2L), found("4x40 autoforant").map { it.id })
        assertEquals(emptyList<Long>(), found("surub 9x90").map { it.id })
    }

    @Test
    fun aSizeIsFoundHoweverItIsWritten() {
        listOf("3.5x35", "3,5x35", "3,5 x 35", "șurub 3.5*35").forEach { query ->
            assertEquals(query, listOf(3L), found(query).map { it.id })
        }
    }

    @Test
    fun theClosestNameComesFirst() {
        assertEquals(listOf(5L, 6L, 2L, 4L), ranked("Surub  4x40"))
    }

    @Test
    fun aliasesAndTheDistributorAreStillSearched() {
        assertEquals(listOf(6L), found("surub lung").map { it.id })
        assertEquals(products, found("metal"))
    }
}
