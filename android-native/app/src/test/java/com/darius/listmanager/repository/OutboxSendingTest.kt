package com.darius.listmanager.repository

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.model.SyncResult
import com.darius.listmanager.data.repository.OutboxSender
import com.darius.listmanager.data.workspace.SessionEvents
import com.darius.listmanager.data.workspace.SessionSnapshotStore
import com.darius.listmanager.network.*
import com.darius.listmanager.sync.ReviewOutcome
import com.darius.listmanager.sync.SyncReviewResolver
import com.darius.listmanager.sync.SyncService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import retrofit2.Response
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** Saving and sending are separate: an edit never waits for the request of another one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class OutboxSendingTest {
    private lateinit var db: AppDatabase
    private val server = Server()

    /** Keeps the rows of list 10. A request for which [gate] is set waits for it, once. */
    private class Server private constructor(unused: ListManagerApi) : ListManagerApi by unused {
        constructor() : this(
            Proxy.newProxyInstance(ListManagerApi::class.java.classLoader, arrayOf(ListManagerApi::class.java)) { _, m, _ ->
                error("Unexpected API call: ${m.name}")
            } as ListManagerApi
        )

        val rows = Collections.synchronizedMap(linkedMapOf<Long, GlobalSessionItemDTO>())
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val keys: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        val asked = CompletableDeferred<Unit>()
        @Volatile var gate: CompletableDeferred<Unit>? = null
        @Volatile var failure: Exception? = null
        private var nextId = 500L

        private suspend fun arrive(what: String) {
            log += what
            failure?.let { throw it }
            gate?.let { waiting -> asked.complete(Unit); waiting.await(); gate = null }
        }

        override suspend fun addSessionItem(sessionId: Long, request: AddItemRequest): Response<GlobalSessionItemDTO> {
            keys += request.idempotency_key
            arrive("add ${request.product_id}")
            val old = rows.values.firstOrNull { it.product_id == request.product_id }
            val row = old?.copy(quantity = old.quantity + request.quantity, version = old.version + 1)
                ?: dto(nextId++, request.product_id, request.quantity, 1)
            rows[row.id] = row
            return Response.success(row)
        }

        override suspend fun updateSessionItem(itemId: Long, request: UpdateItemRequest): Response<GlobalSessionItemDTO> {
            arrive("update $itemId")
            val row = rows[itemId] ?: return Response.error(404, "gone".toResponseBody())
            if (row.version != request.version) return Response.error(409, "stale".toResponseBody())
            return Response.success(row.copy(quantity = request.quantity, version = row.version + 1).also { rows[itemId] = it })
        }

        override suspend fun deleteSessionItem(itemId: Long): Response<Unit> {
            arrive("delete $itemId")
            rows.remove(itemId)
            return Response.success(Unit)
        }

        override suspend fun clearSession(sessionId: Long): Response<Unit> {
            arrive("clear")
            rows.clear()
            return Response.success(Unit)
        }

        override suspend fun completeSession(sessionId: Long): Response<CompleteSessionResponse> {
            arrive("complete")
            val closed = GlobalSessionDTO(
                id = sessionId, name = "List", is_active = false, created_at = "2026-06-10T00:00:00",
                completed_at = "2026-06-10T00:01:00", version = 1, owner_user_id = 0, team_id = null,
            )
            return Response.success(CompleteSessionResponse(closed, emptyMap(), 0, 0))
        }

        override suspend fun getSessionItems(sessionId: Long): Response<List<GlobalSessionItemDTO>> {
            arrive("items")
            return Response.success(rows.values.toList())
        }

        fun dto(id: Long, productId: Long, quantity: Int, version: Int) = GlobalSessionItemDTO(
            id = id, session_id = 10, product_id = productId, quantity = quantity, version = version,
            created_at = "2026-06-10T00:00:00", updated_at = "2026-06-10T00:00:00",
            product_name = null, distributor_name = null,
        )

        suspend fun awaitRequest() = withTimeout(5_000) { asked.await() }

        fun quantities() = rows.values.associate { it.product_id to it.quantity }
    }

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        db.distributorDao().insert(DistributorEntity(1, "Supplier"))
        db.productDao().insert(ProductEntity(7, "First", 1))
        db.productDao().insert(ProductEntity(8, "Second", 1))
        db.sessionDao().insert(SessionEntity(id = 10))
        Unit
    }

    @After fun close() = db.close()

    private suspend fun onPhone() = db.sessionItemDao().getItems(10).associate { it.productId to it.quantity }
    private suspend fun queue() = db.pendingOperationDao().getUnfinished()

    /** On the phone and on the server, with nothing left to send. */
    private suspend fun existingRow(quantity: Int, version: Int = 1) {
        server.rows[300] = server.dto(300, 7, quantity, version)
        db.sessionItemDao().insert(SessionItemEntity(300, 10, 7, quantity, version))
    }

    /** The background worker, at a time when nothing it scheduled itself is due. */
    private fun worker() = SyncService(RuntimeEnvironment.getApplication(), db, server, currentUserId = { 0L })

    @Test fun aNewEditIsSaved_whileAnEarlierOneIsBeingSent() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        db.sending(server) {
            edits.addOrIncrementItem(10, 7, 3)
            server.awaitRequest()
            withTimeout(5_000) { edits.addOrIncrementItem(10, 8, 2) }
            assertEquals(mapOf(7L to 3, 8L to 2), onPhone())
            assertEquals(listOf("add 7"), server.log)
            answer.complete(Unit)
        }
        assertEquals(listOf("add 7", "add 8"), server.log)
        assertEquals(mapOf(7L to 3, 8L to 2), server.quantities())
        assertEquals(server.quantities(), onPhone())
        assertTrue(queue().isEmpty())
    }

    @Test fun editsDuringAnUpdate_areBasedOnItsAnswer() = runBlocking {
        existingRow(quantity = 1)
        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        db.sending(server) {
            edits.setItemQuantity(10, 7, 2)
            server.awaitRequest()
            edits.changeItemQuantity(10, 7, by = 1)
            edits.changeItemQuantity(10, 7, by = 1)
            answer.complete(Unit)
        }
        assertEquals(mapOf(7L to 4), server.quantities())
        assertEquals(4 to 4, db.sessionItemDao().getItem(10, 7)!!.let { it.quantity to it.version })
        assertTrue(queue().isEmpty())
    }

    /** A teammate has 5 of the product that this phone doesn't know of, while its add of 2 is sent. */
    private suspend fun afterAnAddOnTopOfATeammates(edit: suspend SendingList.() -> Unit) {
        server.rows[300] = server.dto(300, 7, 5, version = 1)
        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        db.sending(server) {
            edits.addOrIncrementItem(10, 7, 2)
            server.awaitRequest()
            edit()
            answer.complete(Unit)
        }
        assertEquals("the phone and the server agree", server.quantities(), onPhone())
        assertTrue(queue().isEmpty())
    }

    @Test fun undoingAnAddOnItsWay_keepsWhatATeammateAdded() = runBlocking {
        afterAnAddOnTopOfATeammates { edits.changeItemQuantity(10, 7, by = -2) }
        assertEquals(mapOf(7L to 5), server.quantities())
    }

    @Test fun tapsDuringAnAdd_countOnTopOfWhatATeammateAdded() = runBlocking {
        afterAnAddOnTopOfATeammates {
            edits.changeItemQuantity(10, 7, by = 1)
            edits.addOrIncrementItem(10, 7, 3)
            edits.changeItemQuantity(10, 7, by = -1, atLeast = 1)
        }
        assertEquals(mapOf(7L to 10), server.quantities())
    }

    @Test fun undoingAfterMinus_takesBackOnlyWhatThisPhoneAdded() = runBlocking {
        afterAnAddOnTopOfATeammates {
            edits.changeItemQuantity(10, 7, by = -1, atLeast = 1)
            edits.changeItemQuantity(10, 7, by = -2)
        }
        assertEquals(mapOf(7L to 5), server.quantities())
    }

    /** This phone still shows 3 of a product that a teammate has removed, and adds 2. */
    private suspend fun afterAnAddToARemovedProduct(edit: suspend SendingList.() -> Unit) {
        db.sessionItemDao().insert(SessionItemEntity(300, 10, 7, 3, 1))
        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        db.sending(server) {
            edits.addOrIncrementItem(10, 7, 2)
            server.awaitRequest()
            edit()
            answer.complete(Unit)
        }
        assertEquals("the phone and the server agree", server.quantities(), onPhone())
        assertTrue(queue().isEmpty())
    }

    @Test fun undoingAnAdd_doesntBringBackARemovedProduct() = runBlocking {
        afterAnAddToARemovedProduct { edits.changeItemQuantity(10, 7, by = -2) }
        assertTrue(server.rows.isEmpty())
    }

    @Test fun minusStillStopsAtOne_whenTheServerHasLess() = runBlocking {
        afterAnAddToARemovedProduct { repeat(3) { edits.changeItemQuantity(10, 7, by = -1, atLeast = 1) } }
        assertEquals(mapOf(7L to 1), server.quantities())
    }

    @Test fun undoneThenChanged_countsBoth() = runBlocking {
        afterAnAddOnTopOfATeammates {
            edits.changeItemQuantity(10, 7, by = -2)
            edits.addOrIncrementItem(10, 7, 1)
            edits.changeItemQuantity(10, 7, by = 1)
        }
        assertEquals(mapOf(7L to 7), server.quantities())
    }

    @Test fun removingAProductDuringItsAdd_removesTheTeammatesToo() = runBlocking {
        afterAnAddOnTopOfATeammates { edits.deleteItem(10, 7) }
        assertTrue(server.rows.isEmpty())
    }

    @Test fun aProductAddedWhileTheListIsEmptied_stays() = runBlocking {
        existingRow(quantity = 5)
        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        db.sending(server) {
            edits.clearSession(10)
            server.awaitRequest()
            edits.addOrIncrementItem(10, 7, 2)
            answer.complete(Unit)
        }
        assertEquals(listOf("clear", "add 7"), server.log)
        assertEquals(mapOf(7L to 2), server.quantities())
        assertEquals(mapOf(7L to 2), onPhone())
    }

    @Test fun theWorkerAlsoSendsWhatIsAddedWhileItRuns() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        server.failure = IOException("offline")
        db.sending(server) { edits.addOrIncrementItem(10, 7, 3) }
        server.failure = null
        server.gate = answer
        val run = async(Dispatchers.IO) { worker().syncPendingOperations() }
        server.awaitRequest()
        // Behind the worker, so this list's own sender finds nothing left.
        db.sending(server) {
            edits.addOrIncrementItem(10, 8, 1)
            answer.complete(Unit)
            assertTrue(run.await() is SyncResult.Success)
            assertTrue(queue().isEmpty())
        }
        assertEquals(listOf("add 7", "add 7", "add 8"), server.log)
    }

    @Test fun aRefreshWaitsForAnEditOnItsWay() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        db.sending(server) {
            edits.addOrIncrementItem(10, 7, 3)
            server.awaitRequest()
            server.rows[400] = server.dto(400, 8, 9, 1)
            val refresh = async(start = CoroutineStart.UNDISPATCHED) {
                SessionSnapshotStore(db).refresh(10) { server.getSessionItems(10) }
            }
            answer.complete(Unit)
            assertTrue(withTimeout(5_000) { refresh.await() })
        }
        assertEquals("items", server.log.last())
        assertEquals(mapOf(7L to 3, 8L to 9), onPhone())
    }

    @Test fun aRefusedRefresh_isAskedForAgainOnceTheQueueIsEmpty() = runBlocking {
        val refreshes = AtomicInteger()
        val listening = launch(start = CoroutineStart.UNDISPATCHED, context = Dispatchers.Unconfined) {
            SessionEvents.refreshRequests.collect { refreshes.incrementAndGet() }
        }
        db.sending(server) { send { addOrIncrementItem(10, 8, 1) } }
        val afterAnOrdinaryEdit = refreshes.get()

        server.failure = IOException("offline")
        db.sending(server) {
            send { addOrIncrementItem(10, 7, 3) }
            assertFalse(SessionSnapshotStore(db).refresh(10) { error("Asked despite the unsent edit") })
            server.failure = null
            outbox.requestSend()
        }
        assertEquals(afterAnOrdinaryEdit + 1, refreshes.get())
        listening.cancel()
    }

    @Test fun triesWithTheAppOpen_dontMakeTheWorkerWaitLonger() = runBlocking {
        server.failure = IOException("offline")
        db.sending(server) { repeat(5) { send { addOrIncrementItem(10, 7, 1) } } }
        assertEquals(5, server.log.size)
        assertEquals(1, server.keys.toSet().size)

        server.failure = null
        assertTrue(worker().syncPendingOperations() is SyncResult.Success)
        assertEquals(mapOf(7L to 5), server.quantities())
    }

    @Test fun aNewEditDoesntWaitOutTheWorkersDelay() = runBlocking {
        server.failure = IOException("offline")
        db.sending(server) { send { addOrIncrementItem(10, 7, 1) } }
        worker().syncPendingOperations()
        server.failure = null
        assertTrue("the worker waits", worker().syncPendingOperations() is SyncResult.Error)

        db.sending(server) { send { addOrIncrementItem(10, 8, 1) } }
        assertEquals(mapOf(7L to 1, 8L to 1), server.quantities())
    }

    @Test fun emptyingTheListWithoutAConnection_needsNoDecision() = runBlocking {
        existingRow(quantity = 5)
        server.failure = UnknownHostException("no network")
        db.sending(server) { send { clearSession(10) } }
        assertTrue(queue().single().scheduledFor < Long.MAX_VALUE)

        server.failure = null
        assertTrue(worker().syncPendingOperations() is SyncResult.Success)
        assertTrue(server.rows.isEmpty())
    }

    @Test fun emptyingTheList_isNotRepeated_ifAnEarlierTryMayHaveArrived() = runBlocking {
        existingRow(quantity = 5)
        server.failure = UnknownHostException("no network").apply { addSuppressed(IOException("connection reset")) }
        db.sending(server) { send { clearSession(10) } }
        assertEquals(Long.MAX_VALUE, queue().single().scheduledFor)
    }

    @Test fun completing_waitsForTheServer_butNotForever() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        db.sending(server) {
            withTimeout(5_000) { edits.completeSessionWriteThrough(10, waitMillis = 50) }
            assertFalse(db.sessionDao().getById(10)!!.isActive)
            assertEquals("IN_PROGRESS", queue().single().status)
            answer.complete(Unit)
        }
        db.sessionDao().insert(SessionEntity(id = 11, isActive = false))
        db.sending(server) {
            edits.completeSessionWriteThrough(11)
            assertTrue("answered before it returned", queue().isEmpty())
        }
    }

    @Test fun anEditIsSaved_whileAConflictIsBeingResolved() = runBlocking {
        existingRow(quantity = 1)
        server.rows[300] = server.dto(300, 7, 4, version = 3)
        db.sending(server) { send { setItemQuantity(10, 7, 2) } }
        val held = queue().single()
        assertEquals(Long.MAX_VALUE, held.scheduledFor)

        val answer = CompletableDeferred<Unit>()
        server.gate = answer
        val resolver = SyncReviewResolver(db, server) { worker().syncPendingOperations() }
        val outcome = async(Dispatchers.IO) { resolver.keepMine(held.id) }
        server.awaitRequest()
        db.sending(server) {
            withTimeout(5_000) { edits.changeItemQuantity(10, 7, by = 1) }
            assertEquals(mapOf(7L to 3), onPhone())
            answer.complete(Unit)
            assertEquals(ReviewOutcome.RESOLVED, outcome.await())
        }
        assertEquals(mapOf(7L to 3), server.quantities())
        assertEquals(mapOf(7L to 3), onPhone())
        assertTrue(queue().isEmpty())
    }

    @Test fun oneFailedRun_doesntStopTheSender() = runBlocking {
        val runs = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.IO)
        val sender = OutboxSender(scope) { if (runs.incrementAndGet() == 1) error("broken") }
        assertFalse("nothing was requested", sender.awaitTried())
        repeat(2) {
            sender.requestSend()
            withTimeout(5_000) { sender.awaitTried() }
        }
        assertEquals(2, runs.get())
        scope.cancel()
    }
}
