package com.darius.listmanager.benchmark

import com.darius.listmanager.data.local.entity.ProductEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * What a dictated phrase ends up as, from the words to the list. The other benchmarks grade
 * the ranker alone; a wrong product on the list also depends on how the phrase was cut, on
 * what the catalog search returned and on the decision to add without asking.
 *
 * Every case in `pipeline.json` records the grade it gets today. A change that moves a case,
 * either way, fails until the file says so, which shows the effect of the change in its diff.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PipelineAccuracyTest {
    @Serializable
    private data class Corpus(
        @SerialName("schema_version") val schemaVersion: Int,
        @SerialName("privacy_mode") val privacyMode: String,
        val catalogs: Map<String, List<Product>>,
        val cases: List<Case>,
    )

    @Serializable
    private data class Product(val id: Long, val name: String, val aliases: String? = null)

    @Serializable
    private data class Case(
        val id: String,
        val catalog: String,
        val say: String,
        val mode: Mode = Mode.LIST,
        val expect: List<Expected>,
        val today: Grade,
    )

    @Serializable
    private enum class Mode {
        @SerialName("list") LIST,
        @SerialName("inventory") INVENTORY,
    }

    /**
     * One product that was said. [product] is null when the catalog does not have it. With
     * [ask], several products fit the words equally, so adding any of them would be a guess.
     */
    @Serializable
    private data class Expected(val product: Long? = null, val quantity: Double = 1.0, val ask: Boolean = false)

    @Serializable
    private enum class Grade {
        /** Added what was said, asked where only the person can tell, or found nothing to add. */
        @SerialName("right") RIGHT,

        /** The product is among the suggestions: one tap more than needed. */
        @SerialName("asked") ASKED,

        /** The utterance was cut into another number of products than were said. */
        @SerialName("miscut") MISCUT,

        /** A product that was said is neither added nor offered. */
        @SerialName("lost") LOST,

        /** Something that was not said, or not that many of it, was added without asking. */
        @SerialName("wrong") WRONG,
    }

    private fun grade(case: Case, heard: List<Heard>): Grade {
        val addable = case.expect.filter { it.product != null && !it.ask }
        val wrong = heard.filterIsInstance<Heard.Added>()
            .any { added -> addable.none { it.product == added.productId && it.quantity == added.quantity } }
        val added = heard.filterIsInstance<Heard.Added>().map { it.productId }.toSet()
        val offered = heard.filterIsInstance<Heard.Asked>().flatMap { it.productIds }.toSet()
        // Inventory has no suggestions: a row it is not sure about keeps the spoken words.
        val lost = case.expect.any {
            it.product != null && it.product !in added && it.product !in offered &&
                !(it.ask && case.mode == Mode.INVENTORY)
        }
        return when {
            wrong -> Grade.WRONG
            lost -> Grade.LOST
            heard.size != case.expect.size -> Grade.MISCUT
            addable.any { it.product !in added } -> Grade.ASKED
            else -> Grade.RIGHT
        }
    }

    @Test
    fun everyPhraseEndsAsRecorded() {
        val corpus = Json.decodeFromString<Corpus>(
            requireNotNull(javaClass.classLoader?.getResource("voice-benchmark/pipeline.json")).readText(),
        )
        assertEquals(1, corpus.schemaVersion)
        assertEquals("invented-text-only", corpus.privacyMode)
        assertEquals("Duplicate case ids", corpus.cases.size, corpus.cases.map { it.id }.toSet().size)
        corpus.cases.forEach { case ->
            val ids = requireNotNull(corpus.catalogs[case.catalog]) { case.id }.map { it.id }
            assertTrue(case.id, case.expect.mapNotNull { it.product }.all { it in ids })
        }

        val moved = mutableListOf<String>()
        val grades = mutableListOf<Grade>()
        for ((catalog, cases) in corpus.cases.groupBy { it.catalog }) {
            val products = corpus.catalogs.getValue(catalog).map { ProductEntity(it.id, it.name, 1, it.aliases) }
            PipelineHarness(products).use { pipeline ->
                for (case in cases) {
                    val heard = when (case.mode) {
                        Mode.LIST -> pipeline.list(case.say)
                        Mode.INVENTORY -> pipeline.inventory(case.say)
                    }
                    val grade = grade(case, heard)
                    grades += grade
                    if (grade != case.today) {
                        moved += "${case.id} \"${case.say}\": ${case.today} -> $grade, heard $heard"
                    }
                }
            }
        }

        println(
            "VOICE_PIPELINE cases=${grades.size} " +
                Grade.entries.joinToString(" ") { grade -> "${grade.name.lowercase()}=${grades.count { it == grade }}" },
        )
        assertTrue(
            "These cases no longer end as pipeline.json records:\n" + moved.joinToString("\n"),
            moved.isEmpty(),
        )
    }
}
