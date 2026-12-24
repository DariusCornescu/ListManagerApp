package com.darius.listmanager.data.workspace

import androidx.room.withTransaction
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.repository.SessionWriteCoordinator
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.network.GlobalSessionItemDTO
import retrofit2.Response

/** Pull the server's items: a response cannot overwrite a newer local edit.
 * Conservatively defer session snapshots while ANY session intent is unresolved;
 * legacy delete/update payloads do not identify their parent session reliably.
 */
class SessionSnapshotStore(
    private val database: AppDatabase,
    private val currentUserId: () -> Long? = { AuthState.userId.value },
) {
    suspend fun refresh(
        sessionId: Long,
        fetch: suspend () -> Response<List<GlobalSessionItemDTO>>,
    ): Boolean = SessionWriteCoordinator.replaceWithServerRows(
        readLocal = {
            val accountUserId = currentUserId() ?: SessionEntity.GUEST_ACCOUNT_ID
            val blocked = database.pendingOperationDao().getUnfinishedForUser(accountUserId).any {
                it.resourceType == "SESSION_ITEM" || it.resourceType == "SESSION"
            }
            if (blocked) null else accountUserId to database.sessionItemDao().getItems(sessionId)
        },
        fetch = {
            val response = fetch()
            response.body()?.takeIf { response.isSuccessful }?.also { items ->
                require(items.all { it.session_id == sessionId }) { "Snapshot session mismatch" }
            }
        },
        apply = { items ->
            database.withTransaction {
                database.sessionItemDao().deleteAllInSession(sessionId)
                items.forEach { item ->
                    database.sessionItemDao().insert(SessionItemEntity(
                        id = item.id, sessionId = sessionId, productId = item.product_id,
                        quantity = item.quantity, version = item.version,
                    ))
                }
            }
        },
    )
}
