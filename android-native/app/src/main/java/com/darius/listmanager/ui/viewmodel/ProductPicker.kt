package com.darius.listmanager.ui.viewmodel

import android.util.Log
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal const val PICKER_DEBOUNCE_MILLIS = 200L
internal const val PICKER_MAX_QUANTITY = 999

data class PickerProduct(val id: Long, val name: String, val distributorName: String)

enum class PickerStatus { Loading, EmptyCatalog, EmptyQuery, NoResults, Results }

data class PickerSearchState(
    val status: PickerStatus = PickerStatus.Loading,
    val products: List<PickerProduct> = emptyList(),
)

/** [id] tells two identical additions apart, so each one is announced and timed on its own. */
data class PickerFeedback(val id: Int, val text: String, val isError: Boolean = false)

private class CatalogIndex(
    val groups: List<DistributorWithProducts>,
    val productKeys: Map<Long, String>,
)

/**
 * State behind the typed "Adaugă produs" sheet. It searches the local catalog with the same
 * matching as the catalog screen, so it works offline, and adds through [addToList].
 */
@OptIn(FlowPreview::class)
class ProductPicker(
    private val scope: CoroutineScope,
    products: Flow<List<ProductEntity>>,
    distributors: Flow<List<DistributorEntity>>,
    private val sessionId: () -> Long?,
    private val addToList: suspend (sessionId: Long, productId: Long, quantity: Int) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val query = MutableStateFlow("")

    private val index = combine(products, distributors) { allProducts, allDistributors ->
        val byDistributor = allProducts.groupBy { it.distributorId }
        CatalogIndex(
            groups = allDistributors
                .sortedBy { it.distributorName.lowercase() }
                .map { distributor ->
                    DistributorWithProducts(
                        distributor,
                        byDistributor[distributor.id].orEmpty().sortedBy { it.name.lowercase() },
                    )
                },
            productKeys = allProducts.associate { it.id to productSearchKey(it) },
        )
    }

    val search: StateFlow<PickerSearchState> =
        combine(
            index,
            // Clearing the field answers at once; only typing waits.
            query.debounce { if (it.isBlank()) 0L else PICKER_DEBOUNCE_MILLIS },
        ) { catalog, text -> searchCatalog(catalog, text) }
            .flowOn(dispatcher)
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), PickerSearchState())

    private val _feedback = MutableStateFlow<PickerFeedback?>(null)
    val feedback: StateFlow<PickerFeedback?> = _feedback.asStateFlow()
    private var feedbackCount = 0

    fun setQuery(text: String) {
        query.value = text
    }

    /** Adds to the current list. A product already there gets a higher quantity. */
    fun add(product: PickerProduct, quantity: Int) {
        scope.launchEdit {
            try {
                val id = checkNotNull(sessionId()) { "No active list" }
                addToList(id, product.id, quantity)
                show("Adăugat: ${product.name} × $quantity")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ProductPicker", "Error adding a product", e)
                show("Nu am putut adăuga produsul. Încearcă din nou.", isError = true)
            }
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    private fun show(text: String, isError: Boolean = false) {
        _feedback.value = PickerFeedback(++feedbackCount, text, isError)
    }

    private fun searchCatalog(catalog: CatalogIndex, text: String): PickerSearchState {
        if (catalog.groups.all { it.products.isEmpty() }) return PickerSearchState(PickerStatus.EmptyCatalog)
        if (text.isBlank()) return PickerSearchState(PickerStatus.EmptyQuery)
        val words = searchWords(text)
        val found = filterCatalog(catalog.groups, text, catalog.productKeys)
            .flatMap { group ->
                group.products.map { product ->
                    searchRank(product, words) to
                        PickerProduct(product.id, product.name, group.distributor.distributorName)
                }
            }
            // Best first across distributors; equal ones keep the catalog's order.
            .sortedBy { (rank, _) -> rank }
            .map { (_, product) -> product }
        val status = if (found.isEmpty()) PickerStatus.NoResults else PickerStatus.Results
        return PickerSearchState(status, found)
    }
}
