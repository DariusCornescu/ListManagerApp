package com.darius.listmanager.data.repository

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The account that started an edit, for everything the edit writes. Someone else may be signed
 * in by the time its turn comes, or between two products of the same phrase.
 */
class EditAccount(val id: Long) : AbstractCoroutineContextElement(EditAccount) {
    companion object Key : CoroutineContext.Key<EditAccount>
}

/** Read it before waiting for the write lock. */
internal suspend fun editAccountOr(signedIn: () -> Long): Long =
    currentCoroutineContext()[EditAccount]?.id ?: signedIn()
