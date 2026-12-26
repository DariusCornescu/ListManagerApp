package com.darius.listmanager.ui.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.darius.listmanager.data.learning.MatchCounter
import com.darius.listmanager.data.learning.MatchLearningStore
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.NeedsReviewEntity
import com.darius.listmanager.data.repository.*
import com.darius.listmanager.data.usecase.AddProductUseCase
import com.darius.listmanager.data.usecase.ResolveResult
import com.darius.listmanager.data.usecase.ResolveSpokenProductUseCase
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.util.AliasPhrase
import com.darius.listmanager.util.RankedProduct
import com.darius.listmanager.util.SpokenQuantity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ReviewItem(
    val id: Long,
    val spokenText: String,
    val candidates: List<RankedProduct>
)

data class NeedsReviewUiState(
    val items: List<ReviewItem> = emptyList(),
    val isLoading: Boolean = true,
    val message: String? = null
)

class NeedsReviewViewModel(application: Application) : AndroidViewModel(application) {
    private val database = AppDatabase.getInstance(application)
    private val pendingOperationRepo = PendingOperationRepository(database.pendingOperationDao())
    private val productRepository = ProductRepository(
        database.productDao(), pendingOperationRepo, application.applicationContext, RetrofitClient.api
    )
    private val sessionRepository = SessionRepository(
        database.sessionDao(), database.sessionItemDao(), pendingOps = pendingOperationRepo,
        transaction = com.darius.listmanager.data.repository.SessionTransaction.room(database),
    )
    private val unknownRepository = UnknownRepository(database.unknownDao())
    private val needsReviewRepository = NeedsReviewRepository(database.needsReviewDao())
    private val resolveSpokenProductUseCase = ResolveSpokenProductUseCase(productRepository)
    private val addProductUseCase = AddProductUseCase(sessionRepository)
    private val matchLearning = MatchLearningStore.create(application)
    // A second tap can arrive before the row leaves the screen; each phrase counts once.
    private val countedReviews = mutableSetOf<Long>()

    private val _uiState = MutableStateFlow(NeedsReviewUiState())
    val uiState: StateFlow<NeedsReviewUiState> = _uiState.asStateFlow()

    init { load() }

    private fun load() {
        viewModelScope.launch {
            // Ranking takes seconds on a phone, so a row is ranked once: picking or
            // dismissing one must not rank all the others again.
            val ranked = HashMap<NeedsReviewEntity, List<RankedProduct>>()
            needsReviewRepository.getAllFlow().collect { rows ->
                ranked.keys.retainAll(rows.toSet())
                val items = rows.map { row ->
                    val candidates = ranked.getOrPut(row) { rank(row.spokenText) }
                    ReviewItem(id = row.id, spokenText = row.spokenText, candidates = candidates)
                }
                _uiState.value = _uiState.value.copy(items = items, isLoading = false)
            }
        }
    }

    private suspend fun rank(spokenText: String): List<RankedProduct> =
        when (val result = resolveSpokenProductUseCase.execute(spokenText)) {
            is ResolveResult.Suggestions -> result.products
            is ResolveResult.AutoAdd -> listOf(RankedProduct(result.product, result.score))
            is ResolveResult.Unknown -> emptyList()
        }

    fun addCandidate(reviewId: Long, spokenText: String, productId: Long, productName: String) {
        // Read now: the order on screen is the one the person chose from.
        val candidates = _uiState.value.items.firstOrNull { it.id == reviewId }?.candidates.orEmpty()
        val position = candidates.indexOfFirst { it.product.id == productId }
        val alias = candidates.getOrNull(position)?.let { AliasPhrase.of(spokenText, it.product) }
        viewModelScope.launchEdit {
            try {
                val workspaceManager = com.darius.listmanager.data.workspace.WorkspaceManager.getInstance(getApplication())
                val session = sessionRepository.getOrCreateActiveSession(
                    workspaceManager.currentWorkspace.value.teamIdOrNull
                )
                addProductUseCase.execute(
                    session.id,
                    productId,
                    SpokenQuantity.from(spokenText)
                )
                needsReviewRepository.deleteById(reviewId)
                if (position >= 0) countOnce(reviewId, MatchCounter.selected(position))
                alias?.let { matchLearning.suggestAlias(productId, it) }
                _uiState.value = _uiState.value.copy(message = "Adăugat: $productName")
            } catch (e: Exception) {
                Log.e("NeedsReviewVM", "addCandidate failed", e)
                _uiState.value = _uiState.value.copy(message = "Nu am putut adăuga produsul. Încearcă din nou.")
            }
        }
    }

    fun sendToUnknown(reviewId: Long, spokenText: String) {
        viewModelScope.launch {
            unknownRepository.insert(spokenText)
            needsReviewRepository.deleteById(reviewId)
            countOnce(reviewId, MatchCounter.UNKNOWN)
            _uiState.value = _uiState.value.copy(message = "Mutat la necunoscute: „$spokenText”")
        }
    }

    fun dismiss(reviewId: Long) {
        viewModelScope.launch {
            needsReviewRepository.deleteById(reviewId)
            countOnce(reviewId, MatchCounter.REVIEW_DISMISSED)
        }
    }

    private fun countOnce(reviewId: Long, counter: MatchCounter) {
        if (countedReviews.add(reviewId)) matchLearning.count(counter)
    }

    fun clearMessage() {
        _uiState.value = _uiState.value.copy(message = null)
    }
}
