package com.darius.listmanager.ui.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs an edit to its end even if the screen is left meanwhile. An edit may wait for an earlier
 * one to be sent, and until its turn comes it is saved nowhere.
 */
internal fun CoroutineScope.launchEdit(block: suspend CoroutineScope.() -> Unit): Job =
    launch { withContext(NonCancellable, block) }
