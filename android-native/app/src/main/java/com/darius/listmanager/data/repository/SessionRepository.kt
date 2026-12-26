package com.darius.listmanager.data.repository

import android.util.Log
import com.darius.listmanager.data.local.dao.SessionDao
import com.darius.listmanager.data.local.dao.SessionItemDao
import com.darius.listmanager.data.local.dao.SessionItemWithProduct
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.model.OperationData
import com.darius.listmanager.data.model.OperationType
import com.darius.listmanager.data.model.ResourceType
import com.darius.listmanager.data.model.withOperationIdentity
import com.darius.listmanager.network.SessionItemOperationSender
import com.darius.listmanager.network.GlobalSessionItemDTO
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.network.RetrofitClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

/**
 * Room is the local source of truth (instant UI); item mutations are then
 * written through to the server so other devices see them (WS fan-out).
 *
 * - Sessions/items with POSITIVE ids are server-mirrored → write through.
 * - NEGATIVE ids are local offline fallbacks whose writes wait behind CREATE_SESSION.
 * - Adds/updates persist an operation together with the local edit BEFORE sending.
 * - A successful response atomically updates Room and acknowledges the operation.
 * - Deletes/clears also persist before sending; ambiguous clears require review.
 * - Later edits and completion queue behind unresolved writes.
 *
 * Item mutations are serialized through [mutex] so two rapid taps can't both
 * capture the same optimistic-lock version (the second would silently 409).
 * An edit can wait there for a request to end, so everything it depends on (row, quantity,
 * list id) is read after the wait. Callers keep it running if the screen is left meanwhile.
 */
class SessionRepository(
    private val sessionDao: SessionDao,
    private val sessionItemDao: SessionItemDao,
    private val api: ListManagerApi = RetrofitClient.api,
    private val pendingOps: PendingOperationRepository,
    private val transaction: SessionTransaction,
    private val currentUserId: () -> Long? = { AuthState.userId.value },
) {
    private val mutex = SessionWriteCoordinator.mutex
    private val itemSender = SessionItemOperationSender(api)

    private fun accountScope(): Long =
        currentUserId() ?: SessionEntity.GUEST_ACCOUNT_ID

    /**
     * Runs [block] once earlier edits are done. It gets the account that made the edit, because
     * someone else may be signed in after the wait, and the id the list has by then.
     */
    private suspend fun edit(sessionId: Long, block: suspend (account: Long, listId: Long) -> Unit) {
        val account = editAccountOr(::accountScope)
        mutex.withLock { block(account, currentId(sessionId)) }
    }

    /**
     * For edits of the whole list. An offline list can join the one its teammates have open, and
     * emptying or closing theirs is not what was asked.
     */
    private fun requireSameList(asked: Long, now: Long) =
        check(asked == now) { "List $asked became $now before the edit" }

    /** Sent later, in order: behind unsent work, or once the account that made it signs in again. */
    private suspend fun mustWait(account: Long): Boolean =
        pendingOps.getUnfinished(account).isNotEmpty() || accountScope() != account

    /** The list's id now: one made offline is replaced by its server copy when it is sent. */
    private suspend fun currentId(sessionId: Long): Long {
        if (sessionId >= 0) return sessionId
        val serverId = SessionWriteCoordinator.serverIdOf(sessionId) ?: return sessionId
        return if (sessionDao.getById(sessionId) == null) serverId else sessionId
    }

    fun getActiveSessionFlow(teamId: Long?): Flow<SessionEntity?> =
        sessionDao.getActiveSessionFlow(accountScope(), teamId)

    suspend fun getActiveSession(teamId: Long?): SessionEntity? =
        sessionDao.getActiveSession(accountScope(), teamId)

    suspend fun getOrCreateActiveSession(teamId: Long?): SessionEntity {
        val account = editAccountOr(::accountScope)
        return mutex.withLock { getOrCreateActiveSession(account, teamId) }
    }

    private suspend fun getOrCreateActiveSession(accountUserId: Long, teamId: Long?): SessionEntity {
        var resolved: SessionEntity? = null
        transaction.run {
            var session = sessionDao.getActiveSession(accountUserId, teamId)
                ?: sessionDao.getOrCreateActiveSession(
                    accountUserId,
                    teamId,
                    UUID.randomUUID().toString(),
                )

            if (session.id < 0) {
                val clientUuid = session.clientUuid ?: UUID.randomUUID().toString()
                if (session.clientUuid == null) {
                    session = session.copy(clientUuid = clientUuid)
                    sessionDao.update(session)
                }
                val alreadyQueued = pendingOps.getUnfinished(accountUserId).any {
                    it.operationType == OperationType.CREATE_SESSION.name &&
                        it.resourceId == session.id
                }
                if (!alreadyQueued) {
                    val hadPreviousWork = pendingOps.getUnfinished(accountUserId).isNotEmpty()
                    val createId = pendingOps.queueOperation(
                        OperationType.CREATE_SESSION,
                        ResourceType.SESSION,
                        session.id,
                        OperationData.CreateSession(
                            localSessionId = session.id,
                            clientUuid = clientUuid,
                            name = session.name,
                            teamId = session.teamId,
                        ),
                        userId = accountUserId,
                    )
                    if (hadPreviousWork) pendingOps.markAsWaiting(createId)

                    // Version-8 and older offline sessions had local rows but
                    // no durable item intents. Seed them behind CREATE_SESSION.
                    sessionItemDao.getItems(session.id).forEach { item ->
                        val addId = pendingOps.queueOperation(
                            OperationType.ADD_SESSION_ITEM,
                            ResourceType.SESSION_ITEM,
                            item.id,
                            OperationData.AddSessionItem(
                                session.id,
                                item.productId,
                                item.quantity,
                            ),
                            userId = accountUserId,
                        )
                        pendingOps.markAsWaiting(addId)
                    }
                }
            }
            resolved = session
        }
        return requireNotNull(resolved)
    }

    suspend fun activateServerSession(serverId: Long, name: String, teamId: Long?) {
        sessionDao.activateServerSession(serverId, name, accountScope(), teamId)
    }

    suspend fun getSessionById(id: Long): SessionEntity? = sessionDao.getById(id)

    suspend fun completeSession(sessionId: Long) = sessionDao.completeSession(sessionId)

    /** Complete locally and persist an idempotent completion intent first. */
    suspend fun completeSessionWriteThrough(sessionId: Long) = edit(sessionId) { account, listId ->
        requireSameList(asked = sessionId, now = listId)
        val waiting = mustWait(account) || listId <= 0
        var operationId = 0L
        transaction.run {
            sessionDao.completeSession(listId)
            operationId = pendingOps.queueOperation(
                OperationType.COMPLETE_SESSION,
                ResourceType.SESSION,
                listId,
                OperationData.CompleteSession(listId),
                userId = account,
            )
            if (waiting) pendingOps.markAsWaiting(operationId)
        }
        if (waiting) return@edit

        pendingOps.markAsInProgress(operationId)
        try {
            val response = api.completeSession(listId)
            if (response.isSuccessful) {
                pendingOps.deleteById(operationId)
            } else if (response.code() == 408 || response.code() == 429 || response.code() >= 500) {
                pendingOps.markAsFailed(operationId, "Server returned ${response.code()}")
            } else {
                pendingOps.holdForReview(operationId, "Server returned ${response.code()}; review required")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            pendingOps.markAsFailed(operationId, e.message ?: "Network failure")
        }
    }

    // Session Items
    fun getSessionItemsFlow(sessionId: Long): Flow<List<SessionItemWithProduct>> {
        return sessionItemDao.getItemsWithProductFlow(sessionId)
    }

    suspend fun getSessionItems(sessionId: Long): List<SessionItemWithProduct> {
        return sessionItemDao.getItemsWithProduct(sessionId)
    }

    suspend fun addOrIncrementItem(
        sessionId: Long,
        productId: Long,
        quantity: Int = 1,
    ) = edit(sessionId) { account, listId ->
        val operation = OperationData.AddSessionItem(listId, productId, quantity).withOperationIdentity()
        persistAndSend(account, operation, forceWaiting = listId < 0) {
            sessionItemDao.addOrIncrement(listId, productId, quantity)
        }
    }

    suspend fun setItemQuantity(sessionId: Long, productId: Long, quantity: Int) = edit(sessionId) { account, listId ->
        writeQuantity(account, listId, productId, quantity)
    }

    /**
     * Adds [by] to what the list holds once this edit's turn comes, so quick taps all count.
     * Does nothing if the product is gone. The quantity stops at [atLeast]; 0 removes the product.
     */
    suspend fun changeItemQuantity(
        sessionId: Long,
        productId: Long,
        by: Int,
        atLeast: Int = 0,
    ) = edit(sessionId) { account, listId ->
        val before = sessionItemDao.getItem(listId, productId)?.quantity ?: return@edit
        val quantity = (before + by).coerceAtLeast(atLeast)
        if (quantity != before) writeQuantity(account, listId, productId, quantity)
    }

    /** By product, because a new row gets another id when the server answers. */
    suspend fun deleteItem(sessionId: Long, productId: Long) = setItemQuantity(sessionId, productId, 0)

    private suspend fun writeQuantity(account: Long, sessionId: Long, productId: Long, quantity: Int) {
        val existing = sessionItemDao.getItem(sessionId, productId)
        if (quantity > 0) {
            val operation = if (existing == null) {
                OperationData.AddSessionItem(sessionId, productId, quantity)
            } else {
                OperationData.UpdateSessionItem(existing.id, quantity, existing.version)
            }.withOperationIdentity()
            persistAndSend(account, operation, forceWaiting = sessionId < 0) {
                sessionItemDao.setQuantity(sessionId, productId, quantity)
            }
            return
        }
        if (existing == null) return
        persistRemoval(
            account,
            OperationData.DeleteSessionItem(existing.id),
            forceWaiting = sessionId < 0,
        ) {
            sessionItemDao.setQuantity(sessionId, productId, quantity)
        }
    }

    private suspend fun persistAndSend(
        account: Long,
        operation: OperationData,
        forceWaiting: Boolean = false,
        localWrite: suspend () -> Unit,
    ) {
        var operationId = 0L
        val waiting = mustWait(account) || forceWaiting
        transaction.run {
            localWrite()
            operationId = when (operation) {
                is OperationData.AddSessionItem -> pendingOps.queueOperation(
                    OperationType.ADD_SESSION_ITEM, ResourceType.SESSION_ITEM,
                    sessionItemDao.getItem(operation.sessionId, operation.productId)?.id, operation,
                    userId = account,
                )
                is OperationData.UpdateSessionItem -> pendingOps.queueOperation(
                    OperationType.UPDATE_SESSION_ITEM, ResourceType.SESSION_ITEM, operation.itemId, operation,
                    userId = account,
                )
                else -> error("Not an item write")
            }
            if (waiting) pendingOps.markAsWaiting(operationId)
        }
        // WAITING explicitly proves this payload has never been sent.
        if (waiting) return
        // The transaction has committed before network I/O. A process death or
        // cancellation cannot leave a local edit without its replayable intent.
        try {
            val response = itemSender.send(operation)
            val dto = response.body()
            if (response.isSuccessful && dto != null) {
                transaction.run {
                    upsertFromServer(dto)
                    pendingOps.deleteById(operationId)
                }
            }
            // Non-success (including 5xx), or an empty body: retain the outbox
            // entry. Conflict/backoff policy is handled by the replay worker.
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            // Includes a response lost AFTER server commit. Replay uses the
            // already-persisted key, so it does not apply the mutation twice.
        } catch (e: Exception) {
            Log.w(TAG, "Item write remains queued", e)
        }
    }

    suspend fun clearSession(sessionId: Long) = edit(sessionId) { account, listId ->
        requireSameList(asked = sessionId, now = listId)
        persistRemoval(
            account,
            OperationData.ClearSession(listId),
            forceWaiting = listId < 0,
        ) { sessionItemDao.deleteAllInSession(listId) }
    }

    private suspend fun persistRemoval(
        account: Long,
        operation: OperationData,
        forceWaiting: Boolean = false,
        localWrite: suspend () -> Unit,
    ) {
        var id = 0L
        val waiting = mustWait(account) || forceWaiting
        transaction.run {
            localWrite()
            id = when (operation) {
                is OperationData.DeleteSessionItem -> pendingOps.queueOperation(
                    OperationType.DELETE_SESSION_ITEM, ResourceType.SESSION_ITEM, operation.itemId, operation,
                    userId = account)
                is OperationData.ClearSession -> pendingOps.queueOperation(
                    OperationType.CLEAR_SESSION, ResourceType.SESSION, operation.sessionId, operation,
                    userId = account)
                else -> error("Not a removal")
            }
            if (waiting) pendingOps.markAsWaiting(id)
        }
        if (waiting) return
        // Unlike item DELETE, repeating CLEAR after a lost reply could delete
        // newly added remote items. Leave ambiguous clears for review.
        pendingOps.markAsInProgress(id)
        try {
            val response = when (operation) {
                is OperationData.DeleteSessionItem -> api.deleteSessionItem(operation.itemId)
                is OperationData.ClearSession -> api.clearSession(operation.sessionId)
                else -> error("Not a removal")
            }
            if (response.isSuccessful || (operation is OperationData.DeleteSessionItem && response.code() == 404)) {
                pendingOps.deleteById(id)
            } else if ((operation is OperationData.ClearSession && (response.code() == 408 || response.code() >= 500)) ||
                (response.code() in 400..499 && response.code() !in listOf(401, 408, 429))) {
                pendingOps.holdForReview(id, "Server returned ${response.code()}; review required")
            } else {
                pendingOps.markAsFailed(id, "Server returned ${response.code()}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (operation is OperationData.ClearSession) pendingOps.holdForReview(id, "Clear outcome unknown; review server state")
            else pendingOps.markAsFailed(id, e.message ?: "Network failure")
        }
    }

    /**
     * Mirror the server's absolute item state into Room. @Insert(REPLACE) plus
     * the unique (sessionId, productId) index re-keys a locally-created row to
     * the server id in one shot.
     */
    private suspend fun upsertFromServer(dto: GlobalSessionItemDTO) {
        sessionItemDao.insert(
            SessionItemEntity(
                id = dto.id,
                sessionId = dto.session_id,
                productId = dto.product_id,
                quantity = dto.quantity,
                version = dto.version,
            )
        )
    }

    private companion object { const val TAG = "SessionRepository" }
}
