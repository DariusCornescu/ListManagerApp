package com.darius.listmanager.data.repository

/** Where one PDF page puts its table. All values are Y positions in points, from the page top. */
internal data class PdfPageLayout(
    val number: Int,
    /** Top of the column-header row. */
    val tableTop: Float,
    val firstItem: Int,
    val rowCount: Int,
    /** Top of the grand-total row; null on every page but the last. */
    val totalTop: Float?
) {
    fun rowTop(row: Int): Float = tableTop + (row + 1) * PdfLayout.ROW_HEIGHT
}

/**
 * Pagination of the PDF tables. The drawing code only draws what [paginate] returns, so the page
 * count and the page contents cannot disagree.
 */
internal object PdfLayout {
    const val ROW_HEIGHT = 30f
    const val FOOTER_BASELINE = PdfRepository.PAGE_HEIGHT - 30f
    /** No table row may reach below this line; it leaves a clear gap above the footer text. */
    const val CONTENT_BOTTOM = FOOTER_BASELINE - 22f
    private const val TOTAL_ROW_SPACING = 20f
    private const val CONTINUATION_TABLE_TOP = 70f

    /** The first page of each document also carries its own title block above the table. */
    enum class Document(val firstTableTop: Float) {
        ORDER(195f),
        INVENTORY(170f)
    }

    fun paginate(document: Document, itemCount: Int): List<PdfPageLayout> {
        val pages = mutableListOf<PdfPageLayout>()
        var firstItem = 0
        do {
            val number = pages.size + 1
            val tableTop = if (number == 1) document.firstTableTop else CONTINUATION_TABLE_TOP
            val bodyTop = tableTop + ROW_HEIGHT
            val capacity = ((CONTENT_BOTTOM - bodyTop) / ROW_HEIGHT).toInt()
            val rowCount = minOf(capacity, itemCount - firstItem)
            val below = bodyTop + rowCount * ROW_HEIGHT + TOTAL_ROW_SPACING
            // the grand-total row gets a page of its own when the last rows leave no room for it
            val totalTop = below.takeIf {
                firstItem + rowCount == itemCount && it + ROW_HEIGHT <= CONTENT_BOTTOM
            }
            pages += PdfPageLayout(number, tableTop, firstItem, rowCount, totalTop)
            firstItem += rowCount
        } while (totalTop == null)
        return pages
    }
}
