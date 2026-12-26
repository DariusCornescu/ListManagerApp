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
 * Runs an edit to its end even if the screen is left meanwhile. An edit may wait for an earlier
 * one to be sent, and until its turn comes it is saved nowhere. It belongs to whoever is
 * signed in now, even if they sign out before it is saved.
 */
internal fun CoroutineScope.launchEdit(block: suspend CoroutineScope.() -> Unit): Job {
    val account = EditAccount(AuthState.userId.value ?: PendingOperationRepository.GUEST_ACCOUNT_ID)
    return launch { withContext(NonCancellable + account, block) }
}
