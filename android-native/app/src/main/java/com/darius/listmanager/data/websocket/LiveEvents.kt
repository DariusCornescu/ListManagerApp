package com.darius.listmanager.data.websocket

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * The live messages as events: each is delivered once, equal ones included, and a new
 * collector gets no old ones. Whatever can't be delivered asks for a resync instead,
 * which waits until somebody is there to run it.
 */
internal class LiveEvents(capacity: Int = BUFFER_CAPACITY) {
    private val stream = MutableSharedFlow<WebSocketMessage>(extraBufferCapacity = capacity)
    private val resyncs = Channel<Unit>(Channel.CONFLATED)

    val messages: SharedFlow<WebSocketMessage> = stream.asSharedFlow()

    /** Never blocks, because it runs on OkHttp's reader thread. */
    fun publish(message: WebSocketMessage) {
        // Without a collector tryEmit succeeds and throws the message away.
        if (stream.subscriptionCount.value == 0 || !stream.tryEmit(message)) requestResync()
    }

    fun requestResync() {
        resyncs.trySend(Unit)
    }

    /** Runs one pull for all the requests that arrive close together. */
    suspend fun collectResyncs(settleMillis: Long = SETTLE_MILLIS, pull: suspend () -> Unit) {
        for (request in resyncs) {
            // Returning to the app is usually followed at once by a reconnect.
            delay(settleMillis)
            resyncs.tryReceive()
            pull()
        }
    }

    companion object {
        const val BUFFER_CAPACITY = 256
        const val SETTLE_MILLIS = 500L
    }
}
