package com.darius.listmanager.data.usecase

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.util.QueryVariants
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * How the catalog search treats diacritics today. The table uses SQLite's default "simple"
 * tokenizer, which compares letters outside ASCII byte for byte. Changing that needs a
 * schema migration; until then these results record the limitation.
 */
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
        }
    }

    @After
    fun close() = database.close()

    private fun search(query: String): List<Long> =
        runBlocking { database.productDao().searchFtsRaw(query).map { it.id } }

    private fun spoken(phrase: String) = search(QueryVariants.toFtsQuery(QueryVariants.generate(phrase)))

    @Test
    fun aNameWrittenWithDiacriticsIsNotFoundWithoutThem() {
        assertEquals(emptyList<Long>(), search("surubelnita"))
        assertEquals(emptyList<Long>(), search("lata"))
    }

    @Test
    fun onlyAsciiLettersIgnoreCase() {
        assertEquals(listOf(1L), search("Șurubelniță"))
        assertEquals(emptyList<Long>(), search("șurubelniță"))
        assertEquals(listOf(2L), search("PENSULA"))
    }

    @Test
    fun aSpokenPhraseLosesItsDiacriticsBeforeTheSearch() {
        // So saying the name correctly does not find it either.
        assertEquals(emptyList<Long>(), spoken("șurubelniță lată"))
        // The other way round works: the name has none, the speech has some.
        assertEquals(listOf(2L), spoken("pensulă rotundă"))
    }
}
