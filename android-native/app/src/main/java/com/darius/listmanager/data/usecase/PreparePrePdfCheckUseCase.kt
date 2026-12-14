package com.darius.listmanager.data.usecase

import com.darius.listmanager.data.local.dao.NeedsReviewDao
import com.darius.listmanager.data.local.dao.PendingOperationDao
import com.darius.listmanager.data.local.dao.UnknownDao
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.model.SyncResult
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.data.repository.SessionRepository
import com.darius.listmanager.data.workspace.Workspace
import com.darius.listmanager.data.workspace.WorkspaceSessionResolver
import kotlinx.coroutines.CancellationException

data class DistributorOrderSummary(
    val distributorName: String,
    val itemCount: Int,
    val totalQuantity: Int,
)

data class PrePdfSummary(
    val sessionId: Long,
    val distributors: List<DistributorOrderSummary>,
    val totalItems: Int,
    val totalQuantity: Int,
    val needsReviewCount: Int,
    val unknownCount: Int,
    val pendingOpsCount: Int,
    val heldConflictsCount: Int,
    val syncWarning: String? = null,
) {
    val hasWarnings: Boolean
        get() = needsReviewCount > 0 ||
            unknownCount > 0 ||
            pendingOpsCount > 0 ||
            heldConflictsCount > 0 ||
            syncWarning != null
}

sealed class PrePdfCheckResult {
    data class Ready(val summary: PrePdfSummary) : PrePdfCheckResult()
    object AccessLost : PrePdfCheckResult()
}

/**
 * Syncs queued local edits, pulls remote additions, and collects every open
 * warning (pending Review items, Unknown items, unsynced ops, or conflicts)
 * before the user confirms PDF generation and retires the active session.
 */
class PreparePrePdfCheckUseCase(
    private val sessionRepository: SessionRepository,
    private val needsReviewDao: NeedsReviewDao,
    private val unknownDao: UnknownDao,
    private val pendingOperationDao: PendingOperationDao,
    private val syncPendingOperations: suspend () -> SyncResult,
    private val resolveWorkspace: suspend (Workspace) -> WorkspaceSessionResolver.ResolveResult,
    private val currentUserId: () -> Long? = { AuthState.userId.value },
    private val isLoggedIn: () -> Boolean = { AuthState.isLoggedIn.value },
) {
    suspend fun execute(workspace: Workspace, fallbackSessionId: Long? = null): PrePdfCheckResult {
        var syncWarning: String? = null
        var resolvedSessionId: Long? = null

        if (isLoggedIn()) {
            val pushResult = try {
                syncPendingOperations()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncResult.Error(e.message ?: "Sincronizarea a eșuat", retryable = true)
            }

            when (pushResult) {
                is SyncResult.Success -> Unit
                is SyncResult.Conflict -> {
                    syncWarning = "Există conflicte de sincronizare care necesită decizia ta."
                }
                is SyncResult.Error -> {
                    syncWarning = if (pushResult.retryable) {
                        "Nu s-au putut trimite modificările la server. Verifică conexiunea."
                    } else {
                        "Există modificări blocate la sincronizare care necesită verificare."
                    }
                }
            }

            when (val pulled = resolveWorkspace(workspace)) {
                is WorkspaceSessionResolver.ResolveResult.AccessLost -> return PrePdfCheckResult.AccessLost
                is WorkspaceSessionResolver.ResolveResult.Resolved -> resolvedSessionId = pulled.sessionId
                WorkspaceSessionResolver.ResolveResult.Offline -> {
                    if (syncWarning == null) {
                        syncWarning = "Ești offline — pot lipsi modificări făcute de colegi pe server."
                    }
                }
            }
        }

        val sessionId = resolvedSessionId
            ?: sessionRepository.getActiveSession(workspace.teamIdOrNull)?.id
            ?: fallbackSessionId
            ?: sessionRepository.getOrCreateActiveSession(workspace.teamIdOrNull).id

        val items = sessionRepository.getSessionItems(sessionId)
        val distributors = items
            .groupBy { it.distributorName }
            .entries
            .sortedBy { it.key.lowercase() }
            .map { (name, rows) ->
                DistributorOrderSummary(
                    distributorName = name,
                    itemCount = rows.size,
                    totalQuantity = rows.sumOf { it.quantity },
                )
            }

        val accountUserId = currentUserId() ?: SessionEntity.GUEST_ACCOUNT_ID
        val unfinished = pendingOperationDao.getUnfinishedForUser(accountUserId)
        val heldConflicts = unfinished.count { it.scheduledFor == Long.MAX_VALUE }
        val needsReviewCount = needsReviewDao.getAll().size
        val unknownCount = unknownDao.getAll().size

        return PrePdfCheckResult.Ready(
            PrePdfSummary(
                sessionId = sessionId,
                distributors = distributors,
                totalItems = items.size,
                totalQuantity = items.sumOf { it.quantity },
                needsReviewCount = needsReviewCount,
                unknownCount = unknownCount,
                pendingOpsCount = unfinished.size,
                heldConflictsCount = heldConflicts,
                syncWarning = syncWarning,
            )
        )
    }
}
