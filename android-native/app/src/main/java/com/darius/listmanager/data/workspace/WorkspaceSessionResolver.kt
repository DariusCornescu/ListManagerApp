package com.darius.listmanager.data.workspace

import android.util.Log
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.model.OperationData
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.data.repository.SessionWriteCoordinator
import com.darius.listmanager.network.CreateSessionRequest
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.sync.CatalogRefresher
import java.io.IOException
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * Resolves the SERVER active session for a workspace and mirrors it into Room
 * so every device in the team operates on the same session id.
 *
 * Online:  GET /api/session/active?team_id → (404 → POST /api/session/create)
 *          → activate locally under the server id → pull items.
 * Offline: no-op; the UI keeps using the cached local session
 *          (getOrCreateActiveSession) and ops queue as usual.
 */
class WorkspaceSessionResolver(
    private val database: AppDatabase,
    private val api: ListManagerApi = RetrofitClient.api,
    private val currentUserId: () -> Long? = { AuthState.userId.value },
    private val catalogRefresher: CatalogRefresher = CatalogRefresher(database, api),
) {
    sealed class ResolveResult {
        data class Resolved(val sessionId: Long) : ResolveResult()
        object Offline : ResolveResult()
        /** Server says we can't see this workspace anymore (removed from team). */
        object AccessLost : ResolveResult()
    }

    suspend fun resolve(workspace: Workspace): ResolveResult {
        val teamId = workspace.teamIdOrNull
        val accountUserId = currentUserId() ?: SessionEntity.GUEST_ACCOUNT_ID
        val openBefore = openListId(accountUserId, teamId)
        if (createsItsOwnList(accountUserId, teamId)) return ResolveResult.Offline
        val pendingCompletionIds = unfinished(accountUserId)
            .filterIsInstance<OperationData.CompleteSession>()
            .map { it.sessionId }
            .toSet()
        return try {
            var response = api.getActiveSession(teamId)

            if (response.code() == 404) {
                // No active session in this workspace yet — create one. Not while the phone sends
                // one it made meanwhile: the server closes the first of two personal lists.
                response = SessionWriteCoordinator.sendLock.withLock {
                    if (createsItsOwnList(accountUserId, teamId)) return ResolveResult.Offline
                    api.getActiveSession(teamId).takeIf { it.code() != 404 }
                        ?: api.createSession(CreateSessionRequest(name = "Current Session", team_id = teamId))
                }
            }

            when {
                response.isSuccessful -> {
                    val dto = response.body() ?: run {
                        Log.e(TAG, "resolve: 2xx but null body")
                        return ResolveResult.Offline
                    }
                    // If this phone already completed the session locally and the
                    // COMPLETE_SESSION op is still queued, never reactivate it.
                    if (dto.id in pendingCompletionIds) {
                        return ResolveResult.Offline
                    }
                    // Filed under the workspace it belongs to, not the one that was asked
                    // about: older servers answer Personal with a team's list. Earlier
                    // versions stored that list as personal, and this moves it back.
                    SessionWriteCoordinator.mutex.withLock {
                        // Finished or made during the request, so the answer may be older than that.
                        val openNow = openListId(accountUserId, teamId)
                        if (openNow != openBefore && openNow != dto.id) return ResolveResult.Offline
                        database.sessionDao().activateServerSession(
                            serverId = dto.id,
                            name = dto.name,
                            accountUserId = accountUserId,
                            teamId = dto.team_id,
                            clientUuid = dto.client_uuid,
                        )
                    }
                    if (dto.team_id != teamId) {
                        Log.w(TAG, "resolve: the server returned another workspace's list")
                        return ResolveResult.Offline
                    }
                    pullItems(dto.id)
                    ResolveResult.Resolved(dto.id)
                }
                response.code() == 403 || response.code() == 404 -> ResolveResult.AccessLost
                else -> {
                    Log.e(TAG, "resolve failed: HTTP ${response.code()}")
                    ResolveResult.Offline // treat as transient; keep cached state
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            ResolveResult.Offline
        } catch (e: Exception) {
            Log.e(TAG, "resolve failed: ${e.javaClass.simpleName}")
            ResolveResult.Offline
        }
    }

    private suspend fun unfinished(accountUserId: Long): List<OperationData> =
        database.pendingOperationDao().getUnfinishedForUser(accountUserId).mapNotNull { operation ->
            runCatching {
                operationJson.decodeFromString<OperationData>(operation.operationData)
            }.getOrNull()
        }

    private suspend fun openListId(accountUserId: Long, teamId: Long?): Long? =
        database.sessionDao().getActiveSession(accountUserId, teamId)?.id

    /** The phone made a list for this workspace that the server doesn't have yet. */
    private suspend fun createsItsOwnList(accountUserId: Long, teamId: Long?): Boolean =
        unfinished(accountUserId).any { it is OperationData.CreateSession && it.teamId == teamId }

    /** Refresh only when no local session intent would be overwritten. */
    private suspend fun pullItems(sessionId: Long) {
        try {
            if (!refreshCatalog()) {
                Log.w(TAG, "catalog refresh failed; keeping cached session items")
                return
            }
            SessionSnapshotStore(database, currentUserId).refresh(sessionId) {
                api.getSessionItems(sessionId)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "item pull failed; keeping cached items")
        } catch (e: Exception) {
            Log.e(TAG, "pullItems failed: ${e.javaClass.simpleName}")
        }
    }

    /** Session items reference products, which reference distributors. A fresh
     * install must cache those parents before Room can accept the item rows. */
    private suspend fun refreshCatalog(): Boolean =
        catalogRefresher.refresh() != CatalogRefresher.Result.Failed

    private companion object {
        const val TAG = "WorkspaceSessionResolver"
        val operationJson = Json { ignoreUnknownKeys = true }
    }
}
