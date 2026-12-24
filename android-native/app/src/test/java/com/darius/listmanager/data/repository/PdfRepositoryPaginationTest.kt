package com.darius.listmanager.data.repository

import com.darius.listmanager.data.repository.PdfLayout.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfRepositoryPaginationTest {

    @Test
    fun contentStopsClearOfTheFooterText() {
        // the footer is 10pt text, so its glyphs start about 10pt above the baseline
        assertTrue(PdfLayout.CONTENT_BOTTOM <= PdfLayout.FOOTER_BASELINE - 20f)
    }

    @Test
    fun noRowOrTotalCrossesTheFooterAndNoItemIsLost() {
        for (document in Document.entries) {
            for (count in 0..200) {
                val pages = PdfLayout.paginate(document, count)
                val label = "$document with $count items"

                var next = 0
                pages.forEachIndexed { index, page ->
                    assertEquals(label, index + 1, page.number)
                    assertEquals(label, next, page.firstItem)
                    next += page.rowCount
                    val tableBottom = page.rowTop(page.rowCount)
                    assertTrue("$label: rows end at $tableBottom", tableBottom <= PdfLayout.CONTENT_BOTTOM)
                    if (index < pages.lastIndex) {
                        assertNull(label, page.totalTop)
                    } else {
                        val totalTop = page.totalTop
                        assertNotNull(label, totalTop)
                        assertTrue("$label: total overlaps the rows", totalTop!! >= tableBottom)
                        assertTrue(
                            "$label: total ends at ${totalTop + PdfLayout.ROW_HEIGHT}",
                            totalTop + PdfLayout.ROW_HEIGHT <= PdfLayout.CONTENT_BOTTOM
                        )
                    }
                }
                assertEquals(label, count, next)
            }
        }
    }

    @Test
    fun orderPageBreaks() {
        assertEquals(listOf(0), rows(Document.ORDER, 0))
        assertEquals(listOf(17), rows(Document.ORDER, 17))
        assertEquals(listOf(18, 0), rows(Document.ORDER, 18))
        assertEquals(listOf(18, 1), rows(Document.ORDER, 19))
        assertEquals(listOf(18, 2), rows(Document.ORDER, 20))
        assertEquals(listOf(18, 21), rows(Document.ORDER, 39))
        assertEquals(listOf(18, 22, 0), rows(Document.ORDER, 40))
        assertEquals(listOf(18, 23, 4), rows(Document.ORDER, 45))
    }

    @Test
    fun inventoryFitsOneMoreRowUnderItsShorterHeader() {
        assertEquals(listOf(18), rows(Document.INVENTORY, 18))
        assertEquals(listOf(19, 0), rows(Document.INVENTORY, 19))
        assertEquals(listOf(19, 1), rows(Document.INVENTORY, 20))
    }

    private fun rows(document: Document, count: Int) =
        PdfLayout.paginate(document, count).map { it.rowCount }
}
