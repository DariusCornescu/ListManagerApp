package com.darius.listmanager.data.websocket

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Turns a burst of requests into at most the running refresh and one more after it.
 * Not thread safe: call it from the scope's single thread.
 */
internal class CoalescedRefresh(
    private val scope: CoroutineScope,
    private val refresh: suspend (id: Long) -> Unit,
) {
    private val waiting = LinkedHashSet<Long>()
    private var worker: Job? = null

    fun request(id: Long) {
        waiting += id
        if (worker?.isActive == true) return
        worker = scope.launch {
            while (waiting.isNotEmpty()) {
                val next = waiting.first()
                waiting -= next
                refresh(next)
            }
        }
    }
}
