package com.darius.listmanager.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Gson builds the DTOs by reflection, so the shrunk release build needs a keep rule for each. */
class ReleaseShrinkRulesTest {

    @Test
    fun everyDtoHasAKeepRule() {
        // Unit tests run in the module folder.
        val dtos = Regex("""\bclass\s+(\w+)""")
            .findAll(File("src/main/java/com/darius/listmanager/network/DTOs.kt").readText())
            .map { it.groupValues[1] }
            .toSet()
        val rules = File("proguard-rules.pro").readText()
        val kept = Regex("""com\.darius\.listmanager\.network\.(\w+)""")
            .findAll(rules)
            .map { it.groupValues[1] }
            .toSet()

        assertTrue("No classes found in DTOs.kt", dtos.isNotEmpty())
        assertEquals("DTO classes without a keep rule", emptySet<String>(), dtos - kept)
        assertEquals("Keep rules for classes that no longer exist", emptySet<String>(), kept - dtos)
    }
}
