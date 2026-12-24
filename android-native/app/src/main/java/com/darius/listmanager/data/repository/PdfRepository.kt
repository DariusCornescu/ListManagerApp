package com.darius.listmanager.data.repository

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*

class PdfRepository(private val context: Context) {

    companion object {
        private const val PDF_DIR = "ListManager_PDFs"
        internal const val PAGE_WIDTH = 595 // A4 width in points
        internal const val PAGE_HEIGHT = 842 // A4 height in points
        private const val MARGIN = 50f
        private const val ROW_HEIGHT = PdfLayout.ROW_HEIGHT
        private const val CELL_PADDING = 8f
        private const val TITLE_Y = 80f

        private val DATE_LOCALE: Locale = Locale.forLanguageTag("ro-RO")

        /** Anything but letters, digits, '.', '-' and '_' (path separators included) becomes '_'. */
        private val UNSAFE_FILE_NAME_CHARS = Regex("[^\\p{L}\\p{N}._-]")

        internal fun orderPdfFileName(distributorName: String, timestampMillis: Long): String =
            "Order_${distributorName.replace(UNSAFE_FILE_NAME_CHARS, "_")}_$timestampMillis.pdf"
    }

    suspend fun upsertDistributorPdf(
        distributorName: String,
        sessionDate: Long,
        items: List<PdfItem>
    ): File = withContext(Dispatchers.IO) {

        val pdfDocument = PdfDocument()
        val pages = PdfLayout.paginate(PdfLayout.Document.ORDER, items.size)

        pages.forEach { layout ->
            val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, layout.number).create()
            val page = pdfDocument.startPage(pageInfo)
            drawOrderPage(page.canvas, layout, pages.size, distributorName, sessionDate, items)
            pdfDocument.finishPage(page)
        }

        val fileName = orderPdfFileName(distributorName, System.currentTimeMillis())
        val file = File(getPdfDirectory(), fileName)

        FileOutputStream(file).use { outputStream ->
            pdfDocument.writeTo(outputStream)
        }

        pdfDocument.close()

        return@withContext file
    }

    internal fun drawOrderPage(
        canvas: Canvas,
        layout: PdfPageLayout,
        totalPages: Int,
        distributorName: String,
        sessionDate: Long,
        items: List<PdfItem>
    ) {
        val paints = PdfPaints()

        val qtyColWidth = 80f
        val qtyColStart = MARGIN
        val productColStart = qtyColStart + qtyColWidth
        val tableEnd = PAGE_WIDTH - MARGIN
        val productColWidth = tableEnd - productColStart

        // === HEADER SECTION (only on first page) ===
        if (layout.number == 1) {
            canvas.drawText("Listă de comandă", MARGIN, TITLE_Y, paints.title)
            canvas.drawText("Distribuitor: $distributorName", MARGIN, TITLE_Y + 40, paints.header)
            canvas.drawText("Data: ${formatDate(sessionDate)}", MARGIN, TITLE_Y + 65, paints.body)
            canvas.drawLine(MARGIN, layout.tableTop - 20, tableEnd, layout.tableTop - 20, paints.body)
        }

        // === TABLE HEADER ===
        val tableHeaderY = layout.tableTop
        canvas.drawRect(qtyColStart, tableHeaderY, tableEnd, tableHeaderY + ROW_HEIGHT, paints.tableHeaderBg)
        canvas.drawRect(qtyColStart, tableHeaderY, tableEnd, tableHeaderY + ROW_HEIGHT, paints.tableBorder)
        canvas.drawLine(productColStart, tableHeaderY, productColStart, tableHeaderY + ROW_HEIGHT, paints.tableBorder)

        // Header text (centered vertically in cell)
        val headerTextY = tableHeaderY + (ROW_HEIGHT / 2) + 5
        canvas.drawText("Cant.", qtyColStart + CELL_PADDING, headerTextY, paints.header)
        canvas.drawText("Produs", productColStart + CELL_PADDING, headerTextY, paints.header)

        // === TABLE BODY ===
        repeat(layout.rowCount) { row ->
            val item = items[layout.firstItem + row]
            val rowY = layout.rowTop(row)

            canvas.drawRect(qtyColStart, rowY, tableEnd, rowY + ROW_HEIGHT, paints.tableBorder)
            canvas.drawLine(productColStart, rowY, productColStart, rowY + ROW_HEIGHT, paints.tableBorder)

            // Cell content (centered vertically)
            val textY = rowY + (ROW_HEIGHT / 2) + 5

            // Quantity (right-aligned in its column)
            val qtyText = "${item.quantity}"
            val qtyTextWidth = paints.body.measureText(qtyText)
            canvas.drawText(qtyText, productColStart - qtyTextWidth - CELL_PADDING, textY, paints.body)

            drawName(canvas, item.productName, productColStart, productColWidth, rowY, paints)
        }

        // === TOTAL ===
        layout.totalTop?.let { totalTop ->
            canvas.drawRect(qtyColStart, totalTop, tableEnd, totalTop + ROW_HEIGHT, paints.tableHeaderBg)
            canvas.drawRect(qtyColStart, totalTop, tableEnd, totalTop + ROW_HEIGHT, paints.tableBorder)

            val totalItems = items.sumOf { it.quantity }
            val totalTextY = totalTop + (ROW_HEIGHT / 2) + 5
            canvas.drawText("Total bucăți: $totalItems", qtyColStart + CELL_PADDING, totalTextY, paints.header)
        }

        drawFooter(canvas, layout.number, totalPages, paints.small)
    }

    private fun drawFooter(canvas: Canvas, pageNumber: Int, totalPages: Int, paint: Paint) {
        val pageText = "Pagina $pageNumber din $totalPages"
        canvas.drawText(pageText, PAGE_WIDTH - MARGIN - paint.measureText(pageText), PdfLayout.FOOTER_BASELINE, paint)
        canvas.drawText("Generat de List Manager", MARGIN, PdfLayout.FOOTER_BASELINE, paint)
    }

    private fun formatDate(millis: Long): String =
        SimpleDateFormat("dd MMM yyyy, HH:mm", DATE_LOCALE).format(Date(millis))

    /**
     * A name that doesn't fit is drawn smaller, on two lines if needed, in the same row. Its
     * end is often the size ("500g") that tells two products apart.
     */
    private fun drawName(canvas: Canvas, name: String, colStart: Float, colWidth: Float, rowY: Float, paints: PdfPaints) {
        val x = colStart + CELL_PADDING
        val maxWidth = colWidth - (2 * CELL_PADDING)
        if (paints.body.measureText(name) <= maxWidth) {
            canvas.drawText(name, x, rowY + (ROW_HEIGHT / 2) + 5, paints.body)
            return
        }
        val (first, second) = splitInTwo(name, maxWidth, paints.nameSmall)
        if (second.isEmpty()) {
            canvas.drawText(first, x, rowY + (ROW_HEIGHT / 2) + 4, paints.nameSmall)
            return
        }
        canvas.drawText(first, x, rowY + 12, paints.nameSmall)
        canvas.drawText(truncateText(second, maxWidth, paints.nameSmall), x, rowY + 24, paints.nameSmall)
    }

    /** Breaks at the last space that fits, or inside a word that is wider than the column. */
    private fun splitInTwo(text: String, maxWidth: Float, paint: Paint): Pair<String, String> {
        val fits = paint.breakText(text, true, maxWidth, null)
        if (fits >= text.length) return text to ""
        val space = text.lastIndexOf(' ', fits)
        val end = if (space > 0) space else fits
        return text.substring(0, end) to text.substring(end).trimStart()
    }

    private fun truncateText(text: String, maxWidth: Float, paint: Paint): String {
        val textWidth = paint.measureText(text)
        if (textWidth <= maxWidth) return text

        var truncated = text
        val ellipsis = "..."
        while (paint.measureText(truncated + ellipsis) > maxWidth && truncated.isNotEmpty()) {
            truncated = truncated.dropLast(1)
        }
        return truncated + ellipsis
    }

    private fun getPdfDirectory(): File {
        // Writing to the shared Documents folder by path needs Android 11. Older versions use the
        // app's own external folder, which needs no permission and is removed with the app.
        val documents = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        } else {
            context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
        }
        val directory = File(documents, PDF_DIR)

        if (!directory.exists()) {
            directory.mkdirs()
        }

        return directory
    }

    suspend fun getAllPdfs(): List<File> = withContext(Dispatchers.IO) {
        val directory = getPdfDirectory()
        directory.listFiles()?.sortedByDescending { it.lastModified() }?.toList() ?: emptyList()
    }

    /**
     * Render the inventory list as one PDF: Produs | Cant. | Preț | Valoare
     * with a grand-total row on the last page. Rows arrive pre-formatted.
     */
    suspend fun createInventoryPdf(
        sessionDate: Long,
        items: List<InventoryPdfRow>,
        totalText: String
    ): File = withContext(Dispatchers.IO) {

        val pdfDocument = PdfDocument()
        val pages = PdfLayout.paginate(PdfLayout.Document.INVENTORY, items.size)

        pages.forEach { layout ->
            val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, layout.number).create()
            val page = pdfDocument.startPage(pageInfo)
            drawInventoryPage(page.canvas, layout, pages.size, sessionDate, items, totalText)
            pdfDocument.finishPage(page)
        }

        val fileName = "Inventar_${System.currentTimeMillis()}.pdf"
        val file = File(getPdfDirectory(), fileName)
        FileOutputStream(file).use { outputStream -> pdfDocument.writeTo(outputStream) }
        pdfDocument.close()

        return@withContext file
    }
    internal fun drawInventoryPage(
        canvas: Canvas,
        layout: PdfPageLayout,
        totalPages: Int,
        sessionDate: Long,
        items: List<InventoryPdfRow>,
        totalText: String
    ) {
        val paints = PdfPaints()

        // Columns: name (flexible) | qty 70 | price 90 | value 100
        val qtyColWidth = 70f
        val priceColWidth = 90f
        val valueColWidth = 100f
        val tableWidth = PAGE_WIDTH - (2 * MARGIN)
        val nameColWidth = tableWidth - qtyColWidth - priceColWidth - valueColWidth

        val nameColStart = MARGIN
        val qtyColStart = nameColStart + nameColWidth
        val priceColStart = qtyColStart + qtyColWidth
        val valueColStart = priceColStart + priceColWidth
        val tableEnd = PAGE_WIDTH - MARGIN

        if (layout.number == 1) {
            canvas.drawText("Inventar", MARGIN, TITLE_Y, paints.title)
            canvas.drawText("Data: ${formatDate(sessionDate)}", MARGIN, TITLE_Y + 40, paints.body)
            canvas.drawLine(MARGIN, layout.tableTop - 20, tableEnd, layout.tableTop - 20, paints.body)
        }

        // table header
        val tableHeaderY = layout.tableTop
        canvas.drawRect(nameColStart, tableHeaderY, tableEnd, tableHeaderY + ROW_HEIGHT, paints.tableHeaderBg)
        canvas.drawRect(nameColStart, tableHeaderY, tableEnd, tableHeaderY + ROW_HEIGHT, paints.tableBorder)
        canvas.drawLine(qtyColStart, tableHeaderY, qtyColStart, tableHeaderY + ROW_HEIGHT, paints.tableBorder)
        canvas.drawLine(priceColStart, tableHeaderY, priceColStart, tableHeaderY + ROW_HEIGHT, paints.tableBorder)
        canvas.drawLine(valueColStart, tableHeaderY, valueColStart, tableHeaderY + ROW_HEIGHT, paints.tableBorder)

        val headerTextY = tableHeaderY + (ROW_HEIGHT / 2) + 5
        canvas.drawText("Produs", nameColStart + CELL_PADDING, headerTextY, paints.header)
        canvas.drawText("Cant.", qtyColStart + CELL_PADDING, headerTextY, paints.header)
        canvas.drawText("Preț", priceColStart + CELL_PADDING, headerTextY, paints.header)
        canvas.drawText("Valoare", valueColStart + CELL_PADDING, headerTextY, paints.header)

        repeat(layout.rowCount) { row ->
            val item = items[layout.firstItem + row]
            val rowY = layout.rowTop(row)

            canvas.drawRect(nameColStart, rowY, tableEnd, rowY + ROW_HEIGHT, paints.tableBorder)
            canvas.drawLine(qtyColStart, rowY, qtyColStart, rowY + ROW_HEIGHT, paints.tableBorder)
            canvas.drawLine(priceColStart, rowY, priceColStart, rowY + ROW_HEIGHT, paints.tableBorder)
            canvas.drawLine(valueColStart, rowY, valueColStart, rowY + ROW_HEIGHT, paints.tableBorder)

            val textY = rowY + (ROW_HEIGHT / 2) + 5
            drawName(canvas, item.name, nameColStart, nameColWidth, rowY, paints)

            // numbers right-aligned within their columns
            val qtyW = paints.body.measureText(item.quantityText)
            canvas.drawText(item.quantityText, priceColStart - qtyW - CELL_PADDING, textY, paints.body)
            val priceW = paints.body.measureText(item.priceText)
            canvas.drawText(item.priceText, valueColStart - priceW - CELL_PADDING, textY, paints.body)
            val valueW = paints.body.measureText(item.valueText)
            canvas.drawText(item.valueText, tableEnd - valueW - CELL_PADDING, textY, paints.body)
        }

        // grand total once all items are out
        layout.totalTop?.let { totalTop ->
            canvas.drawRect(nameColStart, totalTop, tableEnd, totalTop + ROW_HEIGHT, paints.tableHeaderBg)
            canvas.drawRect(nameColStart, totalTop, tableEnd, totalTop + ROW_HEIGHT, paints.tableBorder)
            val totalTextY = totalTop + (ROW_HEIGHT / 2) + 5
            canvas.drawText("Total: $totalText", nameColStart + CELL_PADDING, totalTextY, paints.header)
        }

        drawFooter(canvas, layout.number, totalPages, paints.small)
    }

    private class PdfPaints {
        val title = Paint().apply { textSize = 24f; isFakeBoldText = true; isAntiAlias = true }
        val header = Paint().apply { textSize = 16f; isFakeBoldText = true; isAntiAlias = true }
        val body = Paint().apply { textSize = 12f; isAntiAlias = true }
        val nameSmall = Paint().apply { textSize = 10f; isAntiAlias = true }
        val small = Paint().apply { textSize = 10f; color = android.graphics.Color.GRAY; isAntiAlias = true }
        val tableBorder = Paint().apply { color = android.graphics.Color.BLACK; strokeWidth = 1f; style = Paint.Style.STROKE }
        val tableHeaderBg = Paint().apply { color = android.graphics.Color.LTGRAY; style = Paint.Style.FILL }
    }
}

data class PdfItem(
    val productName: String,
    val quantity: Int,
    val barcode: String? = null
)

/** One pre-formatted inventory table row. Formatting lives in InventoryMath. */
data class InventoryPdfRow(
    val name: String,
    val quantityText: String,
    val priceText: String,
    val valueText: String
)