package com.darius.listmanager.benchmark

import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.util.TextNorm
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * [PipelineAccuracyTest] at the size of the shop: phrases made from the names of a real
 * catalog kept outside this public repository. Skipped unless `LISTMANAGER_CATALOG_JSON`
 * names it (see docs/VOICE-BENCHMARK.md). It only measures and asserts nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalCatalogPipelineTest {
    @Serializable
    private data class Row(val id: Long, val name: String, val distributorId: Long, val aliases: String? = null)

    /** A product as a person would say it: a few words, then its size or measure. */
    private class Spoken(val product: ProductEntity, val words: List<String>, val measures: List<String>) {
        fun text(words: List<String> = this.words, measures: List<String> = this.measures) =
            (words + measures).joinToString(" ")
    }

    private val measure = Regex("\\d+(?:\\.\\d+)?(?:x\\d+(?:\\.\\d+)?)+|\\d+(?:\\.\\d+)?(?:l|ml|g|gr|kg|cm|mm|m|w)")

    private fun tokens(name: String): List<String> =
        TextNorm.normalize(name.replace(Regex("(?<=\\d),(?=\\d)"), ".")).split(Regex("[\\s()/,;]+"))

    private fun spoken(product: ProductEntity): Spoken? {
        val tokens = tokens(product.name)
        val words = tokens.filter { word -> word.length >= 3 && word.all { it in 'a'..'z' } }.take(3)
        return if (words.size < 2) null else Spoken(product, words, tokens.filter(measure::matches).take(1))
    }

    private fun garble(word: String, random: Random): String {
        if (word.length < 5 || random.nextInt(2) != 0) return word
        val at = 1 + random.nextInt(word.length - 2)
        return when (random.nextInt(3)) {
            0 -> word.removeRange(at, at + 1)
            1 -> word.substring(0, at) + word[at + 1] + word[at] + word.substring(at + 2)
            else -> word.substring(0, at) + "e" + word.substring(at + 1)
        }
    }

    /** Each phrase stands alone, so a few at a time gives the same answers sooner. */
    private fun inParallel(phrases: List<String>, pipeline: (String) -> List<Heard>): List<List<Heard>> {
        val pool = Executors.newFixedThreadPool(WORKERS)
        try {
            return pool.invokeAll(phrases.map { Callable { pipeline(it) } }).map { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun phrasesFromARealCatalog() {
        val path = System.getenv("LISTMANAGER_CATALOG_JSON")
        assumeTrue("LISTMANAGER_CATALOG_JSON is not set", path != null && File(path).exists())
        val random = Random(SEED)
        val all = Json { ignoreUnknownKeys = true }
            .decodeFromString<List<Row>>(File(path!!).readText())
            .map { ProductEntity(it.id, it.name, it.distributorId, it.aliases) }
            .shuffled(random)
        // Said, but not in the catalog the app has.
        val absent = all.take(HELD_OUT)
        val catalog = all.drop(HELD_OUT)
        val tokensById = catalog.associate { it.id to tokens(it.name).toSet() }
        val sayable = catalog.mapNotNull(::spoken)
        val measured = sayable.filter { it.measures.isNotEmpty() }

        /** Every spoken word and measure is in the product's own name. */
        fun fits(id: Long, spoken: Spoken) = tokensById.getValue(id).containsAll(spoken.words + spoken.measures)

        val report = File("build/pipeline-accuracy").also { it.mkdirs() }

        fun run(set: String, phrases: List<Pair<Spoken?, String>>, pipeline: (String) -> List<Heard>) {
            val counts = sortedMapOf<String, Int>()
            val lines = mutableListOf<String>()
            for ((said, heard) in phrases.zip(inParallel(phrases.map { it.second }, pipeline))) {
                val (target, phrase) = said
                val added = heard.filterIsInstance<Heard.Added>()
                val offered = heard.filterIsInstance<Heard.Asked>().flatMap { it.productIds }
                val grade = when {
                    target == null -> if (added.isEmpty()) "right" else "wrong"
                    added.any { it.productId != target.product.id && !fits(it.productId, target) } -> "wrong"
                    // Another product with all the spoken words: only the person knows which.
                    added.any { it.productId != target.product.id } -> "guess"
                    added.any { it.quantity != 1.0 } -> "wrong"
                    added.isNotEmpty() -> "right"
                    target.product.id in offered -> "asked"
                    offered.any { fits(it, target) } -> "sibling"
                    else -> "lost"
                }
                counts.merge(grade, 1, Int::plus)
                lines += "$grade\t$phrase\t${target?.product?.name}\t" +
                    added.joinToString { hit -> catalog.first { it.id == hit.productId }.name }
            }
            println("VOICE_PIPELINE_LOCAL set=$set phrases=${phrases.size} $counts")
            // Real product names: stays in the ignored build folder.
            File(report, "$set.tsv").writeText(lines.joinToString("\n"))
        }

        PipelineHarness(catalog).use { pipeline ->
            val said = sayable.shuffled(random).take(COUNT)
            val noisy = sayable.shuffled(random).take(COUNT)
                .map { it to it.text(words = it.words.map { word -> garble(word, random) }) }
            val shuffledMeasured = measured.shuffled(random).take(COUNT)
            val otherSize = shuffledMeasured.mapNotNull { spoken ->
                val other = spoken.measures.single().replace(Regex("^\\d")) { "${(it.value.toInt() % 9) + 1}" }
                val words = spoken.words.toSet()
                val exists = tokensById.values.any { other in it && it.containsAll(words) }
                if (exists) null else null to spoken.text(measures = listOf(other))
            }
            run("said", said.map { it to it.text() }, pipeline::list)
            run("noisy", noisy, pipeline::list)
            run("otherSize", otherSize, pipeline::list)
            run("absent", absent.mapNotNull(::spoken).map { null to it.text() }, pipeline::list)
            run("inventorySaid", said.map { it to it.text() }, pipeline::inventory)
            run("inventoryOtherSize", otherSize, pipeline::inventory)

            // One product with its count after it, the most common way to get a count wrong.
            val singles = said.map { it to 2 + random.nextInt(11) }
            for ((set, unit) in listOf("oneThenCountUnit" to " bucăți", "oneThenCount" to "")) {
                val missed = singles.mapNotNull { (spoken, count) ->
                    val phrase = "${spoken.text()} $count$unit"
                    val read = pipeline.quantities(phrase)
                    "$phrase\tread $read".takeIf { read != listOf(count) }
                }
                println("VOICE_PIPELINE_LOCAL set=$set phrases=${singles.size} quantityRight=${singles.size - missed.size}")
                File(report, "$set.tsv").writeText(missed.joinToString("\n"))
            }

            val lists = List(LISTS) { List(2 + random.nextInt(2)) { sayable.random(random) } }
            for ((set, separator) in listOf("lists" to " și ", "listsInOneBreath" to " ")) {
                var parts = 0
                var found = 0
                var cut = 0
                var wrong = 0
                val lines = mutableListOf<String>()
                val phrases = lists.map { items -> items.joinToString(separator) { it.text() } }
                val answers = inParallel(phrases, pipeline::list)
                lists.forEachIndexed { at, items ->
                    val phrase = phrases[at]
                    val heard = answers[at]
                    val reached = heard.flatMap {
                        when (it) {
                            is Heard.Added -> listOf(it.productId)
                            is Heard.Asked -> it.productIds
                            Heard.Unknown -> emptyList()
                        }
                    }.toSet()
                    parts += items.size
                    found += items.count { it.product.id in reached }
                    if (heard.size == items.size) cut++
                    wrong += heard.filterIsInstance<Heard.Added>()
                        .count { added -> items.none { fits(added.productId, it) } }
                    lines += "${heard.size}/${items.size}\t$phrase"
                }
                println("VOICE_PIPELINE_LOCAL set=$set phrases=$LISTS cutRight=$cut said=$parts found=$found wrong=$wrong")
                File(report, "$set.tsv").writeText(lines.joinToString("\n"))
            }

            // The same lists the way they are more likely said: counted, with extra words
            // around them, and with letters the recognizer got wrong.
            val counts = lists.map { items -> items.map { 2 + random.nextInt(11) } }
            val garbled = lists.map { items ->
                items.map { item -> item.text(words = item.words.map { word -> garble(word, random) }) }
            }
            val styles = linkedMapOf<String, (Int) -> String>(
                "countFirst" to { at ->
                    lists[at].indices.joinToString(" ") { "${counts[at][it]} ${lists[at][it].text()}" }
                },
                "countLast" to { at ->
                    lists[at].indices.joinToString(" ") { "${lists[at][it].text()} ${counts[at][it]} bucăți" }
                },
                "countLastBare" to { at ->
                    lists[at].indices.joinToString(" ") { "${lists[at][it].text()} ${counts[at][it]}" }
                },
                "natural" to { at ->
                    "mai pune " + lists[at].joinToString(" și încă ") { it.text() } + " te rog"
                },
                "noisyJoined" to { at -> garbled[at].joinToString(" și ") },
                "noisyOneBreath" to { at -> garbled[at].joinToString(" ") },
            )
            for ((set, style) in styles) {
                val phrases = lists.indices.map(style)
                val answers = inParallel(phrases, pipeline::list)
                val counted = set.startsWith("count")
                var said = 0
                var found = 0
                var cut = 0
                var wrong = 0
                var quantitiesRight = 0
                val lines = mutableListOf<String>()
                lists.forEachIndexed { at, items ->
                    val heard = answers[at]
                    val reached = heard.flatMap {
                        when (it) {
                            is Heard.Added -> listOf(it.productId)
                            is Heard.Asked -> it.productIds
                            Heard.Unknown -> emptyList()
                        }
                    }.toSet()
                    said += items.size
                    found += items.count { it.product.id in reached }
                    if (heard.size == items.size) cut++
                    wrong += heard.filterIsInstance<Heard.Added>()
                        .count { added -> items.none { fits(added.productId, it) } }
                    val read = if (counted) pipeline.quantities(phrases[at]) else null
                    if (read == counts[at]) quantitiesRight++
                    lines += "${heard.size}/${items.size}\t${phrases[at]}" +
                        if (read != null && read != counts[at]) "\tread $read, said ${counts[at]}" else ""
                }
                val quantities = if (counted) " allQuantitiesRight=$quantitiesRight" else ""
                println("VOICE_PIPELINE_LOCAL set=$set phrases=$LISTS cutRight=$cut said=$said found=$found wrong=$wrong$quantities")
                File(report, "$set.tsv").writeText(lines.joinToString("\n"))
            }
        }
    }

    private companion object {
        const val SEED = 11
        const val COUNT = 300
        const val HELD_OUT = 200
        const val LISTS = 80
        const val WORKERS = 6
    }
}
