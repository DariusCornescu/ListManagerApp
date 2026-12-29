package com.darius.listmanager.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.dao.SessionItemWithProduct
import com.darius.listmanager.data.repository.*
import com.darius.listmanager.data.usecase.AddProductUseCase
import com.darius.listmanager.data.usecase.GeneratePdfsUseCase
import com.darius.listmanager.data.usecase.PrePdfCheckResult
import com.darius.listmanager.data.usecase.PrePdfSummary
import com.darius.listmanager.data.usecase.PreparePrePdfCheckUseCase
import com.darius.listmanager.data.workspace.SessionEvents
import com.darius.listmanager.data.workspace.Workspace
import com.darius.listmanager.data.workspace.WorkspaceManager
import com.darius.listmanager.data.workspace.WorkspaceSessionResolver
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.sync.SyncService
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File


data class SessionUiState(
    val items: List<SessionItemWithProduct> = emptyList(),
    val isLoading: Boolean = true,
    val error: String? = null,
    val isCheckingBeforePdf: Boolean = false,
    val prePdfSummary: PrePdfSummary? = null,
    val isGeneratingPdfs: Boolean = false,
    val generatedPdfs: Map<String, File>? = null,
    val shareChooserPending: Boolean = false,
    val message: String? = null,
    val workspaceName: String = "Personal",
)

class SessionViewModel internal constructor(
    application: Application,
    private val resolveWorkspace: suspend (Workspace) -> WorkspaceSessionResolver.ResolveResult,
) : AndroidViewModel(application) {
    constructor(application: Application) :
        this(application, WorkspaceSessionResolver(AppDatabase.getInstance(application))::resolve)

    private val database = AppDatabase.getInstance(application)
    private val pendingOperationRepo = PendingOperationRepository(database.pendingOperationDao())
    private val sessionRepository = SessionRepository(
        database.sessionDao(), database.sessionItemDao(), pendingOps = pendingOperationRepo,
        transaction = com.darius.listmanager.data.repository.SessionTransaction.room(database),
    )
    private val pdfRepository = PdfRepository(application)
    private val generatePdfsUseCase = GeneratePdfsUseCase(sessionRepository, pdfRepository)
    private val workspaceManager = WorkspaceManager.getInstance(application)
    private val syncService = SyncService(application, database)
    private val preparePrePdfCheckUseCase = PreparePrePdfCheckUseCase(
        sessionRepository = sessionRepository,
        needsReviewDao = database.needsReviewDao(),
        unknownDao = database.unknownDao(),
        pendingOperationDao = database.pendingOperationDao(),
        syncPendingOperations = { syncService.syncPendingOperations(skipBackoff = true) },
        resolveWorkspace = resolveWorkspace,
    )

    private val _uiState = MutableStateFlow(SessionUiState())
    val uiState: StateFlow<SessionUiState> = _uiState.asStateFlow()

    private var currentSessionId: Long? = null

    /** Typed search and add, for when voice fails. */
    val productPicker = ProductPicker(
        scope = viewModelScope,
        products = ProductRepository(
            database.productDao(), pendingOperationRepo, application, RetrofitClient.api,
        ).getAllFlow(),
        distributors = DistributorRepository(
            database.distributorDao(), RetrofitClient.api, pendingOperationRepo, application,
        ).getAllFlow(),
        sessionId = { currentSessionId },
        addToList = AddProductUseCase(sessionRepository)::execute,
    )

    /** Bumped to force a session re-resolve (e.g. after completing a session). */
    private val reloadTrigger = MutableStateFlow(0)
    fun refresh() { reloadTrigger.value++ }

    init {
        observeWorkspace()
        // Server-side session lifecycle events (completed/replaced) request a re-resolve.
        viewModelScope.launch {
            SessionEvents.refreshRequests.collect { refresh() }
        }
    }

    private fun observeWorkspace() {
        viewModelScope.launch {
            var shown: Triple<Workspace, Long?, Boolean>? = null
            combine(
                workspaceManager.currentWorkspace,
                reloadTrigger,
                AuthState.userId,
                AuthState.isLoggedIn,
            ) { workspace, _, userId, isLoggedIn ->
                Triple(workspace, userId, isLoggedIn)
            }.collectLatest { requested ->
                val (workspace, userId, isLoggedIn) = requested
                // A refresh runs on every return to the app and can wait half a minute for
                // the server, so a list that is still open stays on screen and editable.
                val openSessionId = currentSessionId?.takeIf {
                    requested == shown && database.sessionDao().getById(it)?.isActive == true
                }
                shown = requested
                if (openSessionId == null) {
                    currentSessionId = null
                    _uiState.value = _uiState.value.copy(
                        isLoading = true,
                        workspaceName = workspace.displayName,
                        items = emptyList(),
                        error = null,
                    )
                }
                // A fresh login has a token before /auth/me returns its stable
                // account id. Wait for that identity instead of opening the
                // previous account's cache under a temporary guest scope.
                if (isLoggedIn && userId == null) return@collectLatest
                try {
                    // The list saved on this phone shows at once, and the server's
                    // answer replaces it.
                    val savedSessionId = openSessionId
                        ?: sessionRepository.getActiveSession(workspace.teamIdOrNull)?.id
                    currentSessionId = savedSessionId
                    // Best effort: align with the server session for this
                    // workspace. Offline falls back to the local cache.
                    val session = coroutineScope {
                        val saved = savedSessionId?.let { launch { showSavedItems(it) } }
                        val accessLost = resolveWorkspace(workspace) is
                            WorkspaceSessionResolver.ResolveResult.AccessLost
                        // Shown until here, because this waits for whoever is changing the lists.
                        val current = if (accessLost) null
                            else sessionRepository.getOrCreateActiveSession(workspace.teamIdOrNull)
                        saved?.cancel()
                        current
                    }
                    if (session == null) {
                        workspaceManager.fallbackToPersonal()
                        return@collectLatest // flow re-emits with Personal
                    }
                    currentSessionId = session.id
                    showItems(session.id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.value = _uiState.value.copy(isLoading = false, error = e.message)
                }
            }
        }
    }

    private suspend fun showItems(sessionId: Long) {
        sessionRepository.getSessionItemsFlow(sessionId).collect(::show)
    }

    /** An empty saved list keeps loading: the server may have products this phone never got. */
    private suspend fun showSavedItems(sessionId: Long) {
        sessionRepository.getSessionItemsFlow(sessionId)
            .dropWhile { it.isEmpty() && _uiState.value.isLoading }
            .collect(::show)
    }

    private fun show(items: List<SessionItemWithProduct>) {
        _uiState.value = _uiState.value.copy(items = items, isLoading = false, error = null)
    }

    /** Lowering stops at 1. Removing is a separate button, which can be undone. */
    fun changeQuantity(item: SessionItemWithProduct, by: Int) = edit("Nu am putut schimba cantitatea.") {
        sessionRepository.changeItemQuantity(item.sessionId, item.productId, by, atLeast = 1)
    }

    fun deleteItem(item: SessionItemWithProduct) = edit("Nu am putut șterge produsul.") {
        sessionRepository.deleteItem(item.sessionId, item.productId)
    }

    /** Puts a deleted product back, as a new add on top of whatever the list holds now. */
    fun undoDelete(item: SessionItemWithProduct) = edit("Nu am putut pune produsul înapoi.") {
        sessionRepository.addOrIncrementItem(item.sessionId, item.productId, item.quantity)
    }

    fun clearSession() {
        // Read now, so a list opened during the wait is not the one emptied.
        val sessionId = currentSessionId ?: return
        edit("Nu am putut goli lista.") {
            sessionRepository.clearSession(sessionId)
            _uiState.value = _uiState.value.copy(message = "Listă golită")
        }
    }

    private fun edit(failure: String, block: suspend () -> Unit) {
        viewModelScope.launchEdit {
            try {
                block()
            } catch (e: Exception) {
                Log.e("SessionViewModel", "An edit was not saved", e)
                _uiState.value = _uiState.value.copy(message = failure)
            }
        }
    }

    fun requestPrePdfCheck() {
        viewModelScope.launch {
            if (_uiState.value.isCheckingBeforePdf || _uiState.value.isGeneratingPdfs) return@launch
            _uiState.value = _uiState.value.copy(isCheckingBeforePdf = true)
            try {
                val workspace = workspaceManager.currentWorkspace.value
                when (val result = preparePrePdfCheckUseCase.execute(workspace, currentSessionId)) {
                    PrePdfCheckResult.AccessLost -> {
                        _uiState.value = _uiState.value.copy(
                            isCheckingBeforePdf = false,
                            prePdfSummary = null,
                        )
                        workspaceManager.fallbackToPersonal()
                    }
                    is PrePdfCheckResult.Ready -> {
                        currentSessionId = result.summary.sessionId
                        if (result.summary.totalItems == 0) {
                            _uiState.value = _uiState.value.copy(
                                isCheckingBeforePdf = false,
                                prePdfSummary = null,
                                message = "Lista nu mai are produse după sincronizare.",
                            )
                        } else {
                            _uiState.value = _uiState.value.copy(
                                isCheckingBeforePdf = false,
                                prePdfSummary = result.summary,
                            )
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SessionViewModel", "Error preparing pre-PDF check", e)
                _uiState.value = _uiState.value.copy(
                    isCheckingBeforePdf = false,
                    message = "Nu am putut verifica sincronizarea înainte de PDF.",
                )
            }
        }
    }

    fun dismissPrePdfCheck() {
        _uiState.value = _uiState.value.copy(prePdfSummary = null)
    }

    fun generatePdfs() {
        viewModelScope.launch {
            val sessionId = _uiState.value.prePdfSummary?.sessionId ?: currentSessionId ?: return@launch
            _uiState.value = _uiState.value.copy(
                prePdfSummary = null,
                isGeneratingPdfs = true,
            )
            Log.d("SessionViewModel", "Starting PDF generation for session $sessionId")

            val pdfs = try {
                generatePdfsUseCase.execute(sessionId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The list is still good, so it stays on screen.
                Log.e("SessionViewModel", "Error generating PDFs", e)
                _uiState.value = _uiState.value.copy(
                    isGeneratingPdfs = false,
                    message = "Nu am putut genera PDF-urile. Lista a rămas neschimbată.",
                )
                return@launch
            }

            if (pdfs.isEmpty()) {
                // The checked list was emptied or got its server id meanwhile. Nothing was ordered.
                _uiState.value = _uiState.value.copy(
                    isGeneratingPdfs = false,
                    message = "Lista s-a schimbat între timp. Verifică din nou înainte de PDF.",
                )
                refresh()
                return@launch
            }

            Log.d("SessionViewModel", "Generated ${pdfs.size} PDFs")
            pdfs.forEach { (distributor, file) ->
                Log.d("SessionViewModel", "  - $distributor: ${file.absolutePath}")
            }

            _uiState.value = _uiState.value.copy(
                isGeneratingPdfs = false,
                generatedPdfs = pdfs,
                shareChooserPending = true,
            )
            try {
                // Complete (don't clear): clearing would wipe the SHARED
                // team session for every member. Completing retires it;
                // the re-resolve below then creates a fresh session for
                // the whole workspace.
                withContext(NonCancellable) { sessionRepository.completeSessionWriteThrough(sessionId) }
                refresh()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SessionViewModel", "PDFs generated, but the session did not complete", e)
                _uiState.value = _uiState.value.copy(
                    message = "PDF-urile sunt gata, dar lista nu s-a putut încheia. Verifică sincronizarea.",
                )
            }
        }
    }

    fun onShareChooserOpened() {
        _uiState.value = _uiState.value.copy(shareChooserPending = false)
    }

    fun onMessageShown() {
        _uiState.value = _uiState.value.copy(message = null)
    }

    fun createShareIntent(): Intent? {
        val pdfs = _uiState.value.generatedPdfs
        if (pdfs.isNullOrEmpty()) return null

        val context = getApplication<Application>()
        val uris = pdfs.values.map { file ->
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
        }

        return Intent().apply {
            if (uris.size == 1) {
                action = Intent.ACTION_SEND
                putExtra(Intent.EXTRA_STREAM, uris.first())
                type = "application/pdf"
            } else {
                action = Intent.ACTION_SEND_MULTIPLE
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                type = "application/pdf"
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun clearGeneratedPdfs() {
        _uiState.value = _uiState.value.copy(generatedPdfs = null, shareChooserPending = false)
    }
}
