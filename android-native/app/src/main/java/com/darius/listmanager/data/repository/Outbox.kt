package com.darius.listmanager.data.repository

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Sends saved edits. Saving never waits for it, so a weak signal can't hold up the next edit. */
interface Outbox {
    /** Something was queued. Returns at once. */
    fun requestSend()

    /** Waits until everything requested so far was tried. False when there was nothing to wait for. */
    suspend fun awaitTried(): Boolean

    /** Leaves the queue to the background worker. */
    object None : Outbox {
        override fun requestSend() = Unit
        override suspend fun awaitTried() = false
    }
}

/** One send at a time. Requests made during a send are covered by one more send after it. */
class OutboxSender(scope: CoroutineScope, private val send: suspend () -> Unit) : Outbox {
    private val requested = MutableStateFlow(0L)
    private val tried = MutableStateFlow(0L)

    init {
        scope.launch {
            requested.collect { request ->
                if (request == 0L) return@collect
                try {
                    send()
                } catch (e: CancellationException) {
                    // One canceled request must not end sending for good.
                    currentCoroutineContext().ensureActive()
                } catch (e: Exception) {
                    Log.e("OutboxSender", "Sending failed; the edits stay queued", e)
                }
                tried.value = request
            }
        }
    }

    override fun requestSend() = requested.update { it + 1 }

    override suspend fun awaitTried(): Boolean {
        val target = requested.value
        if (tried.value >= target) return false
        tried.first { it >= target }
        return true
    }
}
