package com.darius.listmanager.repository

import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.repository.OutboxSender
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.SessionRepository
import com.darius.listmanager.data.repository.SessionTransaction
import com.darius.listmanager.data.repository.SessionWriteCoordinator
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.sync.SyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.robolectric.RuntimeEnvironment

/** Edits a list as the running app does: each one is saved, then sent in the background. */
class SendingList(db: AppDatabase, api: ListManagerApi, scope: CoroutineScope, userId: Long) {
    private val service = SyncService(RuntimeEnvironment.getApplication(), db, api, currentUserId = { userId })
    val outbox = OutboxSender(scope) {
        service.syncPendingOperations(skipBackoff = true, refreshWhenDone = false)
    }
    val edits = SessionRepository(
        db.sessionDao(), db.sessionItemDao(), outbox,
        PendingOperationRepository(db.pendingOperationDao()) { userId }, SessionTransaction.room(db),
        currentUserId = { userId },
    )

    /** Makes the edits and waits until they were sent or failed. */
    suspend fun send(edit: suspend SessionRepository.() -> Unit) {
        edits.edit()
        outbox.awaitTried()
    }
}

/** Runs [block] and waits for its edits. The app-wide outbox is the list's meanwhile. */
suspend fun AppDatabase.sending(
    api: ListManagerApi,
    userId: Long = 0L,
    block: suspend SendingList.() -> Unit,
) {
    val scope = CoroutineScope(Job() + Dispatchers.IO)
    val before = SessionWriteCoordinator.outbox
    try {
        val list = SendingList(this, api, scope, userId)
        SessionWriteCoordinator.outbox = list.outbox
        list.block()
        list.outbox.awaitTried()
    } finally {
        SessionWriteCoordinator.outbox = before
        scope.cancel()
    }
}
