package com.darius.listmanager.util

import com.darius.listmanager.data.local.entity.ProductEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AliasPhraseTest {
    private val product = ProductEntity(1, "Pâine albă 2,5 kg", 1, "franzelă, pâine de casă|chiflă")

    private fun of(spoken: String) = AliasPhrase.of(spoken, product)

    @Test
    fun theSpokenQuantityIsLeftOut() {
        assertEquals("cozonac", of("doi cozonac"))
        assertEquals("cozonac", of("douăzeci și cinci de cozonac"))
        assertEquals("cozonac", of("3x cozonac"))
    }

    @Test
    fun theWordsStayAsSaid() {
        assertEquals("șurub pe lemn", of("o șurub pe lemn"))
        assertEquals("2 x 4 scândură", of("2 x 4 scândură"))
    }

    @Test
    fun aDecimalCommaBecomesAPoint() {
        assertEquals("cartofi 2.5 kg", of("cartofi 2,5 kg"))
        assertEquals("2.5 kg cartofi", of("2,5 kg cartofi"))
    }

    @Test
    fun whatTheServerWouldRefuseIsSkipped() {
        assertNull(of("ab"))
        assertNull(of("123 456"))
        assertNull(of("lapte, ouă"))
        assertNull(of("lapte | ouă"))
        assertNull(of("a".repeat(81)))
        assertEquals("a".repeat(80), of("a".repeat(80)))
    }

    @Test
    fun aNameOrAliasTheProductAlreadyHasIsSkipped() {
        assertNull(of("paine alba 2.5 KG"))
        assertNull(of("Franzela"))
        assertNull(of("două paine de casa"))
        assertNull(of("chifla"))
    }
}
