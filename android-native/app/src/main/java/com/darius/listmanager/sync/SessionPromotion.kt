package com.darius.listmanager.sync

import androidx.room.withTransaction
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.model.OperationData
import com.darius.listmanager.data.repository.SessionWriteCoordinator
import com.darius.listmanager.network.GlobalSessionDTO
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Atomically replaces a temporary offline session id with its server id. */
internal class SessionPromotion(private val database: AppDatabase) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun apply(
        localSessionId: Long,
        accountUserId: Long,
        dto: GlobalSessionDTO,
        requestedClientUuid: String,
        createOperationId: Long,
    ) {
        val promoted = promote(localSessionId, accountUserId, dto, requestedClientUuid, createOperationId)
        if (promoted) SessionWriteCoordinator.sessionPromoted(localSessionId, dto.id)
    }

    /** False when the offline list keeps its id because it was already ordered. */
    private suspend fun promote(
        localSessionId: Long,
        accountUserId: Long,
        dto: GlobalSessionDTO,
        requestedClientUuid: String,
        createOperationId: Long,
    ): Boolean = database.withTransaction {
        val sessions = database.sessionDao()
        val items = database.sessionItemDao()
        val pending = database.pendingOperationDao()
        val local = sessions.getById(localSessionId)

        // The server stores our UUID on a session it creates for us. Any other UUID on a
        // team session means it handed back the list the teammates already have open.
        val joinedTeamList = dto.team_id != null && dto.client_uuid != requestedClientUuid
        if (joinedTeamList) {
            val alreadyOrdered = detachFromTeamList(localSessionId, accountUserId)
            if (alreadyOrdered) {
                // Its PDFs are out, so sending the items again would order them twice, and
                // completing would close the teammates' list. The local copy stays, inactive.
                pending.markAsCompleted(createOperationId)
                return@withTransaction false
            }
        }

        if (local != null && local.id != dto.id) {
            // The UUID is unique. Release it from the temporary row before
            // assigning it to the server row, while keeping the FK parent alive.
            if (local.clientUuid != null) sessions.update(local.copy(clientUuid = null))
            sessions.upsert(
                SessionEntity(
                    id = dto.id,
                    name = dto.name,
                    createdAt = local.createdAt,
                    isActive = local.isActive && dto.is_active,
                    teamId = dto.team_id,
                    accountUserId = if (dto.team_id == null) {
                        accountUserId
                    } else {
                        SessionEntity.TEAM_SHARED_ACCOUNT_ID
                    },
                    clientUuid = dto.client_uuid,
                )
            )
            // When an offline team session joins an already-active server session,
            // both sessions may already hold rows for the same product. Merge
            // overlapping products instead of failing on the unique (sessionId, productId) index.
            val targetByProduct = items.getItems(dto.id).associateBy { it.productId }
            for (localItem in items.getItems(localSessionId)) {
                val existingTarget = targetByProduct[localItem.productId]
                if (existingTarget != null) {
                    items.update(existingTarget.copy(quantity = existingTarget.quantity + localItem.quantity))
                    items.deleteById(localItem.id)
                } else {
                    items.update(localItem.copy(sessionId = dto.id))
                }
            }
        } else if (sessions.getById(dto.id) == null) {
            sessions.upsert(
                SessionEntity(
                    id = dto.id,
                    name = dto.name,
                    isActive = dto.is_active,
                    teamId = dto.team_id,
                    accountUserId = if (dto.team_id == null) {
                        accountUserId
                    } else {
                        SessionEntity.TEAM_SHARED_ACCOUNT_ID
                    },
                    clientUuid = dto.client_uuid,
                )
            )
        }

        pending.getUnfinishedForUser(accountUserId).forEach { operation ->
            val data = runCatching {
                json.decodeFromString<OperationData>(operation.operationData)
            }.getOrNull() ?: return@forEach
            val replacement = when (data) {
                is OperationData.AddSessionItem -> if (data.sessionId == localSessionId) {
                    data.copy(sessionId = dto.id)
                } else data
                is OperationData.ClearSession -> if (data.sessionId == localSessionId) {
                    data.copy(sessionId = dto.id)
                } else data
                is OperationData.CompleteSession -> if (data.sessionId == localSessionId) {
                    data.copy(sessionId = dto.id)
                } else data
                else -> data
            }
            val sessionResource = operation.resourceId == localSessionId &&
                operation.resourceType == "SESSION"
            if (replacement != data || sessionResource) {
                pending.update(
                    operation.copy(
                        resourceId = if (sessionResource) dto.id else operation.resourceId,
                        operationData = json.encodeToString(replacement),
                    )
                )
            }
        }

        if (local != null && local.id != dto.id) sessions.deleteById(localSessionId)
        // Same transaction, so a crash cannot replay the creation after the queue was rewritten.
        pending.markAsCompleted(createOperationId)
        true
    }

    /**
     * Reduces the offline session's queue to what may touch a list other people use: one add
     * per product, with the quantity the phone ended up with. Clearing, removing or setting a
     * quantity was meant for the offline list only.
     *
     * Returns true, with nothing left to send, when the offline session was already completed.
     */
    private suspend fun detachFromTeamList(localSessionId: Long, accountUserId: Long): Boolean {
        val pending = database.pendingOperationDao()
        val queued = pending.getUnfinishedForUser(accountUserId).mapNotNull { operation ->
            runCatching { json.decodeFromString<OperationData>(operation.operationData) }
                .getOrNull()?.let { operation to it }
        }
        val completed = queued.any { (_, data) ->
            data is OperationData.CompleteSession && data.sessionId == localSessionId
        }
        val remaining = database.sessionItemDao().getItems(localSessionId)
            .associate { it.productId to it.quantity }
            .toMutableMap()
        val offlineItemIds = mutableSetOf<Long>()

        for ((operation, data) in queued) {
            when (data) {
                is OperationData.AddSessionItem -> if (data.sessionId == localSessionId) {
                    operation.resourceId?.let(offlineItemIds::add)
                    val quantity = if (completed) null else remaining.remove(data.productId)
                    if (quantity == null) {
                        pending.deleteById(operation.id)
                    } else {
                        // Never sent: it was waiting behind the creation, so its key is unused.
                        pending.update(
                            operation.copy(operationData = json.encodeToString<OperationData>(data.copy(quantity = quantity)))
                        )
                    }
                }
                is OperationData.UpdateSessionItem ->
                    if (data.itemId in offlineItemIds) pending.deleteById(operation.id)
                is OperationData.DeleteSessionItem ->
                    if (data.itemId in offlineItemIds) pending.deleteById(operation.id)
                is OperationData.ClearSession ->
                    if (data.sessionId == localSessionId) pending.deleteById(operation.id)
                is OperationData.CompleteSession ->
                    if (data.sessionId == localSessionId) pending.deleteById(operation.id)
                else -> Unit
            }
        }
        return completed
    }
}
