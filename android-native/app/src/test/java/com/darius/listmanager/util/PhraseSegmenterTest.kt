package com.darius.listmanager.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PhraseSegmenterTest {

    /** Fake catalog: any window equal (case-insensitive) to a known product scores 1.0. */
    private fun scorer(vararg products: String): (String) -> Double = { window ->
        val n = window.lowercase().trim()
        if (products.any { it.lowercase() == n }) 1.0 else 0.0
    }

    @Test
    fun splitsMultipleProductsSaidInOneBreath() {
        val out = PhraseSegmenter.segment(
            "lalele pâine albă ouă",
            threshold = 0.6,
            scoreOf = scorer("lalele", "pâine albă", "ouă")
        )
        assertEquals(listOf("lalele", "pâine albă", "ouă"), out)
    }

    @Test
    fun prefersLongerProductNameOverPrefix() {
        val out = PhraseSegmenter.segment(
            "pâine albă",
            threshold = 0.6,
            scoreOf = scorer("pâine", "pâine albă")
        )
        assertEquals(listOf("pâine albă"), out)
    }

    @Test
    fun singleProduct_returnsOneSegment() {
        val out = PhraseSegmenter.segment("lapte", threshold = 0.6, scoreOf = scorer("lapte"))
        assertEquals(listOf("lapte"), out)
    }

    @Test
    fun leadingQuantityStaysWithTheFollowingProductName() {
        val out = PhraseSegmenter.segment(
            "două lapte Zuzu",
            threshold = 0.6,
            scoreOf = scorer("lapte", "lapte Zuzu", "Zuzu")
        )
        assertEquals(listOf("două lapte Zuzu"), out)
    }

    @Test
    fun eachLeadingQuantityStaysWithItsProduct() {
        val out = PhraseSegmenter.segment(
            "două lapte trei ouă",
            threshold = 0.6,
            scoreOf = scorer("lapte", "ouă")
        )
        assertEquals(listOf("două lapte", "trei ouă"), out)
    }

    @Test
    fun naturalConnectorsAndCommandsDoNotBecomeUnknownProducts() {
        val out = PhraseSegmenter.segment(
            "te rog pune două lapte Zuzu și trei ouă, apoi adaugă o pâine albă plus patru ape",
            threshold = 0.6,
            maxWindow = 7,
            scoreOf = scorer("lapte Zuzu", "ouă", "pâine albă", "ape")
        )
        assertEquals(
            listOf("două lapte Zuzu", "trei ouă", "o pâine albă", "patru ape"),
            out,
        )
    }

    @Test
    fun conversationalRequestAndCountUnitsAreRemovedAroundProducts() {
        val out = PhraseSegmenter.segment(
            "aș vrea să adaug două baxuri de apă și trei bucăți de săpun",
            threshold = 0.6,
            scoreOf = scorer("apă", "săpun")
        )
        assertEquals(listOf("două apă", "trei săpun"), out)
    }

    @Test
    fun connectorInsideCatalogProductNameIsPreserved() {
        val out = PhraseSegmenter.segment(
            "sare și piper apoi ouă",
            threshold = 0.6,
            scoreOf = scorer("sare și piper", "ouă")
        )
        assertEquals(listOf("sare și piper", "ouă"), out)
    }

    @Test
    fun punctuationSeparatesProductsAndIsNotKeptInTheirNames() {
        val out = PhraseSegmenter.segment(
            "lapte; ouă, pâine!",
            threshold = 0.6,
            scoreOf = scorer("lapte", "ouă", "pâine")
        )
        assertEquals(listOf("lapte", "ouă", "pâine"), out)
    }

    @Test
    fun catalogNamesCanUseSevenWordWindows() {
        val longName = "detergent lichid pentru rufe colorate parfum floral"
        val out = PhraseSegmenter.segment(
            "$longName ouă",
            threshold = 0.6,
            maxWindow = 7,
            scoreOf = scorer(longName, "ouă")
        )
        assertEquals(listOf(longName, "ouă"), out)
    }

    @Test
    fun unmatchedWordsBetweenProductsGroupedAsLeftover() {
        val out = PhraseSegmenter.segment(
            "lapte xyz abc",
            threshold = 0.6,
            scoreOf = scorer("lapte")
        )
        assertEquals(listOf("lapte", "xyz abc"), out)
    }

    @Test
    fun nothingMatches_wholePhraseIsOneSegment() {
        val out = PhraseSegmenter.segment("xyz abc", threshold = 0.6, scoreOf = scorer("lapte"))
        assertEquals(listOf("xyz abc"), out)
    }

    @Test
    fun blankInput_returnsEmpty() {
        assertEquals(emptyList<String>(), PhraseSegmenter.segment("   ", threshold = 0.6, scoreOf = scorer()))
    }

    /** Like [scorer], and a product followed by a size still scores [withSize]. */
    private fun sizedScorer(withSize: Double, vararg products: String): (String) -> Double = { window ->
        val exact = scorer(*products)(window)
        val words = window.trim().split(" ")
        if (exact > 0.0 || words.size < 2 || !PhraseSegmenter.isDimension(words.last())) exact
        else if (scorer(*products)(words.dropLast(1).joinToString(" ")) > 0.0) withSize else 0.0
    }

    @Test
    fun aSizeStaysWithItsProductAndIsNotACount() {
        val segments = PhraseSegmenter.segment(
            "cameră nova 20 * 175 șurub 3,5 * 35",
            threshold = 0.6,
            maxWindow = 7,
            scoreOf = sizedScorer(0.7, "cameră nova", "șurub"),
        )

        assertEquals(listOf("cameră nova 20x175", "șurub 3.5x35"), segments)
        assertEquals(listOf(1, 1), segments.map(SpokenQuantity::from))
    }

    @Test
    fun aSizeSaidWithPeXOrSlashIsOneToken() {
        val segments = PhraseSegmenter.segment(
            "două șurub 6 pe 100 cutii 40 x 30 x 20 cuie 3,5/35",
            threshold = 0.6,
            maxWindow = 7,
            scoreOf = sizedScorer(0.7, "șurub", "cutii", "cuie"),
        )

        assertEquals(listOf("două șurub 6x100", "cutii 40x30x20", "cuie 3.5x35"), segments)
        assertEquals(listOf(2, 1, 1), segments.map(SpokenQuantity::from))
    }

    @Test
    fun thePeThatIntroducesASizeIsDropped() {
        val segments = PhraseSegmenter.segment(
            "roată zenit pe 26 pe 175 ceai",
            threshold = 0.6,
            maxWindow = 7,
            scoreOf = sizedScorer(0.7, "roată zenit", "ceai"),
        )

        assertEquals(listOf("roată zenit 26x175", "ceai"), segments)
    }

    @Test
    fun aPeThatIsNotBeforeASizeIsKept() {
        val segments = PhraseSegmenter.segment(
            "husă pe 2 locuri",
            threshold = 0.6,
            scoreOf = scorer("husă pe 2 locuri"),
        )

        assertEquals(listOf("husă pe 2 locuri"), segments)
    }

    @Test
    fun aMisheardSizeDoesNotPullItsProductUnderTheThreshold() {
        val segments = PhraseSegmenter.segment(
            "cameră nova 26/1751",
            threshold = 0.6,
            maxWindow = 7,
            scoreOf = sizedScorer(0.4, "cameră nova"),
        )

        assertEquals(listOf("cameră nova", "26x1751"), segments)
    }

    /**
     * A catalog where each listed window scores what it says and is best matched by a
     * product made of the given words (the word set is the product). Unlisted windows score 0.
     */
    private class FakeMatches(vararg entries: Triple<String, Double, Set<String>>) {
        private val byWindow = entries.associate { (window, score, words) -> window to (score to words) }
        fun score(window: String) = byWindow[window]?.first ?: 0.0
        fun strays(window: String, word: String, rest: String): Boolean {
            val product = byWindow[window]?.second ?: return false
            return word !in product && byWindow[rest]?.second == product
        }
        fun segment(text: String) =
            PhraseSegmenter.segment(text, threshold = 0.62, maxWindow = 7, strays = ::strays, scoreOf = ::score)
    }

    @Test
    fun aWordInFrontOfABetterMatchStaysWithTheWordBeforeIt() {
        // "perie sârmă" is one product said just under the threshold; "sârmă săpun vase"
        // only clears it because of "săpun vase", which scores far better on its own.
        val soap = setOf("săpun", "vase", "lichid")
        val catalog = FakeMatches(
            Triple("perie sârmă", 0.61, setOf("perie", "sârmă")),
            Triple("sârmă săpun vase", 0.64, soap),
            Triple("săpun vase", 0.87, soap),
        )

        assertEquals(listOf("perie sârmă", "săpun vase"), catalog.segment("perie sârmă săpun vase"))
    }

    @Test
    fun aLastWordThatStartsAnotherProductKeepsItsSize() {
        val wheel = setOf("roată", "zenit", "26x175")
        val catalog = FakeMatches(
            Triple("roată zenit 26x175", 0.63, wheel),
            Triple("roată zenit 26x175 cui", 0.64, wheel),
            Triple("cui", 1.0, setOf("cui")),
            Triple("cui 3.5x35", 0.68, setOf("cui", "3.5x35")),
        )

        assertEquals(
            listOf("roată zenit 26x175", "cui 3.5x35"),
            catalog.segment("roată zenit pe 26 pe 175 cui 3,5 pe 35"),
        )
    }

    @Test
    fun aProductWhoseAliasScoresHigherThanItsNameStaysWhole() {
        // The alias "olimpia" scores above the full name, but "brânză" is the same product.
        val cheese = setOf("brânză", "olimpia")
        val catalog = FakeMatches(
            Triple("brânză", 0.7, cheese),
            Triple("olimpia", 1.36, cheese),
            Triple("brânză olimpia", 1.07, cheese),
        )

        assertEquals(listOf("brânză olimpia"), catalog.segment("brânză olimpia"))
    }

    @Test
    fun aLastWordOfTheSameProductIsKeptEvenWhenItMatchesAnother() {
        val bread = setOf("franzelă", "neagră")
        val catalog = FakeMatches(
            Triple("franzelă", 0.9, bread),
            Triple("franzelă neagră", 1.07, bread),
            Triple("neagră", 0.7, setOf("vopsea", "neagră")),
        )

        assertEquals(listOf("franzelă neagră"), catalog.segment("franzelă neagră"))
    }

    @Test
    fun aFirstWordWithNothingUnmatchedBeforeItStays() {
        // Alone it would only become an unknown item, so it stays with the match.
        val soap = setOf("săpun", "vase", "lichid")
        val catalog = FakeMatches(
            Triple("sârmă săpun vase", 0.64, soap),
            Triple("săpun vase", 0.87, soap),
        )

        assertEquals(listOf("sârmă săpun vase"), catalog.segment("sârmă săpun vase"))
    }

    @Test
    fun aFirstWordStaysWhenTheRestIsAnotherProduct() {
        // "cutie surub" is a product of its own; "surub" alone is better matched by another.
        val catalog = FakeMatches(
            Triple("cutie surub", 0.7, setOf("set", "organizator")),
            Triple("surub", 1.36, setOf("surub")),
        )

        assertEquals(listOf("mov", "cutie surub"), catalog.segment("mov cutie surub"))
    }

    @Test
    fun aCodeInFrontOfAMatchIsNotMovedToTheUnmatchedWords() {
        // "kx-12" names one variant; a sibling variant winning does not make it stray.
        val sibling = setOf("kx-14", "pară", "duș")
        val catalog = FakeMatches(
            Triple("kx-12 pară duș", 0.7, sibling),
            Triple("pară duș", 1.36, sibling),
        )

        assertEquals(listOf("mov", "kx-12 pară duș"), catalog.segment("mov kx-12 pară duș"))
    }

    @Test
    fun aLastWordThatOnlyRidesInFrontOfTheNextProductStays() {
        val tablecloth = setOf("față", "masă", "tradițională")
        val rug = setOf("covor", "antiderapant")
        val catalog = FakeMatches(
            Triple("față masă", 0.9, tablecloth),
            Triple("față masă clasică", 0.92, tablecloth),
            Triple("clasică covor antiderapant", 0.7, rug),
            Triple("covor antiderapant", 1.0, rug),
        )

        assertEquals(
            listOf("față masă clasică", "covor antiderapant"),
            catalog.segment("față masă clasică covor antiderapant"),
        )
    }

    @Test
    fun aLastWordThatStartsNothingStaysWithTheMatch() {
        val juice = setOf("suc", "mere")
        val catalog = FakeMatches(
            Triple("suc mere", 0.9, juice),
            Triple("suc mere natural", 0.95, juice),
        )

        assertEquals(listOf("suc mere natural"), catalog.segment("suc mere natural"))
    }

    @Test
    fun aCompoundCount_staysWithItsProduct() {
        val catalog = setOf("oua", "cutii", "lapte")
        val segments = PhraseSegmenter.segment(
            text = "douazeci si cinci de cutii si doua sute de oua",
            threshold = 0.62,
            maxWindow = 7,
        ) { window -> if (TextNorm.normalize(window) in catalog) 1.0 else 0.0 }

        assertEquals(listOf(25, 200), segments.map(SpokenQuantity::from))
        assertEquals(listOf("cutii", "oua"), segments.map(SpokenQuantity::productText))
    }

    @Test
    fun joiningWordsLeadToTheNextProduct() {
        val scores = mapOf("pâine" to 1.3, "și lapte" to 0.75, "lapte" to 1.3)

        assertEquals(
            listOf("pâine", "lapte"),
            PhraseSegmenter.segment("pâine și lapte", threshold = 0.62) { scores[it] ?: 0.0 },
        )
    }

    @Test
    fun aJoiningWordInsideANameStays() {
        val scores = mapOf("sare" to 0.7, "sare și piper" to 1.4, "piper" to 0.7, "plus detergent" to 1.2, "detergent" to 0.8)

        assertEquals(
            listOf("sare și piper", "plus detergent"),
            PhraseSegmenter.segment("sare și piper și plus detergent", threshold = 0.62) { scores[it] ?: 0.0 },
        )
    }

    @Test
    fun aCountBeforeASeparatorBelongsToTheProductBeforeIt() {
        val scores = mapOf("pâine" to 1.3, "lapte" to 1.3)
        fun cut(text: String) = PhraseSegmenter.segment(text, threshold = 0.62) { scores[it] ?: 0.0 }

        assertEquals(listOf("2 pâine", "3 lapte"), cut("pâine 2 și lapte 3"))
        assertEquals(listOf("doi pâine", "lapte"), cut("pâine doi, lapte"))
        assertEquals(listOf("pâine", "2 lapte"), cut("pâine 2 lapte"))
        assertEquals(listOf("2 pâine", "3"), cut("2 pâine 3"))
    }

    @Test
    fun anAmountIsNeverAProduct() {
        // "3l" is close to every name with a "2L" in it.
        val scores = mapOf("apă" to 1.3, "3l" to 0.9, "5 kg" to 0.9)
        fun cut(text: String) = PhraseSegmenter.parts(text, threshold = 0.62) { scores[it] ?: 0.0 }

        assertEquals(
            listOf(PhraseSegmenter.Part("apă", matched = true, continues = false), PhraseSegmenter.Part("3l", matched = false, continues = true)),
            cut("apă 3l"),
        )
        assertEquals(PhraseSegmenter.Part("5 kg", matched = false, continues = true), cut("apă 5 kg").last())
    }

    @Test
    fun wordsOfOneProductAreNotCutAtAnAlias() {
        val scores = mapOf("șurub" to 1.36, "șurub metric cap" to 0.7, "metric cap" to 0.8)

        assertEquals(
            listOf("șurub metric cap"),
            PhraseSegmenter.segment(
                "șurub metric cap",
                threshold = 0.62,
                isOneProduct = { it == "șurub metric cap" },
            ) { scores[it] ?: 0.0 },
        )
    }

    @Test
    fun aPackageAfterACountDoesNotHideIt() {
        val scores = mapOf("pâine" to 1.3, "lapte" to 1.3)
        fun cut(text: String) = PhraseSegmenter.segment(text, threshold = 0.62) { scores[it] ?: 0.0 }

        assertEquals(listOf("2 pâine", "lapte"), cut("pâine 2 bucăți și lapte"))
        assertEquals(listOf("pâine", "2 lapte"), cut("pâine 2 cutii lapte"))
    }

    @Test
    fun countsSaidAfterEachProductStayWithTheirProduct() {
        val scores = mapOf("pâine" to 1.3, "lapte" to 1.3, "cuie" to 1.3)
        fun cut(text: String) = PhraseSegmenter.segment(text, threshold = 0.62) { scores[it] ?: 0.0 }

        assertEquals(listOf("2 pâine", "3 lapte"), cut("pâine 2 bucăți lapte 3 bucăți"))
        assertEquals(listOf("2 pâine", "3 lapte", "4 cuie"), cut("pâine 2 lapte 3 cuie 4"))
        assertEquals(listOf("2 pâine", "3 lapte"), cut("mai pune pâine două cutii lapte trei cutii te rog").map {
            it.replace("două", "2").replace("trei", "3")
        })
        // A product the catalog lacks keeps its own count too.
        assertEquals(listOf("2 dibluri", "3 lapte"), cut("dibluri 2 bucăți lapte 3 bucăți"))
        // A count that opens the phrase means counts come first.
        assertEquals(listOf("2 pâine", "3 lapte"), cut("2 pâine 3 lapte"))
    }

    @Test
    fun aNumberThatMayBeASizeOrAMeasureIsNotTakenForACount() {
        val scores = mapOf("wd 40" to 1.2, "wd" to 1.0, "adeziv" to 1.3, "lapte" to 1.3)
        fun cut(text: String) = PhraseSegmenter.segment(text, threshold = 0.62) { scores[it] ?: 0.0 }

        // The number closes the phrase, but the matcher reads it as part of the name.
        assertEquals(listOf("wd 40"), cut("wd 40"))
        assertEquals(listOf("adeziv", "5 kg", "2 lapte"), cut("adeziv 5 kg lapte 2"))
        assertEquals(listOf("adeziv", "5 kg", "2 lapte"), cut("adeziv 5 kg și lapte 2"))
    }

    @Test
    fun countsInWordsFollowTheirProductsToo() {
        val scores = mapOf("pâine" to 1.3, "lapte" to 1.3)
        fun cut(text: String) = PhraseSegmenter.segment(text, threshold = 0.62) { scores[it] ?: 0.0 }

        assertEquals(listOf("două pâine", "trei lapte"), cut("pâine două lapte trei"))
        // "o" and "nouă" are counts when a package follows them.
        assertEquals(listOf("o pâine", "2 lapte"), cut("pâine o bucată lapte 2 bucăți"))
        assertEquals(listOf("nouă pâine", "2 lapte"), cut("pâine nouă bucăți lapte 2 bucăți"))
    }

    @Test
    fun aCountIsNotReadAsPartOfAName() {
        // The matcher scores the name with the count as high as without it.
        val scores = mapOf("pensule" to 1.0, "pensule 4 bucăți" to 1.1)
        fun cut(text: String, soldAs: String?) = PhraseSegmenter.segment(
            text,
            threshold = 0.62,
            isOneProduct = { true },
            namesAPack = { _, count -> count == soldAs },
        ) { scores[it] ?: 0.0 }

        assertEquals(listOf("4 pensule"), cut("pensule 4 bucăți", soldAs = null))
        assertEquals(listOf("pensule 4 bucăți"), cut("pensule 4 bucăți", soldAs = "4"))
    }

    @Test
    fun wordsAfterDeDescribeWhatIsBeforeThem() {
        val scores = mapOf("lapte" to 1.3, "migdale" to 1.3, "mere" to 1.3, "cuie" to 1.3, "pâine" to 1.3)
        fun cut(text: String) = PhraseSegmenter.segment(text, threshold = 0.62) { scores[it] ?: 0.0 }

        assertEquals(listOf("lapte de migdale", "pâine"), cut("lapte de migdale pâine"))
        assertEquals(listOf("suc de mere"), cut("suc de mere"))
        assertEquals(listOf("cuie de 5", "pâine"), cut("cuie de 5 și pâine"))
        // After a count, "de" only joins it to the product.
        assertEquals(listOf("20 mere"), cut("20 de mere"))
    }

    @Test
    fun oneProductDoesNotTakeTheCountOfTheNext() {
        val scores = mapOf("iaurt natural" to 1.1, "pâine" to 1.3)

        assertEquals(
            listOf("iaurt natural", "2 pâine"),
            PhraseSegmenter.segment(
                "iaurt natural 2 pâine",
                threshold = 0.62,
                isOneProduct = { it == "iaurt natural 2" },
            ) { scores[it] ?: 0.0 },
        )
    }
}
