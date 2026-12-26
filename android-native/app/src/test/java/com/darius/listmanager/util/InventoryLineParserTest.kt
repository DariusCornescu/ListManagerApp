package com.darius.listmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InventoryLineParserTest {

    @Test
    fun fullLine_nameQtyLeiBaniPrice() {
        val p = InventoryLineParser.parse("lapte zuzu 5 4 lei 50")!!
        assertEquals("lapte zuzu", p.nameText)
        assertEquals(5.0, p.quantity!!, 0.0)
        assertEquals(450L, p.priceBani)
    }

    @Test
    fun decimalPriceWithComma() {
        val p = InventoryLineParser.parse("pâine 3 2,50")!!
        assertEquals("pâine", p.nameText)
        assertEquals(3.0, p.quantity!!, 0.0)
        assertEquals(250L, p.priceBani)
    }

    @Test
    fun decimalPriceWithDot() {
        val p = InventoryLineParser.parse("pâine 3 2.5")!!
        assertEquals(250L, p.priceBani)
    }

    @Test
    fun virgulaWordPrice() {
        val p = InventoryLineParser.parse("ouă 10 1 virgulă 20")!!
        assertEquals("ouă", p.nameText)
        assertEquals(10.0, p.quantity!!, 0.0)
        assertEquals(120L, p.priceBani)
    }

    @Test
    fun leiOnlyPrice() {
        val p = InventoryLineParser.parse("apă 6 5 lei")!!
        assertEquals(6.0, p.quantity!!, 0.0)
        assertEquals(500L, p.priceBani)
    }

    @Test
    fun leiAndBaniPrice() {
        val p = InventoryLineParser.parse("cafea 2 12 lei 75 bani")!!
        assertEquals(2.0, p.quantity!!, 0.0)
        assertEquals(1275L, p.priceBani)
    }

    @Test
    fun baniOnlyPrice() {
        val p = InventoryLineParser.parse("chibrituri 3 50 bani")!!
        assertEquals(3.0, p.quantity!!, 0.0)
        assertEquals(50L, p.priceBani)
    }

    @Test
    fun onlyQuantity_priceMissing() {
        val p = InventoryLineParser.parse("lapte 5")!!
        assertEquals("lapte", p.nameText)
        assertEquals(5.0, p.quantity!!, 0.0)
        assertNull(p.priceBani)
    }

    @Test
    fun singleMoneyMarkedAmount_isPriceNotQuantity() {
        val p = InventoryLineParser.parse("lapte 5 lei")!!
        assertEquals("lapte", p.nameText)
        assertNull(p.quantity)
        assertEquals(500L, p.priceBani)
    }

    @Test
    fun onlyName_bothMissing() {
        val p = InventoryLineParser.parse("lapte zuzu")!!
        assertEquals("lapte zuzu", p.nameText)
        assertNull(p.quantity)
        assertNull(p.priceBani)
    }

    @Test
    fun numberInsideProductNameStaysInName() {
        val p = InventoryLineParser.parse("cola 2l 5 4 lei")!!
        assertEquals("cola 2l", p.nameText)
        assertEquals(5.0, p.quantity!!, 0.0)
        assertEquals(400L, p.priceBani)
    }

    @Test
    fun fillerWordsInsideNumericRegion() {
        val p = InventoryLineParser.parse("lapte 5 bucăți 4 lei 50")!!
        assertEquals("lapte", p.nameText)
        assertEquals(5.0, p.quantity!!, 0.0)
        assertEquals(450L, p.priceBani)
    }

    @Test
    fun decimalQuantity() {
        val p = InventoryLineParser.parse("cașcaval 2,5 30 lei")!!
        assertEquals(2.5, p.quantity!!, 0.0)
        assertEquals(3000L, p.priceBani)
    }

    @Test
    fun bareThirdNumberIgnored() {
        // convention: say "4 lei 50" or "4 virgulă 50"; a bare "4 50" is NOT merged
        val p = InventoryLineParser.parse("lapte 5 4 50")!!
        assertEquals(5.0, p.quantity!!, 0.0)
        assertEquals(400L, p.priceBani)
    }

    @Test
    fun emptyName_returnedBlank() {
        val p = InventoryLineParser.parse("5 4 lei")!!
        assertEquals("", p.nameText)
        assertEquals(5.0, p.quantity!!, 0.0)
        assertEquals(400L, p.priceBani)
    }

    @Test
    fun nameWithFillerWordsNotAtEnd_keptIntact() {
        val p = InventoryLineParser.parse("lapte de vacă")!!
        assertEquals("lapte de vacă", p.nameText)
        assertNull(p.quantity)
        assertNull(p.priceBani)
    }

    @Test
    fun uppercaseInputNormalized() {
        val p = InventoryLineParser.parse("LAPTE ZUZU 5 4 LEI")!!
        assertEquals("lapte zuzu", p.nameText)
        assertEquals(400L, p.priceBani)
    }

    @Test
    fun blank_returnsNull() {
        assertNull(InventoryLineParser.parse("   "))
    }

    // ===== robustness / pinning tests (behavior documented, not "ideal") =====

    @Test
    fun adversarialInputs_neverThrow() {
        val inputs = listOf(
            "4,", ",5", "4.5.6", "4,5.6",
            "lapte 99999999999999999999999 99999999999999999999999 lei",
            "lapte virgulă", "virgulă", "lei", "bani", "lapte 4 virgulă",
            "lapte 4, lei 50", "5 5 5 5 5 5 5 5 5 5"
        )
        for (input in inputs) {
            InventoryLineParser.parse(input) // must not throw
        }
    }

    @Test
    fun singularCurrencySynonyms() {
        val leu = InventoryLineParser.parse("pâine 1 1 leu")!!
        assertEquals(100L, leu.priceBani)
        val ban = InventoryLineParser.parse("sare 2 1 ban")!!
        assertEquals(1L, ban.priceBani)
        val ron = InventoryLineParser.parse("apă 3 4 ron")!!
        assertEquals(400L, ron.priceBani)
    }

    @Test
    fun numberWord_isReadAsAPrice() {
        // "cinci lei 50" is a price said in words.
        val p = InventoryLineParser.parse("lapte cinci lei 50")!!
        assertEquals("lapte", p.nameText)
        assertEquals(null, p.quantity)
        assertEquals(550L, p.priceBani)
    }

    // ===== catalog-aware split (v1.1) =====

    /** Fake catalog: known names score 1.0, everything else 0.1. */
    private fun scorerFor(vararg known: String): (String) -> Double = { name ->
        if (known.any { it.equals(name, ignoreCase = true) }) 1.0 else 0.1
    }

    @Test
    fun catalogAwareSplit_keepsBareNumberInProductName() {
        val p = InventoryLineParser.parse("cuie de 5 10 4 lei", scorerFor("cuie de 5"))!!
        assertEquals("cuie de 5", p.nameText)
        assertEquals(10.0, p.quantity!!, 0.0)
        assertEquals(400L, p.priceBani)
    }

    @Test
    fun catalogAwareSplit_nameOnlyLine() {
        val p = InventoryLineParser.parse("cuie de 5", scorerFor("cuie de 5"))!!
        assertEquals("cuie de 5", p.nameText)
        assertNull(p.quantity)
        assertNull(p.priceBani)
    }

    @Test
    fun catalogAwareSplit_noConfidentMatch_fallsBackToDefault() {
        val p = InventoryLineParser.parse("cuie de 5 10 4 lei", scorerFor("altceva"))!!
        assertEquals("cuie", p.nameText)
        assertEquals(5.0, p.quantity!!, 0.0)
        assertEquals(1000L, p.priceBani)
    }

    @Test
    fun catalogAwareSplit_prefersLongerNameOnTie() {
        val p = InventoryLineParser.parse("cuie de 5 10", scorerFor("cuie", "cuie de 5"))!!
        assertEquals("cuie de 5", p.nameText)
        assertEquals(10.0, p.quantity!!, 0.0)
        assertNull(p.priceBani)
    }

    @Test
    fun catalogAwareSplit_doesNotAffectPlainNames() {
        val p = InventoryLineParser.parse("lapte zuzu 5 4 lei 50", scorerFor("lapte zuzu"))!!
        assertEquals("lapte zuzu", p.nameText)
        assertEquals(5.0, p.quantity!!, 0.0)
        assertEquals(450L, p.priceBani)
    }

    // ===== multi-line segmentation (v1.2 — fluent dictation, no forced pauses) =====

    @Test
    fun parseMultiple_singleLine_behavesLikeParse() {
        val lines = InventoryLineParser.parseMultiple("lapte zuzu 5 4 lei 50")
        assertEquals(1, lines.size)
        assertEquals("lapte zuzu", lines[0].nameText)
        assertEquals(450L, lines[0].priceBani)
    }

    @Test
    fun parseMultiple_splitsTwoFluentLines() {
        val lines = InventoryLineParser.parseMultiple("lapte zuzu 2 6 lei 50 pâine 3 2,50")
        assertEquals(2, lines.size)
        assertEquals("lapte zuzu", lines[0].nameText)
        assertEquals(2.0, lines[0].quantity!!, 0.0)
        assertEquals(650L, lines[0].priceBani)
        assertEquals("pâine", lines[1].nameText)
        assertEquals(3.0, lines[1].quantity!!, 0.0)
        assertEquals(250L, lines[1].priceBani)
    }

    @Test
    fun parseMultiple_threeLines_lastIncomplete() {
        val lines = InventoryLineParser.parseMultiple("apă 6 5 lei ouă 10 1 virgulă 20 cafea")
        assertEquals(3, lines.size)
        assertEquals("apă", lines[0].nameText)
        assertEquals(500L, lines[0].priceBani)
        assertEquals("ouă", lines[1].nameText)
        assertEquals(120L, lines[1].priceBani)
        assertEquals("cafea", lines[2].nameText)
        assertNull(lines[2].quantity)
        assertNull(lines[2].priceBani)
    }

    @Test
    fun parseMultiple_qtyOnlyLineMidStream() {
        val lines = InventoryLineParser.parseMultiple("lapte 5 pâine 3 2 lei")
        assertEquals(2, lines.size)
        assertEquals("lapte", lines[0].nameText)
        assertEquals(5.0, lines[0].quantity!!, 0.0)
        assertNull(lines[0].priceBani)
        assertEquals("pâine", lines[1].nameText)
        assertEquals(200L, lines[1].priceBani)
    }

    @Test
    fun parseMultiple_catalogScorerAppliedPerLine() {
        val lines = InventoryLineParser.parseMultiple(
            "cuie de 5 10 4 lei lapte zuzu 2 6 lei",
            scorerFor("cuie de 5", "lapte zuzu")
        )
        assertEquals(2, lines.size)
        assertEquals("cuie de 5", lines[0].nameText)
        assertEquals(10.0, lines[0].quantity!!, 0.0)
        assertEquals(400L, lines[0].priceBani)
        assertEquals("lapte zuzu", lines[1].nameText)
        assertEquals(2.0, lines[1].quantity!!, 0.0)
        assertEquals(600L, lines[1].priceBani)
    }

    @Test
    fun parseMultiple_fillerBeforeNumbersStaysInName() {
        val lines = InventoryLineParser.parseMultiple("lapte de vacă 5 4 lei")
        assertEquals(1, lines.size)
        assertEquals("lapte de vacă", lines[0].nameText)
        assertEquals(5.0, lines[0].quantity!!, 0.0)
    }

    @Test
    fun parseMultiple_blankReturnsEmpty() {
        assertEquals(0, InventoryLineParser.parseMultiple("   ").size)
    }

    @Test
    fun numberWord_followedByAPlainWord_staysInTheName() {
        val p = InventoryLineParser.parse("cafea cinci stele")!!
        assertEquals("cafea cinci stele", p.nameText)
        assertNull(p.quantity)
    }

    @Test
    fun wordThatAlsoMeansNew_staysInTheName() {
        val p = InventoryLineParser.parse("pâine nouă")!!
        assertEquals("pâine nouă", p.nameText)
        assertNull(p.quantity)
    }

    // ===== units and "și" =====

    private fun assertLines(said: String, vararg expected: ParsedInventoryLine) =
        assertEquals(said, expected.toList(), InventoryLineParser.parseMultiple(said))

    private fun line(name: String, quantity: Double?, priceBani: Long?) =
        ParsedInventoryLine(name, quantity, priceBani)

    @Test
    fun unitAfterTheQuantity_staysOnTheSameLine() {
        assertLines("lapte 2 litri 5 lei", line("lapte", 2.0, 500))
        assertLines("făină 2,5 kg la 4 lei 50", line("făină", 2.5, 450))
        assertLines("apă 6 sticle 3 lei", line("apă", 6.0, 300))
        assertLines("bere 2 baxuri 60 lei", line("bere", 2.0, 6000))
        assertLines("cablu 10 metri 3 lei metrul", line("cablu", 10.0, 300))
        assertLines("lapte cinci litri 4 lei", line("lapte", 5.0, 400))
        assertLines("lapte 3 cutii", line("lapte", 3.0, null))
    }

    @Test
    fun unitAfterTheQuantity_doesNotSwallowTheNextLine() {
        assertLines("lapte 2 litri pâine 3 2 lei", line("lapte", 2.0, null), line("pâine", 3.0, 200))
        assertLines("lapte 2 litri 5 lei litrul pâine 3", line("lapte", 2.0, 500), line("pâine", 3.0, null))
    }

    @Test
    fun packWordsThatStartAName_beginTheNextLine() {
        assertLines("lapte 2 saci menajeri 3", line("lapte", 2.0, null), line("saci menajeri", 3.0, null))
        assertLines("lapte 2 saci de gunoi 3", line("lapte", 2.0, null), line("saci de gunoi", 3.0, null))
        assertLines("lapte 2 cutie pizza 5 1 leu", line("lapte", 2.0, null), line("cutie pizza", 5.0, 100))
    }

    @Test
    fun sizeOfTheProduct_staysInTheName() {
        assertLines("lapte 1 litru 5 4 lei", line("lapte 1 litru", 5.0, 400))
        assertLines("cola 2 litri 6 8 lei 50", line("cola 2 litri", 6.0, 850))
        assertLines("suc 500 ml 10 4 lei", line("suc 500 ml", 10.0, 400))
        assertLines("cafea 250 g boabe 3 20 lei", line("cafea 250 g boabe", 3.0, 2000))
        assertLines("cafea 250 g", line("cafea 250 g", null, null))
    }

    @Test
    fun sizeSaidAfterTheQuantity_joinsTheName() {
        assertLines("suc 6 sticle de 500 ml 4 lei", line("suc 500 ml", 6.0, 400))
        assertLines("suc șase sticle de 500 ml 4 lei", line("suc 500 ml", 6.0, 400))
        assertLines("cola 6 500 ml 4 lei", line("cola 500 ml", 6.0, 400))
        assertLines("apă 6 sticle de 2 litri 3 lei", line("apă 2 litri", 6.0, 300))
        assertLines("apă 6 sticle de 2 litri 3", line("apă 2 litri", 6.0, 300))
        assertLines("apă 6 sticle de 2 litri", line("apă 2 litri", 6.0, null))
        assertLines(
            "suc 6 sticle de 500 ml 4 lei și pâine 2",
            line("suc 500 ml", 6.0, 400), line("pâine", 2.0, null),
        )
        // The first number may be part of the name here, so nothing moves.
        assertLines("cablu 3 2,5 mm 10 4 lei", line("cablu 3 2,5 mm", 10.0, 400))
    }

    @Test
    fun aCount_isNeverThePrice() {
        assertLines("cola 2 litri 6 sticle", line("cola 2 litri", 6.0, null))
        assertLines("făină 1 kg 10 bucăți", line("făină 1 kg", 10.0, null))
        assertLines("bere 2 baxuri 6 sticle", line("bere", 2.0, null))
        assertLines("roșii 2 kg 5 bucata", line("roșii", 2.0, 500))
    }

    @Test
    fun spokenDecimalSize_staysInTheName() {
        assertLines("ulei 1 virgulă 5 litri 3 10 lei", line("ulei 1,5 litri", 3.0, 1000))
        assertLines("brânză 1 virgulă 5 kg 30 lei", line("brânză", 1.5, 3000))
    }

    @Test
    fun unitBeforeAnd_orAfterThePrice_startsNoLine() {
        assertLines("lapte 3 cutii și pâine 2", line("lapte", 3.0, null), line("pâine", 2.0, null))
        assertLines("roșii 2 kg 5 lei kg", line("roșii", 2.0, 500))
        assertLines("roșii 2 kg 5 lei kg pâine 3", line("roșii", 2.0, 500), line("pâine", 3.0, null))
    }

    @Test
    fun andInsideAPrice_isTheSamePrice() {
        assertLines("lapte 2 4 lei și 50 de bani", line("lapte", 2.0, 450))
        assertLines("lapte 2 4 lei și 50", line("lapte", 2.0, 450))
        assertLines("gumă 3 50 de bani", line("gumă", 3.0, 50))
        assertLines("lapte cinci 4 lei și 50 de bani pâine 2", line("lapte", 5.0, 450), line("pâine", 2.0, null))
    }

    @Test
    fun andBetweenLines_belongsToNeither() {
        assertLines("lapte 2 4 lei și pâine 3 2 lei", line("lapte", 2.0, 400), line("pâine", 3.0, 200))
        assertLines("lapte 2 4 lei și", line("lapte", 2.0, 400))
        assertLines("sare și piper 2 5 lei", line("sare și piper", 2.0, 500))
    }

    @Test
    fun compoundNumberWords_areOneAmount() {
        val p = InventoryLineParser.parse("ouă douăzeci și cinci 3 lei")!!
        assertEquals("ouă", p.nameText)
        assertEquals(25.0, p.quantity!!, 0.0)
        assertEquals(300L, p.priceBani)
    }
}
