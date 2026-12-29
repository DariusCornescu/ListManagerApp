package com.darius.listmanager.ui.viewmodel

import android.app.Application
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.darius.listmanager.data.learning.MatchCounter
import com.darius.listmanager.data.learning.MatchLearningStore
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.settings.AppSettings
import com.darius.listmanager.data.repository.*
import com.darius.listmanager.data.speech.AndroidSpeechProvider
import com.darius.listmanager.data.speech.SpeechState
import com.darius.listmanager.data.usecase.AddProductUseCase
import com.darius.listmanager.data.usecase.ResolveResult
import com.darius.listmanager.data.usecase.ResolveSpokenProductUseCase
import com.darius.listmanager.data.usecase.UndoAddUseCase
import com.darius.listmanager.data.workspace.WorkspaceManager
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.util.AliasPhrase
import com.darius.listmanager.util.RankedProduct
import com.darius.listmanager.util.SensitiveLog
import com.darius.listmanager.util.SpokenQuantity
import com.darius.listmanager.util.SpokenWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The most recent add from Home. [token] tells two adds of the same product apart. */
data class LastAdded(
    val token: Long,
    val sessionId: Long,
    val productId: Long,
    val name: String,
    val quantity: Int,
    /** True when voice added it without asking, not picked from suggestions. */
    val automatic: Boolean = false,
) {
    companion object { const val UNDO_WINDOW_MILLIS = 6_000L }
}

/** A phrase that matched several products. It's already saved in "De rezolvat" as [reviewId]. */
data class SuggestionPrompt(
    val reviewId: Long,
    val spokenText: String,
    val sessionId: Long,
    val quantity: Int,
    val candidates: List<RankedProduct>,
)

data class HomeUiState(
    val speechState: SpeechState = SpeechState.Idle,
    val suggestionPrompt: SuggestionPrompt? = null,
    val message: String? = null,
    val isProcessing: Boolean = false,
    val unknownProductCount: Int = 0,
    val reviewCount: Int = 0,
    val sessionAddedCount: Int = 0,
    val sessionItemCount: Int = 0,
    val lastAdded: LastAdded? = null,
    val canUndoLastAdded: Boolean = false,
    /** Off: listening stops after one phrase. On: it goes on until Stop. */
    val continuousDictation: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(application: Application) : AndroidViewModel(application) {
    private val speechRepository: SpeechRepository = AndroidSpeechProvider(application)
    private val database = AppDatabase.getInstance(application)
    private val pendingOperationRepository = PendingOperationRepository(database.pendingOperationDao())
    private val productRepository = ProductRepository( database.productDao(), pendingOperationRepository, application.applicationContext, RetrofitClient.api )
    private val sessionRepository = SessionRepository(
        database.sessionDao(), database.sessionItemDao(), pendingOps = pendingOperationRepository,
        transaction = com.darius.listmanager.data.repository.SessionTransaction.room(database),
    )
    private val unknownRepository = UnknownRepository(database.unknownDao())
    private val needsReviewRepository = NeedsReviewRepository(database.needsReviewDao())
    private val resolveSpokenProductUseCase = ResolveSpokenProductUseCase(productRepository)
    private val addProductUseCase = AddProductUseCase(sessionRepository)
    private val undoAddUseCase = UndoAddUseCase(sessionRepository)
    private val workspaceManager = WorkspaceManager.getInstance(application)
    private val settings = AppSettings.getInstance(application)
    private val matchLearning = MatchLearningStore.create(application)

    private val _uiState = MutableStateFlow(HomeUiState(continuousDictation = settings.continuousDictation.value))
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var nextAddToken = 0L
    private var undoWindow: Job? = null

    init {
        // Collect how many products the current list holds, for the badge on "Lista"
        viewModelScope.launch {
            workspaceManager.currentWorkspace
                .flatMapLatest { sessionRepository.getActiveSessionFlow(it.teamIdOrNull) }
                .flatMapLatest { session ->
                    if (session == null) flowOf(emptyList()) else sessionRepository.getSessionItemsFlow(session.id)
                }
                .collect { items ->
                    _uiState.value = _uiState.value.copy(sessionItemCount = items.size)
                }
        }

        // Collect speech state
        viewModelScope.launch {
            speechRepository.speechState.collect { state ->
                _uiState.value = _uiState.value.copy(speechState = state)

                // Process final speech result
                if (state is SpeechState.Final) {
                    if (!_uiState.value.continuousDictation) {
                        // One phrase per tap: stop before the provider's restart runs, as
                        // Inventory does. Continuous mode lets the loop go on by itself.
                        speechRepository.stopListening()
                    }
                    processSpokenText(state.text, state.alternatives)
                }
            }
        }

        viewModelScope.launch {
            settings.continuousDictation.collect { continuous ->
                speechRepository.stopsAfterSilence = !continuous
                _uiState.value = _uiState.value.copy(continuousDictation = continuous)
            }
        }

        // Collect unknown products count
        viewModelScope.launch {
            unknownRepository.getAllFlow().collect { unknownProducts ->
                Log.d(TAG, "Unknown products count updated: ${unknownProducts.size}")
                _uiState.value = _uiState.value.copy(
                    unknownProductCount = unknownProducts.size
                )
            }
        }

        // Collect needs-review count
        viewModelScope.launch {
            needsReviewRepository.getAllFlow().collect { items ->
                _uiState.value = _uiState.value.copy(reviewCount = items.size)
            }
        }

        expectCatalogWords()

        // Prepare the catalog for matching now, so the first dictated phrase does not wait for it.
        viewModelScope.launch {
            try {
                resolveSpokenProductUseCase.warmUp()
            } catch (e: Exception) {
                Log.w(TAG, "Catalog warm-up failed; the first phrase will prepare it", e)
            }
        }
    }

    // ==================== Speech Recognition ====================

    /** The catalog's words for the recognizer. The first phrase does not wait for them. */
    private fun expectCatalogWords() {
        viewModelScope.launch {
            try {
                val products = productRepository.getAllLocal()
                speechRepository.expectedWords = withContext(Dispatchers.Default) { SpokenWords.from(products) }
            } catch (e: Exception) {
                Log.w(TAG, "Could not read the catalog's words", e)
            }
        }
    }

    fun startListening() {
        expectCatalogWords()
        speechRepository.startListening()
        _uiState.value = _uiState.value.copy(
            message = null,
            sessionAddedCount = 0
        )
    }

    /** The Stop button: what was said until now is still added. */
    fun finishListening() { speechRepository.finishListening() }

    /** The screen went away: the phrase being said is dropped. */
    fun stopListening() { speechRepository.stopListening() }

    /** Turned off while listening, it stops after the phrase being said. */
    fun setContinuousDictation(enabled: Boolean) = settings.setContinuousDictation(enabled)

    @VisibleForTesting
    internal fun processSpokenText(spokenText: String, alternatives: List<String> = emptyList()) {
        // Read now: matching takes seconds, and the workspace may be switched meanwhile.
        val teamId = workspaceManager.currentWorkspace.value.teamIdOrNull
        viewModelScope.launchEdit {
            _uiState.value = _uiState.value.copy(isProcessing = true)

            try {
                SensitiveLog.d(TAG, "Processing spoken result (+${alternatives.size} alternatives)") {
                    "Processing spoken text: '$spokenText' (+${alternatives.size} alternatives)"
                }

                // Segment the utterance so several products said in one breath
                // ("lalele pâine albă ouă") are each matched and added. Recognizer
                // N-best alternatives sharpen matching on single-product utterances.
                val results = resolveSpokenProductUseCase.resolveMultiple(spokenText, alternatives)

                val session = sessionRepository.getOrCreateActiveSession(teamId)

                var added = 0
                var review = 0
                var unknown = 0
                for ((segment, result) in results) {
                    when (result) {
                        is ResolveResult.AutoAdd -> {
                            SensitiveLog.d(TAG, "AutoAdd accepted (score: ${result.score})") {
                                "AutoAdd: ${result.product.name} (score: ${result.score})"
                            }
                            val quantity = SpokenQuantity.from(segment)
                            addProductUseCase.execute(session.id, result.product.id, quantity)
                            matchLearning.count(MatchCounter.AUTO_ADD)
                            showLastAdded(
                                session.id, result.product.id, result.product.name, quantity,
                                automatic = true,
                            )
                            added++
                        }
                        is ResolveResult.Suggestions -> {
                            SensitiveLog.d(TAG, "Ambiguous result queued for review") {
                                "Ambiguous -> needs review: '$segment'"
                            }
                            // Saved before asking, so closing the app mid-question loses nothing.
                            val reviewId = needsReviewRepository.insert(
                                spokenText = segment,
                                sessionId = session.id,
                                createdAt = System.currentTimeMillis()
                            )
                            // Counted here, once per phrase, however often Review is opened.
                            matchLearning.count(MatchCounter.REVIEW_SHOWN)
                            // One question at a time. Anything else waits in "De rezolvat".
                            if (_uiState.value.suggestionPrompt == null && result.products.isNotEmpty()) {
                                _uiState.value = _uiState.value.copy(
                                    suggestionPrompt = SuggestionPrompt(
                                        reviewId = reviewId,
                                        spokenText = segment,
                                        sessionId = session.id,
                                        quantity = SpokenQuantity.from(segment),
                                        candidates = result.products.take(MAX_CANDIDATES),
                                    )
                                )
                            } else {
                                review++
                            }
                        }
                        is ResolveResult.Unknown -> {
                            SensitiveLog.d(TAG, "Unknown result stored") {
                                "Unknown: '${result.spokenText}'"
                            }
                            unknownRepository.insert(result.spokenText)
                            matchLearning.count(MatchCounter.UNKNOWN)
                            unknown++
                        }
                    }
                }

                val toResolve = review + unknown
                val nothingHappened = added == 0 && toResolve == 0 && results.none { it.second is ResolveResult.Suggestions }
                _uiState.value = _uiState.value.copy(
                    // An add already has its own card, so only the rest needs a message.
                    message = when {
                        nothingHappened -> "Nu am recunoscut niciun produs"
                        toResolve > 0 -> "De rezolvat: $toResolve"
                        else -> null
                    },
                    isProcessing = false,
                    sessionAddedCount = _uiState.value.sessionAddedCount + added
                )
                // Keep listening — do NOT reset speech state.
            } catch (e: Exception) {
                Log.e(TAG, "Error processing spoken text", e)
                _uiState.value = _uiState.value.copy(
                    message = "Nu am putut procesa ce ai spus. Încearcă din nou.",
                    isProcessing = false
                )
            }
        }
    }

    private fun showLastAdded(
        sessionId: Long,
        productId: Long,
        name: String,
        quantity: Int,
        automatic: Boolean = false,
    ) {
        _uiState.value = _uiState.value.copy(
            lastAdded = LastAdded(nextAddToken++, sessionId, productId, name, quantity, automatic),
            canUndoLastAdded = true,
        )
        undoWindow?.cancel()
        undoWindow = viewModelScope.launch {
            delay(LastAdded.UNDO_WINDOW_MILLIS)
            _uiState.value = _uiState.value.copy(canUndoLastAdded = false)
        }
    }

    fun undoLastAdded() {
        val last = _uiState.value.lastAdded ?: return
        undoWindow?.cancel()
        _uiState.value = _uiState.value.copy(
            lastAdded = null,
            canUndoLastAdded = false,
            sessionAddedCount = (_uiState.value.sessionAddedCount - 1).coerceAtLeast(0),
        )
        viewModelScope.launchEdit {
            try {
                undoAddUseCase.execute(last.sessionId, last.productId, last.quantity)
                // Only an add voice made by itself says anything about the matching.
                if (last.automatic) matchLearning.count(MatchCounter.AUTO_ADD_UNDO)
            } catch (e: Exception) {
                Log.e(TAG, "Error undoing an add", e)
                _uiState.value = _uiState.value.copy(message = "Nu am putut anula. Verifică lista.")
            }
        }
    }

    fun pickSuggestion(candidate: RankedProduct) {
        val prompt = _uiState.value.suggestionPrompt ?: return
        _uiState.value = _uiState.value.copy(suggestionPrompt = null)
        viewModelScope.launchEdit {
            try {
                addProductUseCase.execute(prompt.sessionId, candidate.product.id, prompt.quantity)
                needsReviewRepository.deleteById(prompt.reviewId)
                val position = prompt.candidates.indexOf(candidate)
                if (position >= 0) matchLearning.count(MatchCounter.selected(position))
                AliasPhrase.of(prompt.spokenText, candidate.product)
                    ?.let { matchLearning.suggestAlias(candidate.product.id, it) }
                showLastAdded(prompt.sessionId, candidate.product.id, candidate.product.name, prompt.quantity)
                _uiState.value = _uiState.value.copy(
                    sessionAddedCount = _uiState.value.sessionAddedCount + 1
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error adding the chosen product", e)
                _uiState.value = _uiState.value.copy(
                    message = "Nu am putut adăuga produsul. A rămas la De rezolvat."
                )
            }
        }
    }

    /** The phrase stays saved in "De rezolvat", so there's nothing to delete. */
    fun dismissSuggestion() {
        if (_uiState.value.suggestionPrompt == null) return
        _uiState.value = _uiState.value.copy(suggestionPrompt = null, message = "L-am pus la De rezolvat")
    }

    // ==================== Cleanup ====================

    override fun onCleared() {
        super.onCleared()
        speechRepository.release()
        Log.d(TAG, "HomeViewModel cleared - resources released")
    }

    companion object {
        private const val TAG = "HomeViewModel"
        private const val MAX_CANDIDATES = 4
    }
}
