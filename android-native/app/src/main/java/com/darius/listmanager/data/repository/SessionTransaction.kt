package com.darius.listmanager.data.repository

import androidx.room.withTransaction
import com.darius.listmanager.data.local.AppDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A local edit and its outbox entry must commit or roll back together. */
fun interface SessionTransaction {
    suspend fun run(block: suspend () -> Unit)

    companion object {
        fun room(database: AppDatabase) = SessionTransaction { block ->
            database.withTransaction { block() }
        }
    }
}

/** All repository instances and the background sender share this process lock. */
object SessionWriteCoordinator {
    val mutex = Mutex()

    /**
     * Replaces local rows with the server's without holding the lock during the request,
     * so edits don't wait for the network. If the rows changed meanwhile, the answer may be
     * older than an edit, so it is thrown away and asked for again.
     *
     * [readLocal] returns null while an unsent edit must not be overwritten.
     */
    suspend fun <L : Any, R : Any> replaceWithServerRows(
        readLocal: suspend () -> L?,
        fetch: suspend () -> R?,
        apply: suspend (R) -> Unit,
    ): Boolean {
        while (true) {
            val before = mutex.withLock { readLocal() } ?: return false
            val fromServer = fetch() ?: return false
            mutex.withLock {
                val now = readLocal() ?: return false
                if (now == before) {
                    apply(fromServer)
                    return true
                }
            }
        }
    }
}
