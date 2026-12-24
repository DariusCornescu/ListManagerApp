package com.darius.listmanager.ui.viewmodel

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.model.OperationData
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.SessionRepository
import com.darius.listmanager.data.repository.SessionTransaction
import com.darius.listmanager.data.usecase.AddProductUseCase
import com.darius.listmanager.network.ListManagerApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import java.io.IOException
import java.lang.reflect.Proxy

/** The typed add on a real Room catalog with no connection. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProductPickerTest {
    private lateinit var database: AppDatabase
    private lateinit var pending: PendingOperationRepository
    private lateinit var repository: SessionRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sessionId: Long? = 10L

    private val offlineApi = Proxy.newProxyInstance(
        ListManagerApi::class.java.classLoader, arrayOf(ListManagerApi::class.java)
    ) { _, _, _ -> throw IOException("No connection") } as ListManagerApi

    @Before fun setup() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database.distributorDao().insert(DistributorEntity(1, "Brutăria Ștefan"))
        database.distributorDao().insert(DistributorEntity(2, "Lactate SRL"))
        database.productDao().insert(ProductEntity(7, "Pâine albă", 1, "franzelă"))
        database.productDao().insert(ProductEntity(8, "Țuică", 1))
        database.productDao().insert(ProductEntity(9, "Lapte 1 L", 2, null))
        database.sessionDao().insert(SessionEntity(id = 10))
        pending = PendingOperationRepository(database.pendingOperationDao())
        repository = SessionRepository(
            database.sessionDao(), database.sessionItemDao(), offlineApi, pending, SessionTransaction.room(database),
        )
    }

    @After fun close() {
        scope.cancel()
        database.close()
    }

    private fun picker() = ProductPicker(
        scope = scope,
        products = database.productDao().getAllFlow(),
        distributors = database.distributorDao().getAllFlow(),
        sessionId = { sessionId },
        addToList = AddProductUseCase(repository)::execute,
    )

    private suspend fun ProductPicker.await(condition: (PickerSearchState) -> Boolean): PickerSearchState =
        withTimeout(5_000) { search.first(condition) }

    /** Waits for exactly these names, so an earlier query's answer can't pass for this one. */
    private suspend fun ProductPicker.assertFinds(query: String, vararg names: String): List<PickerProduct> {
        setQuery(query)
        return await { state -> state.products.map { it.name } == names.toList() }.products
    }

    /** Adds and waits for the confirmation, which arrives after the write. */
    private suspend fun ProductPicker.addAndWait(productId: Long, quantity: Int): PickerFeedback {
        val before = feedback.value?.id
        add(PickerProduct(productId, "Pâine albă", "Brutăria Ștefan"), quantity)
        return withTimeout(5_000) { feedback.first { it != null && it.id != before }!! }
    }

    private suspend fun queued(): List<OperationData> = pending.getUnfinished()
        .sortedBy { it.id }
        .map { Json.decodeFromString<OperationData>(it.operationData) }

    @Test fun search_ignoresCaseAndRomanianDiacritics() = runBlocking {
        val picker = picker()

        picker.assertFinds("PAINE ALBA", "Pâine albă")
        picker.assertFinds("tuica", "Țuică")
        picker.assertFinds("  pâine  ", "Pâine albă")
        Unit
    }

    @Test fun search_matchesAliasesAndDistributors() = runBlocking {
        val picker = picker()

        picker.assertFinds("franzela", "Pâine albă")
        picker.assertFinds("stefan", "Pâine albă", "Țuică")
        assertEquals("Lactate SRL", picker.assertFinds("lapte", "Lapte 1 L").single().distributorName)
    }

    @Test fun emptyQuery_andNoResults_areToldApart() = runBlocking {
        val picker = picker()

        assertEquals(emptyList<PickerProduct>(), picker.await { it.status == PickerStatus.EmptyQuery }.products)
        picker.setQuery("ciocolată")
        picker.await { it.status == PickerStatus.NoResults }
        picker.setQuery("   ")
        picker.await { it.status == PickerStatus.EmptyQuery }
        Unit
    }

    @Test fun emptyCatalog_isReported_andFillsInWhenProductsArrive() = runBlocking {
        database.productDao().deleteAll()
        val picker = picker()
        picker.setQuery("lapte")
        val states = async { picker.search.takeWhile { it.status != PickerStatus.Results }.toList() }
        picker.await { it.status == PickerStatus.EmptyCatalog }

        database.productDao().insert(ProductEntity(9, "Lapte 1 L", 2))

        picker.await { it.status == PickerStatus.Results }
        assertTrue(withTimeout(5_000) { states.await() }.any { it.status == PickerStatus.EmptyCatalog })
    }

    @Test fun typing_searchesOnlyOnceItPauses() = runBlocking {
        val picker = ProductPicker(
            scope, flowOf(database.productDao().getAll()), flowOf(database.distributorDao().getAll()),
            { sessionId }, { _, _, _ -> },
        )
        picker.await { it.status == PickerStatus.EmptyQuery }
        val seen = async {
            picker.search.takeWhile { it.products.map(PickerProduct::id) != listOf(9L) }.toList()
        }

        // "l" alone would match all three products.
        picker.setQuery("l")
        delay(20)
        picker.setQuery("la")
        delay(20)
        picker.setQuery("lapte")

        val before = withTimeout(5_000) { seen.await() }
        assertTrue(before.all { it.status == PickerStatus.EmptyQuery })
    }

    @Test fun adding_offline_increasesTheQuantity_andQueuesEveryAdd() = runBlocking {
        val picker = picker()

        val first = picker.addAndWait(7, 2)
        val second = picker.addAndWait(7, 3)

        assertEquals("Adăugat: Pâine albă × 2", first.text)
        assertEquals("Adăugat: Pâine albă × 3", second.text)
        assertEquals(5, database.sessionItemDao().getItem(10, 7)!!.quantity)
        val adds = queued().map { it as OperationData.AddSessionItem }
        assertEquals(listOf(10L to 2, 10L to 3), adds.map { it.sessionId to it.quantity })
    }

    @Test fun adding_toAnOfflineTeamList_waitsBehindItsCreation() = runBlocking {
        val team = repository.getOrCreateActiveSession(teamId = 5)
        sessionId = team.id

        picker().addAndWait(7, 1)

        assertEquals(1, database.sessionItemDao().getItem(team.id, 7)!!.quantity)
        assertEquals(
            listOf("CreateSession", "AddSessionItem"),
            queued().map { it::class.simpleName },
        )
    }

    @Test fun adding_withNoActiveList_saysSo_andWritesNothing() = runBlocking {
        sessionId = null

        val feedback = picker().addAndWait(7, 1)

        assertTrue(feedback.isError)
        assertEquals("Nu am putut adăuga produsul. Încearcă din nou.", feedback.text)
        assertTrue(queued().isEmpty())
    }
}
