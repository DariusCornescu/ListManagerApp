package com.darius.listmanager.data.usecase

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.util.QueryVariants
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.text.Normalizer

/** The catalog search ignores case and Romanian diacritics, on both sides. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CatalogSearchDiacriticsTest {
    private lateinit var database: AppDatabase

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        runBlocking {
            database.distributorDao().insert(DistributorEntity(1, "Furnizor"))
            database.productDao().insert(ProductEntity(1, "Șurubelniță lată", 1))
            database.productDao().insert(ProductEntity(2, "Pensula rotunda", 1))
            database.productDao().insert(ProductEntity(3, "Pâine albă", 1, "franzelă"))
        }
    }

    @After
    fun close() = database.close()

    private fun search(query: String): List<Long> =
        runBlocking { database.productDao().searchFtsRaw(query).map { it.id } }

    private fun spoken(phrase: String) = search(QueryVariants.toFtsQuery(QueryVariants.generate(phrase)))

    @Test
    fun aNameWrittenWithDiacriticsIsFoundWithoutThem() {
        assertEquals(listOf(1L), search("surubelnita"))
        assertEquals(listOf(1L), search("lata"))
        assertEquals(listOf(3L), search("franzela"))
    }

    @Test
    fun aQueryWithDiacriticsFindsANameWrittenWithoutThem() {
        assertEquals(listOf(2L), search("pensulă"))
        assertEquals(listOf(2L), search("ROTUNDĂ"))
    }

    @Test
    fun aSpokenPhraseFindsTheProduct() {
        assertEquals(listOf(1L), spoken("șurubelniță lată"))
        assertEquals(listOf(2L), spoken("pensulă rotundă"))
        assertEquals(listOf(3L), spoken("pâine albă"))
    }

    @Test
    fun everyRomanianLetterIsFoldedInBothCasesAndBothForms() {
        // Comma below (ș ț) and the older cedilla forms (ş ţ), which some keyboards still type.
        val letters = mapOf(
            "ă" to "a", "Ă" to "a", "â" to "a", "Â" to "a", "î" to "i", "Î" to "i",
            "ș" to "s", "Ș" to "s", "ț" to "t", "Ț" to "t",
            "ş" to "s", "Ş" to "s", "ţ" to "t", "Ţ" to "t",
        )
        letters.entries.forEachIndexed { index, (letter, plain) ->
            val id = 100L + index
            // Each name is stored both precomposed and as a letter plus a combining mark.
            listOf(Normalizer.Form.NFC, Normalizer.Form.NFD).forEach { form ->
                val name = Normalizer.normalize("q${letter}z$index", form)
                runBlocking { database.productDao().insert(ProductEntity(id, name, 1)) }
                listOf("q${plain}z$index", "Q${plain.uppercase()}Z$index", "q${letter}z$index")
                    .forEach { query ->
                        assertEquals("$letter $form '$query'", listOf(id), search("\"$query\""))
                    }
            }
        }
    }

    @Test
    fun sizesAndDecimalsAreStillFound() {
        val names = listOf(
            "Anvelopa 26x175", "Surub 3,5x35", "Vopsea 0.5L", "Cablu 3x1,5", "Cot 90° PVC",
            "Banda dublu-adeziva", "Teava 1/2", "Holsurub 4x40",
        )
        names.forEachIndexed { index, name ->
            runBlocking { database.productDao().insert(ProductEntity(200L + index, name, 1)) }
        }
        names.forEachIndexed { index, name ->
            assertTrue(name, 200L + index in spoken(name))
        }
        assertTrue(201L in spoken("surub 3,5 35"))
        assertTrue(202L in spoken("vopsea 0.5"))
        assertTrue(205L in spoken("dublu-adeziva"))
    }

    /**
     * Runs the same names and queries through the old "simple" tokenizer and the new one:
     * whatever was found before is still found, and no query that worked now fails.
     */
    @Test
    fun nothingFoundByTheOldTokenizerIsLost() {
        val names = listOf(
            "Anvelopa 26x175", "Anvelopa 26*1.75", "Anvelopa 26×1,75", "Surub 3,5x35",
            "Vopsea 0.5L", "Vopsea 0,5 l", "Cablu 3x1,5", "Cot 90° PVC", "Banda dublu-adeziva",
            "Teava 1/2\"", "Burghiu Ø12", "Tub\u00a0PVC", "Cheie 10–12", "Dibluri (8 mm)",
            "Filtru ulei/aer", "Sac 25kg+1", "Ciment M400", "Adeziv x2", "Cui ½ țol",
            "Șurub autoforant", "ȘURUB metric", "Pâine albă", "Pensula rotunda", "O'Neill",
            "Set_chei 1:2", "Lac ^ lemn",
        )
        val extra = listOf(
            "26x175", "26 pe 1.75", "26*175", "3,5", "3.5 x 35", "0.5L", "0,5", "3x1,5", "90°",
            "°", "–", "×", "½", "\"", "*", "-", "+", "( )", ":", "^", "'", "or", "and not near",
            "dublu-adeziva", "10–12", "(8 mm)", "ulei/aer", "25kg+1", "1:2", "-pvc", "cui*",
        )
        val queries = (names + extra).distinct()
        val old = results("simple", names, queries)
        val new = results("unicode61", names, queries)

        queries.forEach { query ->
            val before = old.getValue(query) ?: return@forEach
            val after = new.getValue(query)
            assertTrue("'$query' now fails", after != null)
            assertTrue("'$query' lost ${before - after!!}", after.containsAll(before))
        }
    }

    /** The names each spoken query matches, or null when SQLite rejects the query. */
    private fun results(
        tokenizer: String,
        names: List<String>,
        queries: List<String>,
    ): Map<String, Set<String>?> {
        val db = SQLiteDatabase.create(null)
        try {
            db.execSQL("CREATE VIRTUAL TABLE t USING FTS4(name, tokenize=$tokenizer)")
            names.forEach { db.execSQL("INSERT INTO t(name) VALUES (?)", arrayOf(it)) }
            return queries.associateWith { query ->
                val match = QueryVariants.toFtsQuery(QueryVariants.generate(query))
                runCatching {
                    db.rawQuery("SELECT name FROM t WHERE t MATCH ?", arrayOf(match)).use { cursor ->
                        buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
                    }
                }.getOrNull()
            }
        } finally {
            db.close()
        }
    }
}
