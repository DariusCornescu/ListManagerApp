package com.darius.listmanager.data.websocket

import com.darius.listmanager.data.workspace.InventoryEvents
import com.darius.listmanager.data.workspace.SessionEvents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class LiveEventsTest {

    private fun item(id: Long) = WebSocketMessage.SessionCleared(id)

    /** Collects into a channel from before the first publish. */
    private fun <T> kotlinx.coroutines.CoroutineScope.record(flow: Flow<T>): Pair<Channel<T>, kotlinx.coroutines.Job> {
        val seen = Channel<T>(Channel.UNLIMITED)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { seen.send(it) } }
        return seen to job
    }

    private suspend fun <T> Channel<T>.drain(): List<T> = buildList {
        while (true) add(withTimeoutOrNull(100) { receive() } ?: break)
    }

    private suspend fun countPulls(events: LiveEvents, during: suspend () -> Unit = {}): Int {
        var pulls = 0
        withTimeoutOrNull(400) {
            kotlinx.coroutines.coroutineScope {
                launch { events.collectResyncs(settleMillis = 20) { pulls++ } }
                during()
            }
        }
        return pulls
    }

    // ===== Delivery =====

    @Test fun burst_deliversEveryMessage() = runBlocking {
        val events = LiveEvents()
        val (seen, job) = record(events.messages)

        (1L..50L).forEach { events.publish(item(it)) }

        assertEquals((1L..50L).map(::item), seen.drain())
        assertEquals(0, countPulls(events))
        job.cancel()
    }

    @Test fun equalMessages_areBothDelivered() = runBlocking {
        val events = LiveEvents()
        val (seen, job) = record(events.messages)

        events.publish(item(1))
        events.publish(item(1))

        assertEquals(listOf(item(1), item(1)), seen.drain())
        job.cancel()
    }

    @Test fun newCollector_getsNoOldMessage() = runBlocking {
        val events = LiveEvents()
        val (first, firstJob) = record(events.messages)
        events.publish(item(1))
        first.drain()
        firstJob.cancel()

        val (second, secondJob) = record(events.messages)

        assertNull(withTimeoutOrNull(100) { second.receive() })
        secondJob.cancel()
    }

    // ===== Missed messages =====

    @Test fun messageWithoutACollector_asksForAPullLater() = runBlocking {
        val events = LiveEvents()

        events.publish(item(1))

        assertEquals(1, countPulls(events))
    }

    @Test fun overflow_asksForAPull() = runBlocking {
        val events = LiveEvents(capacity = 2)
        val release = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { events.messages.collect { release.await() } }

        (1L..10L).forEach { events.publish(item(it)) }

        assertEquals(1, countPulls(events))
        job.cancel()
    }

    @Test fun requestDuringAPull_runsOneMorePull() = runBlocking {
        val events = LiveEvents()
        var pulls = 0
        val job = launch {
            events.collectResyncs(settleMillis = 10) {
                if (++pulls == 1) repeat(5) { events.requestResync() }
            }
        }

        events.requestResync()
        delay(200)

        assertEquals(2, pulls)
        job.cancel()
    }

    // ===== Service signals =====

    private fun drainedService(): WebSocketService = WebSocketService.getInstance().also {
        runBlocking { countPulls(it.events) }
    }

    @Test fun reconnect_pulls() = runBlocking {
        val service = drainedService()

        val pulls = countPulls(service.events) {
            service.publishState(WebSocketState.Disconnected)
            service.publishState(WebSocketState.Connecting)
            service.publishState(WebSocketState.Connected)
        }

        assertEquals(1, pulls)
    }

    @Test fun returnToForeground_pullsOnceEvenWithAReconnect() = runBlocking {
        val service = drainedService()

        val pulls = countPulls(service.events) {
            service.setForeground(true)
            service.publishState(WebSocketState.Connected)
        }

        assertEquals(1, pulls)
        service.setForeground(false)
    }

    // ===== What a pull does =====

    @Test fun pull_withoutASessionScreen_readsTheSessionItself() = runBlocking {
        val (inventory, job) = record(InventoryEvents.refreshRequests)
        var syncs = 0
        var sessionPulls = 0

        pullMissedState(loggedIn = true, syncNow = { syncs++ }, pullSession = { sessionPulls++ })

        assertEquals(1, syncs)
        assertEquals(1, sessionPulls)
        assertEquals(1, inventory.drain().size)
        job.cancel()
    }

    @Test fun pull_withASessionScreen_signalsItInstead() = runBlocking {
        val (session, job) = record(SessionEvents.refreshRequests)
        var sessionPulls = 0

        pullMissedState(loggedIn = true, syncNow = {}, pullSession = { sessionPulls++ })

        assertEquals(0, sessionPulls)
        assertEquals(1, session.drain().size)
        job.cancel()
    }

    @Test fun pull_loggedOut_doesNothing() = runBlocking {
        var calls = 0

        pullMissedState(loggedIn = false, syncNow = { calls++ }, pullSession = { calls++ })

        assertEquals(0, calls)
    }

    // ===== Coalescing =====

    @Test fun burstOfItemMessages_refreshesAtMostTwice() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val refreshed = mutableListOf<Long>()
        val refresh = CoalescedRefresh(this) { refreshed += it; release.await() }

        refresh.request(7)
        delay(10)
        repeat(20) { refresh.request(7) }
        release.complete(Unit)
        delay(50)

        assertEquals(listOf(7L, 7L), refreshed)
    }
}
