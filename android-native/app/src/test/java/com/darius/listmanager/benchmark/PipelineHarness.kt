package com.darius.listmanager.benchmark

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.ProductRepository
import com.darius.listmanager.data.usecase.AddInventoryLinesUseCase
import com.darius.listmanager.data.usecase.ResolveResult
import com.darius.listmanager.data.usecase.ResolveSpokenProductUseCase
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.util.PreparedCatalogCache
import com.darius.listmanager.util.SpokenQuantity
import kotlinx.coroutines.runBlocking
import org.robolectric.RuntimeEnvironment
import java.lang.reflect.Proxy

/** What the app did with one product said in an utterance. */
internal sealed interface Heard {
    /** Put on the list, or linked to the inventory row, without asking. */
    data class Added(val productId: Long, val quantity: Double) : Heard

    /** Shown to the person, best first. */
    data class Asked(val productIds: List<Long>) : Heard

    /** Filed as unknown, or stored in the inventory as the spoken words. */
    data object Unknown : Heard
}

/** The real dictation pipeline over an in-memory database: search, segmentation and decision. */
internal class PipelineHarness(products: List<ProductEntity>) : AutoCloseable {
    private val database = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(),
        AppDatabase::class.java,
    ).allowMainThreadQueries().build()
    private val list: ResolveSpokenProductUseCase
    private val inventory: AddInventoryLinesUseCase

    init {
        PreparedCatalogCache.clear()
        runBlocking {
            products.map { it.distributorId }.distinct()
                .forEach { database.distributorDao().insert(DistributorEntity(it, "Furnizor $it")) }
            database.productDao().insertAll(products)
        }
        val api = Proxy.newProxyInstance(
            ListManagerApi::class.java.classLoader,
            arrayOf(ListManagerApi::class.java),
        ) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ListManagerApi
        val repository = ProductRepository(
            dao = database.productDao(),
            pendingOperationRepository = PendingOperationRepository(database.pendingOperationDao()),
            context = RuntimeEnvironment.getApplication(),
            api = api,
            database = database,
            isOnline = { false },
        )
        list = ResolveSpokenProductUseCase(repository)
        inventory = AddInventoryLinesUseCase(repository)
    }

    /** Dictation on the shopping list, with the quantities the home screen would store. */
    fun list(utterance: String): List<Heard> = runBlocking {
        list.resolveMultiple(utterance).map { (segment, result) ->
            when (result) {
                is ResolveResult.AutoAdd ->
                    Heard.Added(result.product.id, SpokenQuantity.from(segment).toDouble())
                is ResolveResult.Suggestions -> Heard.Asked(result.products.map { it.product.id })
                is ResolveResult.Unknown -> Heard.Unknown
            }
        }
    }

    /** The count the home screen would read for each part of [utterance]. */
    fun quantities(utterance: String): List<Int> = runBlocking {
        list.resolveMultiple(utterance).map { (segment, _) -> SpokenQuantity.from(segment) }
    }

    /** Dictation of one inventory line. */
    fun inventory(line: String): List<Heard> = runBlocking {
        inventory(listOf(line)) {}.map { row ->
            row?.productId?.let { Heard.Added(it, row.quantity ?: 1.0) } ?: Heard.Unknown
        }
    }

    override fun close() {
        database.close()
        PreparedCatalogCache.clear()
    }
}
