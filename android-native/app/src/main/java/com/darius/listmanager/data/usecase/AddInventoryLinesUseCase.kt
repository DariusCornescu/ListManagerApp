package com.darius.listmanager.data.usecase

import android.util.Log
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.repository.ProductRepository
import com.darius.listmanager.util.AutoAddPolicy
import com.darius.listmanager.util.InventoryLineParser
import com.darius.listmanager.util.PreparedCatalogCache
import com.darius.listmanager.util.ProductRanker
import com.darius.listmanager.util.SpokenQuantity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One dictated inventory line, ready to be stored as a row. */
data class InventoryLine(
    val name: String,
    val productId: Long?,
    val quantity: Double?,
    val priceBani: Long?,
)

/**
 * Turns dictated inventory segments into rows.
 *
 * Parsing and ranking score the whole catalog, so they run on [computeDispatcher]. Batches
 * are handled one after another: a line cut from a partial result must be stored before the
 * lines that were said after it, even when those are quicker to match.
 */
class AddInventoryLinesUseCase(
    private val productRepository: ProductRepository,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val inSpokenOrder = Mutex()

    /**
     * Hands every understood segment to [insert], in order, on the caller's dispatcher.
     * Returns one entry per segment, null where no product name was understood.
     */
    suspend operator fun invoke(
        segments: List<String>,
        insert: suspend (InventoryLine) -> Unit,
    ): List<InventoryLine?> = inSpokenOrder.withLock {
        segments.map { segment -> resolve(segment)?.also { insert(it) } }
    }

    /**
     * Parse one raw line segment (catalog-aware split: "cuie de 5" keeps its number when
     * the catalog recognizes the longer name) and adopt the catalog name and id only when the
     * shopping list would add the product without asking; otherwise the spoken text is kept.
     */
    private suspend fun resolve(segment: String): InventoryLine? = withContext(computeDispatcher) {
        val catalog = PreparedCatalogCache.get(localProducts())
        val parsed = InventoryLineParser.parse(segment) { candidate ->
            ProductRanker.bestScore(candidate, catalog)
        }
        if (parsed == null || parsed.nameText.isBlank()) return@withContext null

        val said = listOf(SpokenQuantity.productText(parsed.nameText))
        val ranked = ProductRanker.rankCandidates(said, catalog)
        val product = AutoAddPolicy.sureMatch(ranked, said, catalog)?.product
        InventoryLine(
            name = product?.name ?: parsed.nameText,
            productId = product?.id,
            quantity = parsed.quantity,
            priceBani = parsed.priceBani,
        )
    }

    private suspend fun localProducts(): List<ProductEntity> = try {
        productRepository.getAllLocal()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "getAllLocal failed: ${e.message}", e)
        emptyList()
    }

    private companion object {
        const val TAG = "AddInventoryLines"
    }
}
