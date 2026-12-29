package com.darius.listmanager.sync

import androidx.room.withTransaction
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.PendingOperationEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.model.OperationData
import com.darius.listmanager.data.model.OperationType
import com.darius.listmanager.data.model.withOperationIdentity
import com.darius.listmanager.network.GlobalSessionItemDTO
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Takes the server's answer to an add or an update, and puts the edits queued since on top of it.
 * An add can answer with more than this phone knew of, because a teammate added the product too.
 *
 * Called under the write lock.
 */
internal class SessionAcknowledgement(private val database: AppDatabase) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun apply(operation: PendingOperationEntity, dto: GlobalSessionItemDTO) = database.withTransaction {
        val items = database.sessionItemDao()
        val pending = database.pendingOperationDao()
        val local = items.getItem(dto.session_id, dto.product_id)
        val itemIds = setOfNotNull(dto.id, local?.id, operation.resourceId)
        val accountUserId = operation.userId ?: return@withTransaction
        var quantity = dto.quantity
        var removed = false
        val later = pending.getUnfinishedForUser(accountUserId)
            .filter { it.id != operation.id }
            .map { it to runCatching { json.decodeFromString<OperationData>(it.operationData) }.getOrNull() }
            .filter { (_, data) ->
                when (data) {
                    is OperationData.AddSessionItem -> data.sessionId == dto.session_id && data.productId == dto.product_id
                    is OperationData.UpdateSessionItem -> data.itemId in itemIds
                    is OperationData.DeleteSessionItem -> data.itemId in itemIds
                    is OperationData.ClearSession -> data.sessionId == dto.session_id
                    else -> false
                }
            }
        for ((index, entry) in later.withIndex()) {
            val (next, data) = entry
            // Only an edit that was never sent can be changed. The server may already have seen
            // the key of any other.
            val unsent = next.status == "WAITING"
            var type = next.operationType
            val replacement: OperationData = when (data) {
                is OperationData.AddSessionItem -> {
                    quantity += data.quantity
                    continue
                }
                is OperationData.UpdateSessionItem -> {
                    quantity = data.by?.takeIf { unsent }?.let { quantity + it } ?: data.quantity
                    // Others removed what this phone thought was there. The row has to stay if
                    // more edits of it follow.
                    if (quantity <= 0 && data.atLeast == 0 && index == later.lastIndex) {
                        removed = true
                        local?.let { items.deleteById(it.id) }
                        type = OperationType.DELETE_SESSION_ITEM.name
                        OperationData.DeleteSessionItem(dto.id, data.by)
                    } else {
                        quantity = quantity.coerceAtLeast(1)
                        data.copy(itemId = dto.id, version = dto.version, quantity = quantity)
                    }
                }
                is OperationData.DeleteSessionItem -> {
                    val left = data.by?.takeIf { unsent }?.let { quantity + it } ?: 0
                    if (left > 0) {
                        // Nothing was left of what this phone knew, but others added some too.
                        quantity = left
                        type = OperationType.UPDATE_SESSION_ITEM.name
                        OperationData.UpdateSessionItem(dto.id, left, dto.version, by = data.by).withOperationIdentity()
                    } else {
                        removed = true
                        data.copy(itemId = dto.id)
                    }
                }
                else -> { // The list is emptied.
                    removed = true
                    break
                }
            }
            if (unsent && replacement != data) pending.update(next.copy(
                operationType = type, resourceId = dto.id, operationData = json.encodeToString(replacement)))
            // Added again after this, the product is a new row that the server doesn't know yet.
            if (removed) break
        }
        if (!removed) items.insert(SessionItemEntity(
            id = dto.id, sessionId = dto.session_id, productId = dto.product_id,
            quantity = quantity, version = dto.version,
        ))
        pending.markAsCompleted(operation.id)
    }
}
