package com.darius.listmanager.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.InventoryItemEntity
import com.darius.listmanager.data.repository.InventoryPdfRow
import com.darius.listmanager.data.repository.InventoryRepository
import com.darius.listmanager.data.repository.PdfRepository
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.ProductRepository
import com.darius.listmanager.data.repository.SpeechRepository
import com.darius.listmanager.data.speech.AndroidSpeechProvider
import com.darius.listmanager.data.speech.SpeechState
import com.darius.listmanager.data.usecase.AddInventoryLinesUseCase
import com.darius.listmanager.data.usecase.InventoryLine
import com.darius.listmanager.data.workspace.InventoryEvents
import com.darius.listmanager.data.workspace.WorkspaceManager
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.util.InventoryLineParser
import com.darius.listmanager.util.InventoryMath
import com.darius.listmanager.util.ParsedInventoryLine
import com.darius.listmanager.util.SpokenWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class InventoryUiState(
    val items: List<InventoryItemEntity> = emptyList(),
    val totalBani: Long = 0L,
    val speechState: SpeechState = SpeechState.Idle,
    val message: String? = null,
    val isGeneratingPdf: Boolean = false,
    val generatedPdf: File? = null,
    val partialText: String? = null,
    /** The rows heard so far in this phrase. They are saved once its text is final. */
    val drafts: List<ParsedInventoryLine> = emptyList(),
    val continuous: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
class InventoryViewModel(application: Application) : AndroidViewModel(application) {

    private val speechRepository: SpeechRepository = AndroidSpeechProvider(application)
    private val database = AppDatabase.getInstance(application)
    private val pendingOperationRepo = PendingOperationRepository(database.pendingOperationDao())
    private val productRepository = ProductRepository(
        database.productDao(), pendingOperationRepo, application.applicationContext, RetrofitClient.api
    )
    private val inventoryRepository = InventoryRepository(database)
    private val addInventoryLines = AddInventoryLinesUseCase(productRepository)
    private val workspaceManager = WorkspaceManager.getInstance(application)
    private val teamId: Long? get() = workspaceManager.currentWorkspace.value.teamIdOrNull
    private val pdfRepository = PdfRepository(application)

    private val _uiState = MutableStateFlow(InventoryUiState())
    val uiState: StateFlow<InventoryUiState> = _uiState.asStateFlow()

    init {
        speechRepository.stopsAfterSilence = !_uiState.value.continuous
        expectCatalogWords()
        viewModelScope.launch {
            inventoryRepository.adoptLegacyRows()
            refreshFromServer()
        }
        viewModelScope.launch {
            InventoryEvents.refreshRequests.collect { refreshFromServer() }
        }
        viewModelScope.launch {
            workspaceManager.currentWorkspace
                .flatMapLatest { workspace -> inventoryRepository.getAllFlow(workspace.teamIdOrNull) }
                .collect { items ->
                _uiState.value = _uiState.value.copy(
                    items = items,
                    totalBani = InventoryMath.totalBani(items.map { it.quantity to it.priceBani })
                )
            }
        }
        viewModelScope.launch {
            speechRepository.speechState.collect { state ->
                val heard = when (state) {
                    is SpeechState.Partial -> state.text
                    is SpeechState.Finishing -> state.text
                    else -> ""
                }
                when {
                    heard.isNotBlank() -> {
                        // Live "chatbot" feedback: raw words + the rows they make so
                        // far. Nothing is saved yet: the recognizer still corrects
                        // earlier words ("2" becomes "20"). Plain parse — partials fire
                        // several times a second; catalog scoring runs at insert time.
                        _uiState.value = _uiState.value.copy(
                            speechState = state,
                            partialText = heard,
                            drafts = InventoryLineParser.parseMultiple(heard)
                        )
                    }
                    state is SpeechState.Final -> {
                        _uiState.value = _uiState.value.copy(
                            speechState = state, partialText = null, drafts = emptyList()
                        )
                        if (!_uiState.value.continuous) {
                            // One line per tap: stop BEFORE the provider's policy
                            // can restart (collector runs synchronously on
                            // Main.immediate). In continuous mode the loop stays
                            // alive and restarts by itself.
                            speechRepository.stopListening()
                        }
                        addSegments(InventoryLineParser.segmentLines(state.text))
                    }
                    else -> {
                        // Idle / Listening / Error: a new utterance begins (or
                        // the session ended).
                        _uiState.value = _uiState.value.copy(
                            speechState = state, partialText = null, drafts = emptyList()
                        )
                    }
                }
            }
        }
    }

    // ==================== Speech ====================

    /** The catalog's words for the recognizer. The first phrase does not wait for them. */
    private fun expectCatalogWords() {
        viewModelScope.launch {
            try {
                val products = productRepository.getAllLocal()
                speechRepository.expectedWords = withContext(Dispatchers.Default) { SpokenWords.from(products) }
            } catch (e: Exception) {
                Log.w("InventoryViewModel", "Could not read the catalog's words", e)
            }
        }
    }

    fun startListening() {
        _uiState.value = _uiState.value.copy(message = null)
        expectCatalogWords()
        speechRepository.startListening()
    }

    /** The Stop button: what was said until now still becomes rows. */
    fun finishListening() { speechRepository.finishListening() }

    /** The screen went away: the rows on it are saved as heard, since no final text will come. */
    fun stopListening() {
        val heard = _uiState.value.partialText
        speechRepository.stopListening()
        if (heard != null) addSegments(InventoryLineParser.segmentLines(heard))
    }

    fun setContinuous(enabled: Boolean) {
        speechRepository.stopsAfterSilence = !enabled
        _uiState.value = _uiState.value.copy(continuous = enabled)
    }

    // ==================== Rows ====================

    /** Insert every segment of an utterance. Leaving the screen does not cut it short. */
    private fun addSegments(segments: List<String>) {
        if (segments.isEmpty()) return
        viewModelScope.launchEdit {
            val lines = insertSegments(segments)
            val message = if (segments.size > 1) {
                val added = lines.count { it != null }
                if (added == 1) "Adăugat un rând" else "Adăugate: $added rânduri"
            } else {
                val line = lines.single()
                if (line == null) {
                    "Nu am înțeles produsul. Mai spune o dată."
                } else {
                    val missing = mutableListOf<String>()
                    if (line.quantity == null) missing.add("cantitatea")
                    if (line.priceBani == null) missing.add("prețul")
                    if (missing.isEmpty()) null
                    else "${if (missing.size == 1) "Lipsește" else "Lipsesc"} ${missing.joinToString(" și ")}. Apasă pe rând ca să completezi."
                }
            }
            _uiState.value = _uiState.value.copy(message = message)
        }
    }

    /**
     * Insert the rows said in [segments]. The list they were dictated into is read now:
     * matching runs in the background, and the workspace may be switched meanwhile.
     */
    private suspend fun insertSegments(segments: List<String>): List<InventoryLine?> {
        val team = teamId
        return addInventoryLines(segments) { line ->
            inventoryRepository.insert(
                teamId = team,
                name = line.name,
                productId = line.productId,
                quantity = line.quantity,
                priceBani = line.priceBani,
                createdAt = System.currentTimeMillis(),
            )
        }
    }

    fun updateItem(item: InventoryItemEntity) {
        viewModelScope.launchEdit { inventoryRepository.update(item) }
    }

    fun deleteItem(item: InventoryItemEntity) {
        viewModelScope.launchEdit { inventoryRepository.delete(item) }
    }

    /** Puts a deleted row back, as a new row with the same values. */
    fun restoreItem(item: InventoryItemEntity) {
        viewModelScope.launchEdit {
            inventoryRepository.insert(
                teamId = teamId,
                name = item.name,
                productId = item.productId,
                quantity = item.quantity,
                priceBani = item.priceBani,
                createdAt = item.createdAt,
            )
        }
    }

    /** The server's list, unless unsent edits are waiting; then it refreshes after they land. */
    private suspend fun refreshFromServer() {
        val scope = teamId
        runCatching {
            inventoryRepository.refresh(scope) { RetrofitClient.api.getInventory(scope) }
        }.onFailure { Log.w(TAG, "Inventory refresh failed: ${it.javaClass.simpleName}") }
    }

    fun clearList() {
        viewModelScope.launchEdit {
            inventoryRepository.clear(teamId)
            _uiState.value = _uiState.value.copy(message = "Listă nouă")
        }
    }

    // ==================== Export ====================

    fun exportPdf() {
        viewModelScope.launch {
            val state = _uiState.value
            if (state.items.isEmpty()) {
                _uiState.value = state.copy(message = "Lista e goală")
                return@launch
            }
            try {
                _uiState.value = state.copy(isGeneratingPdf = true)
                val rows = state.items.map { item ->
                    InventoryPdfRow(
                        name = item.name,
                        quantityText = InventoryMath.formatQuantity(item.quantity),
                        priceText = item.priceBani?.let { InventoryMath.formatLei(it) } ?: "",
                        valueText = InventoryMath.lineValueBani(item.quantity, item.priceBani)
                            ?.let { InventoryMath.formatLei(it) } ?: ""
                    )
                }
                val file = pdfRepository.createInventoryPdf(
                    sessionDate = System.currentTimeMillis(),
                    items = rows,
                    totalText = InventoryMath.formatLei(state.totalBani)
                )
                _uiState.value = _uiState.value.copy(isGeneratingPdf = false, generatedPdf = file)
            } catch (e: Exception) {
                Log.e(TAG, "PDF export failed", e)
                _uiState.value = _uiState.value.copy(
                    isGeneratingPdf = false,
                    message = "Nu am putut genera PDF-ul. Încearcă din nou."
                )
            }
        }
    }

    fun createShareIntent(): Intent? {
        val file = _uiState.value.generatedPdf ?: return null
        val context = getApplication<Application>()
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_STREAM, uri)
            type = "application/pdf"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun clearGeneratedPdf() {
        _uiState.value = _uiState.value.copy(generatedPdf = null)
    }

    fun clearMessage() {
        _uiState.value = _uiState.value.copy(message = null)
    }

    override fun onCleared() {
        super.onCleared()
        speechRepository.release()
    }

    companion object {
        private const val TAG = "InventoryViewModel"
    }
}
