package com.darius.listmanager.data.repository

import androidx.room.withTransaction
import com.darius.listmanager.data.local.AppDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** A local edit and its outbox entry must commit or roll back together. */
fun interface SessionTransaction {
    suspend fun run(block: suspend () -> Unit)

    companion object {
        fun room(database: AppDatabase) = SessionTransaction { block ->
            database.withTransaction { block() }
        }
    }
}

/**
 * Process-wide order between saving an edit, sending it and taking the server's rows.
 *
 * Whoever needs both locks takes [sendLock] first.
 */
object SessionWriteCoordinator {
    /** Held while local rows and the queue change together. Never during a request. */
    val mutex = Mutex()

    /** Held while queued edits are sent, so they go one by one and in order. */
    val sendLock = Mutex()

    /** Set at app start. Without it, only the background worker sends. */
    @Volatile
    var outbox: Outbox = Outbox.None

    private var refreshRefused = false

    /** True once after a refresh was refused because of unsent edits. Call under [mutex]. */
    fun takeRefusedRefresh(): Boolean = refreshRefused.also { refreshRefused = false }

    private val serverIds = ConcurrentHashMap<Long, Long>()

    /** A list made offline got its server id, and its rows moved there. */
    fun sessionPromoted(localId: Long, serverId: Long) {
        serverIds[localId] = serverId
    }

    /** The server id of a list made offline, for an edit that still knows it by the old one. */
    fun serverIdOf(localId: Long): Long? = serverIds[localId]

    /**
     * Replaces local rows with the server's without holding the lock during the request,
     * so edits don't wait for the network. If the rows changed meanwhile, the answer may be
     * older than an edit, so it is thrown away and asked for again.
     *
     * [readLocal] returns null while an unsent edit must not be overwritten. An edit on its
     * way is waited for. One that can't be sent now refuses the refresh, and whoever empties
     * the queue later asks for a new one.
     */
    suspend fun <L : Any, R : Any> replaceWithServerRows(
        readLocal: suspend () -> L?,
        fetch: suspend () -> R?,
        apply: suspend (R) -> Unit,
    ): Boolean {
        while (true) {
            val before = mutex.withLock { readLocal() ?: refused() }
            if (before == null) {
                if (triedMeanwhile(readLocal)) continue else return false
            }
            val fromServer = fetch() ?: return false
            val applied = mutex.withLock {
                val now = readLocal() ?: refused()
                if (now != null && now == before) apply(fromServer)
                now?.let { it == before }
            }
            if (applied == true) return true
            if (applied == null && !triedMeanwhile(readLocal)) return false
        }
    }

    /** An edit can also be sent just before the wait would start, so the rows have the last word. */
    private suspend fun triedMeanwhile(readLocal: suspend () -> Any?): Boolean =
        outbox.awaitTried() || mutex.withLock { readLocal() } != null

    private fun refused(): Nothing? {
        refreshRefused = true
        return null
    }
}
