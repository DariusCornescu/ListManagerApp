package com.darius.listmanager.data.usecase

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.ProductRepository
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.util.PreparedCatalogCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

/**
 * Inventory dictation ranked the whole catalog on the main thread. Matching now runs on its
 * own dispatcher, and rows must still be stored in the order the lines were said.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AddInventoryLinesUseCaseTest {
    private lateinit var database: AppDatabase
    private lateinit var repository: ProductRepository

    /** Holds work back until the test lets it run. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Runnable>()
        @Volatile private var open = false
        val heldCount: Int get() = held.size

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (open) Dispatchers.Default.dispatch(context, block) else held.add(block)
        }

        fun release() {
            open = true
            generateSequence { held.poll() }.forEach { it.run() }
        }
    }

    @Before
    fun setup() {
        PreparedCatalogCache.clear()
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        runBlocking {
            database.distributorDao().insert(DistributorEntity(1, "Furnizor"))
            database.productDao().insert(ProductEntity(1, "Lapte Zuzu 1L", 1, "lapte zuzu"))
            database.productDao().insert(ProductEntity(2, "Cuie de 5", 1, "cuie de 5"))
        }
        val api = Proxy.newProxyInstance(
            ListManagerApi::class.java.classLoader,
            arrayOf(ListManagerApi::class.java),
        ) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ListManagerApi
        repository = ProductRepository(
            dao = database.productDao(),
            pendingOperationRepository = PendingOperationRepository(database.pendingOperationDao()),
            context = RuntimeEnvironment.getApplication(),
            api = api,
            database = database,
            isOnline = { false },
        )
    }

    @After
    fun close() {
        database.close()
        PreparedCatalogCache.clear()
    }

    @Test
    fun matchingLeavesTheCallersThreadBeforeScoring() = runBlocking {
        val dispatcher = HeldDispatcher()
        val useCase = AddInventoryLinesUseCase(repository, dispatcher)

        val pending = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
            useCase(listOf("lapte zuzu 2")) {}
        }

        assertEquals(1, dispatcher.heldCount)
        assertFalse(pending.isCompleted)

        dispatcher.release()
        assertEquals(1L, pending.await().single()?.productId)
    }

    @Test
    fun aLaterBatchCannotOvertakeAnEarlierOne() = runBlocking {
        val useCase = AddInventoryLinesUseCase(repository)
        val stored = mutableListOf<String>()
        val insert: suspend (InventoryLine) -> Unit = { line ->
            // The first row is slow to store.
            if (line.productId == 1L) delay(300)
            stored.add(line.name)
        }

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            useCase(listOf("lapte zuzu 2", "sarma 3"), insert)
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) { useCase(listOf("cuie de 5"), insert) }
        first.await()
        second.await()

        assertEquals(listOf("Lapte Zuzu 1L", "sarma", "Cuie de 5"), stored)
    }

    @Test
    fun keepsTheSpokenWordsWhenTheShoppingListWouldAsk() = runBlocking {
        listOf(
            ProductEntity(3, "Surub 4x40", 1, null),
            ProductEntity(4, "Vopsea alba SET A", 1, "vopsea alba a"),
            ProductEntity(5, "Vopsea alba SET B", 1, "vopsea alba b"),
        ).forEach { database.productDao().insert(it) }
        val useCase = AddInventoryLinesUseCase(repository)

        val lines = useCase(listOf("surub 4x400 20", "vopsea alba 3", "surub 4x40 20")) {}

        assertEquals(InventoryLine("surub 4x400", null, 20.0, null), lines[0])
        assertEquals(InventoryLine("vopsea alba", null, 3.0, null), lines[1])
        assertEquals(InventoryLine("Surub 4x40", 3L, 20.0, null), lines[2])
    }

    @Test
    fun adoptsTheCatalogNameOnlyForAConfidentMatch() = runBlocking {
        val useCase = AddInventoryLinesUseCase(repository)
        val stored = mutableListOf<InventoryLine>()

        val lines = useCase(listOf("lapte zuzu 5 4 lei 50", "cuie de 5", "qqq 2", "   ")) { stored.add(it) }

        assertEquals(InventoryLine("Lapte Zuzu 1L", 1L, 5.0, 450L), lines[0])
        // The number belongs to the catalog name, so it is not read as a quantity.
        assertEquals(InventoryLine("Cuie de 5", 2L, null, null), lines[1])
        assertEquals(InventoryLine("qqq", null, 2.0, null), lines[2])
        assertNull(lines[3])
        assertEquals(lines.filterNotNull(), stored)
    }
}
