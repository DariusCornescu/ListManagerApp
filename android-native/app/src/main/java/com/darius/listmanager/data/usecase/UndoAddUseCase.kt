package com.darius.listmanager.data.usecase

import com.darius.listmanager.data.repository.SessionRepository

/**
 * Takes back one add from a shared list. It removes only what this add put there, because
 * someone else may have added to the same product since. If the product is already gone,
 * there's nothing to take back.
 */
class UndoAddUseCase(private val sessionRepository: SessionRepository) {
    suspend fun execute(sessionId: Long, productId: Long, added: Int) =
        sessionRepository.changeItemQuantity(sessionId, productId, -added)
}
