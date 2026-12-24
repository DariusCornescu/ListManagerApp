package com.darius.listmanager.data.usecase

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.ProductRepository
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.util.PreparedCatalogCache
import com.darius.listmanager.util.ProductRanker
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
import java.lang.reflect.Proxy

/**
 * A phrase the catalog search misses is ranked against the products the word index gives
 * for it, and against the whole catalog only when those are not good enough.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ResolveSpokenProductWordIndexTest {
    private lateinit var database: AppDatabase
    private lateinit var useCase: ResolveSpokenProductUseCase

    // The catalog search does not strip diacritics, so it misses these names when spoken.
    private val products = listOf(
        ProductEntity(1, "Șurubelniță PH1", 1),
        ProductEntity(2, "Șurubelniță PH2", 1),
        ProductEntity(3, "Trafalet microfibră profesional", 1, "trafalet microfibra profesional"),
        ProductEntity(4, "Perie inox", 1),
        ProductEntity(5, "Ciocan dulgher", 1),
        ProductEntity(6, "Vopsea neagră", 1),
    )

    @Before
    fun setup() {
        PreparedCatalogCache.clear()
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        runBlocking {
            database.distributorDao().insert(DistributorEntity(1, "Furnizor"))
            products.forEach { database.productDao().insert(it) }
        }
        val api = Proxy.newProxyInstance(
            ListManagerApi::class.java.classLoader,
            arrayOf(ListManagerApi::class.java),
        ) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ListManagerApi
        useCase = ResolveSpokenProductUseCase(
            ProductRepository(
                dao = database.productDao(),
                pendingOperationRepository = PendingOperationRepository(database.pendingOperationDao()),
                context = RuntimeEnvironment.getApplication(),
                api = api,
                database = database,
                isOnline = { false },
            ),
        )
    }

    @After
    fun close() {
        database.close()
        PreparedCatalogCache.clear()
    }

    private fun assertSearchMisses(phrase: String) = runBlocking {
        val query = com.darius.listmanager.util.QueryVariants.toFtsQuery(
            com.darius.listmanager.util.QueryVariants.generate(phrase),
        )
        assertEquals(emptyList<ProductEntity>(), database.productDao().searchFtsRaw(query))
    }

    @Test
    fun aGoodWordIndexMatchIsNotRankedAgainstTheWholeCatalog() = runBlocking {
        assertSearchMisses("surubelnita")

        val result = useCase.execute("surubelnita") as ResolveResult.Suggestions

        assertEquals(setOf(1L, 2L), result.products.map { it.product.id }.toSet())
    }

    @Test
    fun aWeakWordIndexMatchStillScansTheWholeCatalog() = runBlocking {
        // Every word of the roller lost its first letter, so the index does not give it. It
        // gives only the brush, through the first letters of "inoc".
        val phrase = "rafalet icrofibra rofesional inoc"
        assertSearchMisses(phrase)

        val result = useCase.execute(phrase)

        val expected = ProductRanker.rank(phrase, products).first()
        assertEquals(3L, expected.product.id)
        assertTrue("$result", result is ResolveResult.Suggestions)
        assertEquals(3L, (result as ResolveResult.Suggestions).products.first().product.id)
    }
}
