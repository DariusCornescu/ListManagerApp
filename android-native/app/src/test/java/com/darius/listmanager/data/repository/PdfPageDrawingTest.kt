package com.darius.listmanager.data.repository

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.darius.listmanager.data.repository.PdfLayout.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Date
import java.util.GregorianCalendar

/**
 * Draws the PDF pages onto a bitmap canvas, since PdfDocument itself does not work under
 * Robolectric. The pages of a few list sizes are saved to build/ui-snapshots for review.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdfPageDrawingTest {
    private val repository = PdfRepository(RuntimeEnvironment.getApplication())
    private val date = GregorianCalendar(2026, 0, 5, 14, 30).time.time

    private class Text(val value: String, val x: Float, val y: Float, val paint: Paint) {
        val right get() = x + paint.measureText(value)
    }

    private class RecordingCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val texts = mutableListOf<Text>()
        val rectBottoms = mutableListOf<Float>()

        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            texts += Text(text, x, y, paint)
            super.drawText(text, x, y, paint)
        }

        override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {
            rectBottoms += bottom
            super.drawRect(left, top, right, bottom, paint)
        }

        val strings get() = texts.map { it.value }
    }

    private fun page(draw: (Canvas) -> Unit): Pair<RecordingCanvas, Bitmap> {
        val scale = 2
        val bitmap = Bitmap.createBitmap(
            PdfRepository.PAGE_WIDTH * scale, PdfRepository.PAGE_HEIGHT * scale, Bitmap.Config.ARGB_8888
        )
        bitmap.eraseColor(Color.WHITE)
        val canvas = RecordingCanvas(bitmap)
        canvas.scale(scale.toFloat(), scale.toFloat())
        draw(canvas)
        return canvas to bitmap
    }

    private fun orderItems(count: Int) = List(count) { index ->
        val name = if (index == 1) {
            "Brânză telemea de vacă maturată în saramură, feliată și ambalată în vid, țărănească 500g"
        } else {
            "Smântână fermentată ${index + 1}"
        }
        PdfItem(productName = name, quantity = 2)
    }

    private fun orderPages(count: Int): List<Pair<RecordingCanvas, Bitmap>> {
        val items = orderItems(count)
        val pages = PdfLayout.paginate(Document.ORDER, count)
        return pages.map { layout ->
            page { repository.drawOrderPage(it, layout, pages.size, "Lactate Țara SRL", date, items) }
        }
    }

    private fun inventoryPages(count: Int): List<Pair<RecordingCanvas, Bitmap>> {
        val items = List(count) { InventoryPdfRow("Produs ${it + 1}", "3", "4,50 lei", "13,50 lei") }
        val pages = PdfLayout.paginate(Document.INVENTORY, count)
        return pages.map { layout ->
            page { repository.drawInventoryPage(it, layout, pages.size, date, items, "99,00 lei") }
        }
    }

    private fun save(name: String, bitmap: Bitmap) {
        val dir = File("build/ui-snapshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun assertClearOfFooter(canvas: RecordingCanvas) {
        val footer = canvas.texts.filter { it.y == PdfLayout.FOOTER_BASELINE }
        assertEquals(2, footer.size)
        val footerTop = PdfLayout.FOOTER_BASELINE + footer.first().paint.fontMetrics.top
        assertTrue(canvas.rectBottoms.max() < footerTop)
        canvas.texts.filterNot { it in footer }.forEach {
            assertTrue("\"${it.value}\" reaches the footer", it.y + it.paint.fontMetrics.bottom < footerTop)
        }
        assertTrue("footer texts overlap", footer.maxOf { it.x } > footer.minOf { it.right })
    }

    @Test
    fun orderPagesDrawEveryItemOnceAboveTheFooter() {
        for (count in listOf(0, 1, 17, 18, 19, 20, 40, 45, 200)) {
            val pages = orderPages(count)
            pages.forEach { assertClearOfFooter(it.first) }
            val names = pages.flatMap { it.first.strings }.count { it.startsWith("Smântână") || it.startsWith("Brânză") }
            assertEquals("$count items", count, names)
        }
    }

    @Test
    fun inventoryPagesDrawEveryItemOnceAboveTheFooter() {
        for (count in listOf(1, 18, 19, 20, 45, 200)) {
            val pages = inventoryPages(count)
            pages.forEach { assertClearOfFooter(it.first) }
            val names = pages.flatMap { it.first.strings }.count { it.startsWith("Produs ") }
            assertEquals("$count items", count, names)
        }
    }

    @Test
    fun orderPdfIsInRomanianWithoutASizeColumn() {
        val (first, second) = orderPages(19).map { it.first }
        val month = java.text.SimpleDateFormat("MMM", java.util.Locale.forLanguageTag("ro-RO")).format(Date(date))

        assertEquals(
            listOf("Listă de comandă", "Distribuitor: Lactate Țara SRL", "Data: 05 $month 2026, 14:30", "Cant.", "Produs"),
            first.strings.take(5)
        )
        assertEquals(listOf("Pagina 1 din 2", "Generat de List Manager"), first.strings.takeLast(2))
        assertEquals(
            listOf("Cant.", "Produs", "2", "Smântână fermentată 19", "Total produse: 38", "Pagina 2 din 2", "Generat de List Manager"),
            second.strings
        )
    }

    @Test
    fun inventoryPdfLabelsAreRomanian() {
        val strings = inventoryPages(1).single().first.strings

        assertTrue(strings.containsAll(listOf("Inventar", "Produs", "Cant.", "Preț", "Valoare", "Total: 99,00 lei")))
        assertTrue("Pagina 1 din 1" in strings)
    }

    @Test
    fun longProductNamesAreTruncatedInsideTheirColumn() {
        val name = orderPages(2).single().first.texts.single { it.value.startsWith("Brânză") }

        assertTrue(name.value.endsWith("..."))
        assertTrue(name.right <= PdfRepository.PAGE_WIDTH - 50f)
    }

    @Test
    fun theDefaultFontHasRomanianLetters() {
        val paint = Paint()
        "ăâîșțĂÂÎȘȚ".forEach { assertTrue("no glyph for $it", paint.hasGlyph(it.toString())) }
    }

    @Test
    fun savesPagesForReview() {
        for (count in listOf(19, 20, 45)) {
            val pages = orderPages(count)
            save("pdf_order_${count}_page1", pages.first().second)
            save("pdf_order_${count}_last", pages.last().second)
        }
        val inventory = inventoryPages(19)
        save("pdf_inventory_19_page1", inventory.first().second)
        save("pdf_inventory_19_last", inventory.last().second)
    }
}
