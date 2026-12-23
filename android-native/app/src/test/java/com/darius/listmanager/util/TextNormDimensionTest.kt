package com.darius.listmanager.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** When spoken or written numbers are joined into a size. */
class TextNormDimensionTest {
    @Test
    fun peBetweenWordsStaysAWord() {
        assertEquals("paine pe gratar", TextNorm.normalize("pâine pe grătar"))
        assertEquals("surub pe lemn", TextNorm.normalize("șurub pe lemn"))
    }

    @Test
    fun peWithANumberOnOneSideOnlyStaysAWord() {
        assertEquals("camera pe 26x175", TextNorm.normalize("cameră pe 26 pe 175"))
        assertEquals("suport 2 pe perete", TextNorm.normalize("suport 2 pe perete"))
    }

    @Test
    fun peBetweenTwoNumbersIsASize() {
        assertEquals("26x175", TextNorm.normalize("26 pe 175"))
        assertEquals("cui 3,5x35", TextNorm.normalize("cui 3,5 pe 35"))
        assertEquals("cutie 4x5x6", TextNorm.normalize("cutie 4 pe 5 pe 6"))
    }

    @Test
    fun aCountBeforeANumberIsNotPartOfASize() {
        assertEquals("2 100 cuie", TextNorm.normalize("2 100 cuie"))
        assertEquals("2 100 cuie", TextNorm.normalize("  2  100 cuie"))
        assertEquals("100 cuie", SpokenQuantity.productText("2 100 cuie"))
        assertEquals(2, SpokenQuantity.from("2 100 cuie"))
    }

    @Test
    fun aSizeSaidWithoutASeparatorIsStillJoined() {
        assertEquals("camera 26x175", TextNorm.normalize("cameră 26 175"))
        assertEquals("26x175", TextNorm.normalize("26 175"))
    }
}
