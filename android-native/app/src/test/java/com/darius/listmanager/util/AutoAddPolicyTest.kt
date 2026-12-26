package com.darius.listmanager.util

import com.darius.listmanager.data.local.entity.ProductEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoAddPolicyTest {
    private fun product(id: Long, name: String, aliases: String? = null) = ProductEntity(id, name, 1, aliases)

    private fun sure(match: ProductEntity, vararg others: ProductEntity, said: List<String>) =
        AutoAddPolicy.isSure(
            said.map(SpokenQuantity::productText),
            match,
            ProductRanker.prepare(listOf(match) + others),
        )

    @Test
    fun aSizeThatDiffersIsNotSure() {
        val screw = product(1, "Surub 4x40")

        assertTrue(sure(screw, said = listOf("șurub 4x40")))
        assertTrue(sure(screw, said = listOf("șurub 4 pe 40")))
        assertFalse(sure(screw, said = listOf("șurub 4x400")))
        assertFalse(sure(screw, said = listOf("șurub 40x4")))
        assertFalse(sure(screw, said = listOf("șurub 40x40")))
    }

    @Test
    fun aDecimalIsNotTheSameDigitsWithoutIt() {
        val whole = product(1, "Adeziv 25 kg")
        val decimal = product(2, "Adeziv 2,50 kg")

        assertTrue(sure(decimal, whole, said = listOf("adeziv 2.5 kg")))
        assertFalse(sure(whole, decimal, said = listOf("adeziv 2.5 kg")))
        assertFalse(sure(product(3, "Surub 3,5x35"), said = listOf("șurub 35x35")))
    }

    @Test
    fun partOfALongerSizeIsEnough() {
        val box = product(1, "Cutie 40x30x20")

        assertTrue(sure(box, said = listOf("cutie 40x30")))
        assertTrue(sure(box, said = listOf("cutie 30x20")))
        assertFalse(sure(box, said = listOf("cutie 40x20")))
    }

    @Test
    fun aWordTheProductLacksIsNotSure() {
        val milk = product(1, "Lapte Zuzu 1L", "lapte")

        assertFalse(sure(milk, said = listOf("lapte de cocos")))
        // Misheard, or another ending.
        assertTrue(sure(milk, said = listOf("lapte zuzzu")))
        assertTrue(sure(product(2, "Camere bicicleta"), said = listOf("cameră pentru bicicletă")))
    }

    @Test
    fun severalProductsWithTheSpokenWordsAreNotSure() {
        val wood = product(1, "Surub lemn 4x40")
        val tin = product(2, "Surub autoforant 4x40")

        assertFalse(sure(wood, tin, said = listOf("șurub 4x40")))
        assertTrue(sure(wood, tin, said = listOf("șurub lemn 4x40")))
    }

    @Test
    fun aWholeNameOrAliasWinsOverLongerNames() {
        val bread = product(1, "Paine alba", "paine")
        val sliced = product(2, "Paine alba feliata")

        assertTrue(sure(bread, sliced, said = listOf("pâine albă")))
        assertTrue(sure(bread, sliced, said = listOf("pâine")))
        // Unless two products are called that.
        assertFalse(sure(bread, sliced.copy(aliases = "paine"), said = listOf("pâine")))
    }

    @Test
    fun anotherHypothesisExplainsWordsButNotAnotherNumber() {
        val milk = product(1, "Lapte Zuzu 1L")
        val screw = product(2, "Surub 4x40")

        assertTrue(sure(milk, said = listOf("lac te suzi", "lapte zuzu")))
        assertFalse(sure(screw, said = listOf("șurub 4x400", "șurub 4x40")))
    }

    @Test
    fun numbersAreWrittenOneWay() {
        assertEquals(setOf("3.5x35"), TextNorm.exactSizes(TextNorm.normalize("surub 3,50 x 35")))
        assertEquals(setOf("3.5x35"), TextNorm.exactSizes("surub 3.5/35"))
        assertEquals(setOf("40x30", "30x20", "40x30x20"), TextNorm.exactSizes("cutie 40x30x20"))
        assertEquals(setOf("2.5", "100"), TextNorm.exactNumbers(TextNorm.normalize("adeziv 2,50 kg 100 buc.")))
    }

    @Test
    fun productsWithEveryWordAreFoundInAnyOrder() {
        val catalog = ProductRanker.prepare(
            listOf(
                product(1, "CS 35050 ȘURUB DE CONSTRUCȚII CU CAP ÎNECAT"),
                product(2, "Surub metric cap 8x40"),
                product(3, "Surub", "surub"),
            ),
        )

        assertEquals(setOf(1L), AutoAddPolicy.withEveryWord("surub constructii cap", catalog))
        assertEquals(setOf(2L), AutoAddPolicy.withEveryWord("cap metric surub", catalog))
        assertEquals(emptySet<Long>(), AutoAddPolicy.withEveryWord("surub metric 8x50", catalog))
        // One word says too little.
        assertEquals(emptySet<Long>(), AutoAddPolicy.withEveryWord("surub", catalog))
    }

    @Test
    fun theFirstWordSaysWhatAProductIs() {
        val tea = product(1, "Ceai verde bio", "verde bio ceai")

        assertTrue(AutoAddPolicy.startsLike("ceai verde", tea))
        assertFalse(AutoAddPolicy.startsLike("verde", tea))
        assertTrue(AutoAddPolicy.startsLike("verde", tea.copy(aliases = "verde")))
    }

    @Test
    fun rawWordsAreNormalizedBeforeComparing() {
        val catalog = ProductRanker.prepare(listOf(product(1, "Surub autoforant cap hexagonal")))

        assertTrue(AutoAddPolicy.isInOneProduct("Șurub autoforant", catalog))
        assertEquals(setOf(1L), AutoAddPolicy.withEveryWord("Șurub cap hexagonal", catalog))
        assertTrue(AutoAddPolicy.hasEveryWord("și șurub", product(1, "Surub")))
    }

    @Test
    fun unitsMustAgreeWhenBothAreKnown() {
        val paint = product(1, "Vopsea alba 5 kg")

        assertTrue(sure(paint, said = listOf("vopsea albă 5kg")))
        assertTrue(sure(paint, said = listOf("vopsea albă 5000 g")))
        assertFalse(sure(paint, said = listOf("vopsea albă 5l")))
        // A name without a unit says nothing against it.
        assertTrue(sure(product(2, "Vopsea alba 5"), said = listOf("vopsea albă 5l")))
        assertFalse(sure(product(3, "Bec auto 7W"), said = listOf("bec auto h7")))
    }

    @Test
    fun aWordOfTheCatalogIsNotAMisheardOne() {
        val pear = product(1, "Suc natural de pere 1L")

        assertTrue(sure(pear, said = listOf("suc natural de mere 1l")))
        assertFalse(sure(pear, product(2, "Mere"), said = listOf("suc natural de mere 1l")))
    }
}
