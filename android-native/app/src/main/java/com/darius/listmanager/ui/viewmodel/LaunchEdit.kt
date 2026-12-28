package com.darius.listmanager.ui.viewmodel

import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.data.repository.EditAccount
import com.darius.listmanager.data.repository.PendingOperationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs an edit to its end even if the screen is left meanwhile. A phrase is matched before its
 * products are saved, and an edit may wait for another change to the lists. It belongs to
 * whoever is signed in now, even if they sign out before it is saved.
 */
internal fun CoroutineScope.launchEdit(block: suspend CoroutineScope.() -> Unit): Job {
    val account = EditAccount(AuthState.userId.value ?: PendingOperationRepository.GUEST_ACCOUNT_ID)
    return launch { withContext(NonCancellable + account, block) }
}
