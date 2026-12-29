package com.darius.listmanager.data.repository

import com.darius.listmanager.data.local.dao.SessionDao
import com.darius.listmanager.data.local.dao.SessionItemDao
import com.darius.listmanager.data.local.dao.SessionItemWithProduct
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.model.OperationData
import com.darius.listmanager.data.model.OperationType
import com.darius.listmanager.data.model.ResourceType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Room is the local source of truth. An edit saves the row and its queue entry together and
 * returns; [outbox] sends the queue in order, and other devices hear about it from the server.
 *
 * - POSITIVE ids are the server's. NEGATIVE ids are local, and are replaced when the server
 *   answers, so an edit reads the row, its version and the list's id inside [mutex].
 * - An entry stays queued until the server's answer is saved with it in one transaction.
 * - WAITING marks an entry queued behind another one: it was never sent, so the answer to the
 *   earlier one may still correct its id and version (see SessionAcknowledgement).
 */
class SessionRepository(
    private val sessionDao: SessionDao,
    private val sessionItemDao: SessionItemDao,
    private val outbox: Outbox = SessionWriteCoordinator.outbox,
    private val pendingOps: PendingOperationRepository,
    private val transaction: SessionTransaction,
    private val currentUserId: () -> Long? = { AuthState.userId.value },
) {
    private val mutex = SessionWriteCoordinator.mutex

    private fun accountScope(): Long =
        currentUserId() ?: SessionEntity.GUEST_ACCOUNT_ID

    /**
     * Runs [block] once earlier edits are done. It gets the account that made the edit, because
     * someone else may be signed in after the wait, and the id the list has by then.
     */
    private suspend fun edit(sessionId: Long, block: suspend (account: Long, listId: Long) -> Unit) {
        val account = editAccountOr(::accountScope)
        mutex.withLock { block(account, currentId(sessionId)) }
        outbox.requestSend()
    }

    /**
     * For edits of the whole list. An offline list can join the one its teammates have open, and
     * emptying or closing theirs is not what was asked.
     */
    private fun requireSameList(asked: Long, now: Long) =
        check(asked == now) { "List $asked became $now before the edit" }

    /** Behind unsent work, or until the account that made it signs in again. */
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
        val session = mutex.withLock { getOrCreateActiveSession(account, teamId) }
        if (session.id < 0) outbox.requestSend()
        return session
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

    /**
     * Closes the list here and queues it for the server. Waits a little for the answer, because
     * the next list comes from the server and until then it would be made on the phone.
     */
    suspend fun completeSessionWriteThrough(sessionId: Long, waitMillis: Long = COMPLETION_WAIT_MILLIS) {
        edit(sessionId) { account, listId ->
            requireSameList(asked = sessionId, now = listId)
            persist(account, listId, OperationType.COMPLETE_SESSION, OperationData.CompleteSession(listId)) {
                sessionDao.completeSession(listId)
            }
        }
        withTimeoutOrNull(waitMillis) { outbox.awaitTried() }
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
        persist(
            account, listId, OperationType.ADD_SESSION_ITEM,
            OperationData.AddSessionItem(listId, productId, quantity), productId,
        ) { sessionItemDao.addOrIncrement(listId, productId, quantity) }
    }

    suspend fun setItemQuantity(sessionId: Long, productId: Long, quantity: Int) = edit(sessionId) { account, listId ->
        writeQuantity(account, listId, productId, quantity)
    }

    /**
     * Adds [by] to what the list holds once this edit's turn comes, so quick taps all count.
     * Does nothing if the product is gone. The quantity stops at [atLeast]; 0 removes the product.
     * The change itself is queued too, for when the server turns out to hold more than this phone knew.
     */
    suspend fun changeItemQuantity(
        sessionId: Long,
        productId: Long,
        by: Int,
        atLeast: Int = 0,
    ) = edit(sessionId) { account, listId ->
        val before = sessionItemDao.getItem(listId, productId)?.quantity ?: return@edit
        val quantity = (before + by).coerceAtLeast(atLeast)
        if (quantity != before) writeQuantity(account, listId, productId, quantity, by = quantity - before, atLeast)
    }

    /** By product, because a new row gets another id when the server answers. */
    suspend fun deleteItem(sessionId: Long, productId: Long) = setItemQuantity(sessionId, productId, 0)

    private suspend fun writeQuantity(
        account: Long,
        listId: Long,
        productId: Long,
        quantity: Int,
        by: Int? = null,
        atLeast: Int = 0,
    ) {
        val existing = sessionItemDao.getItem(listId, productId)
        val (type, operation) = when {
            existing != null && quantity > 0 -> OperationType.UPDATE_SESSION_ITEM to
                OperationData.UpdateSessionItem(existing.id, quantity, existing.version, by = by, atLeast = atLeast)
            existing != null -> OperationType.DELETE_SESSION_ITEM to OperationData.DeleteSessionItem(existing.id, by)
            quantity > 0 -> OperationType.ADD_SESSION_ITEM to
                OperationData.AddSessionItem(listId, productId, quantity)
            else -> return
        }
        persist(account, listId, type, operation, productId) {
            sessionItemDao.setQuantity(listId, productId, quantity)
        }
    }

    suspend fun clearSession(sessionId: Long) = edit(sessionId) { account, listId ->
        requireSameList(asked = sessionId, now = listId)
        persist(account, listId, OperationType.CLEAR_SESSION, OperationData.ClearSession(listId)) {
            sessionItemDao.deleteAllInSession(listId)
        }
    }

    /** The local change and its queue entry, both or neither. [productId] is set for one product's edits. */
    private suspend fun persist(
        account: Long,
        listId: Long,
        type: OperationType,
        operation: OperationData,
        productId: Long? = null,
        localWrite: suspend () -> Unit,
    ) {
        val waiting = listId < 0 || mustWait(account)
        transaction.run {
            val rowBefore = productId?.let { sessionItemDao.getItem(listId, it)?.id }
            localWrite()
            val rowId = rowBefore ?: productId?.let { sessionItemDao.getItem(listId, it)?.id }
            val operationId = pendingOps.queueOperation(
                type,
                if (productId == null) ResourceType.SESSION else ResourceType.SESSION_ITEM,
                if (productId == null) listId else rowId,
                operation,
                userId = account,
            )
            if (waiting) pendingOps.markAsWaiting(operationId)
        }
    }

    private companion object { const val COMPLETION_WAIT_MILLIS = 10_000L }
}
