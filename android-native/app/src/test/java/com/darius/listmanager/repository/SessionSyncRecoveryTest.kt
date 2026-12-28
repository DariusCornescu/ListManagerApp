package com.darius.listmanager.repository

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.*
import com.darius.listmanager.data.model.*
import com.darius.listmanager.data.repository.*
import com.darius.listmanager.data.workspace.SessionEvents
import com.darius.listmanager.data.workspace.SessionSnapshotStore
import com.darius.listmanager.network.*
import com.darius.listmanager.sync.SyncService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import retrofit2.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SessionSyncRecoveryTest {
    private lateinit var db: AppDatabase
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        db.distributorDao().insert(DistributorEntity(1, "Supplier"))
        db.productDao().insert(ProductEntity(7, "Product", 1))
        db.sessionDao().insert(SessionEntity(id = 10))
        Unit
    }
    @After fun close() { db.close() }
    private fun dto(quantity: Int = 3, version: Int = 5) = GlobalSessionItemDTO(
        id = 500, session_id = 10, product_id = 7, quantity = quantity, version = version,
        created_at = "2026-09-11T00:00:00", updated_at = "2026-09-11T00:00:00", product_name = "Product", distributor_name = "Supplier",
    )
    private fun error(code: Int): Response<GlobalSessionItemDTO> = Response.error(code, "error".toResponseBody())
    private fun api(
        add: suspend (AddItemRequest) -> Response<GlobalSessionItemDTO> = { Response.success(dto(it.quantity)) },
        addWithSession: (suspend (Long, AddItemRequest) -> Response<GlobalSessionItemDTO>)? = null,
        update: suspend (Long, UpdateItemRequest) -> Response<GlobalSessionItemDTO> = { _, r -> Response.success(dto(r.quantity, r.version + 1)) },
        delete: suspend (Long) -> Response<Unit> = { Response.success(Unit) },
        createSession: (suspend (CreateSessionRequest) -> Response<GlobalSessionDTO>)? = null,
        completeSession: (suspend (Long) -> Response<CompleteSessionResponse>)? = null,
    ): ListManagerApi {
        val unused = Proxy.newProxyInstance(ListManagerApi::class.java.classLoader, arrayOf(ListManagerApi::class.java)) { _, m, _ ->
            error("Unexpected API call: ${m.name}")
        } as ListManagerApi
        return object : ListManagerApi by unused {
            override suspend fun addSessionItem(sessionId: Long, request: AddItemRequest) =
                addWithSession?.invoke(sessionId, request) ?: add(request)
            override suspend fun updateSessionItem(itemId: Long, request: UpdateItemRequest) = update(itemId, request)
            override suspend fun deleteSessionItem(itemId: Long) = delete(itemId)
            override suspend fun createSession(request: CreateSessionRequest) =
                createSession?.invoke(request) ?: error("Unexpected API call: createSession")
            override suspend fun completeSession(sessionId: Long) =
                completeSession?.invoke(sessionId) ?: error("Unexpected API call: completeSession")
        }
    }
    /** Edits wait in the queue until a test sends them. */
    private fun repo() = SessionRepository(db.sessionDao(), db.sessionItemDao(), Outbox.None,
        PendingOperationRepository(db.pendingOperationDao()), SessionTransaction.room(db))
    private fun worker(api: ListManagerApi) = SyncService(
        context,
        db,
        api,
        currentUserId = { 0L },
        now = { Long.MAX_VALUE - 1 },
    )
    private suspend fun queuedAdd() {
        repo().addOrIncrementItem(10, 7, 3)
    }

    private fun sessionDto(
        id: Long,
        clientUuid: String,
        active: Boolean = true,
    ) = GlobalSessionDTO(
        id = id,
        name = "Current Session",
        is_active = active,
        created_at = "2026-09-13T00:00:00",
        completed_at = if (active) null else "2026-09-13T00:01:00",
        version = 1,
        owner_user_id = 0,
        team_id = null,
        client_uuid = clientUuid,
    )

    private fun completeDto(session: GlobalSessionDTO) = CompleteSessionResponse(
        session = session.copy(is_active = false, completed_at = "2026-09-13T00:01:00"),
        items_by_distributor = emptyMap(),
        distributor_count = 1,
        total_items = 2,
    )

    @Test fun offlineSession_survivesRestart_promotesAndCompletesInOrder() = runBlocking {
        db.sessionDao().deleteById(10)
        db.productDao().insert(ProductEntity(8, "Second product", 1))
        val localRepository = repo()
        val local = localRepository.getOrCreateActiveSession(null)
        assertTrue(local.id < 0)
        localRepository.addOrIncrementItem(local.id, 7, 2)
        localRepository.addOrIncrementItem(local.id, 8, 1)
        localRepository.completeSessionWriteThrough(local.id)

        val calls = mutableListOf<String>()
        var createdRequest: CreateSessionRequest? = null
        val remote = api(
            createSession = { request ->
                calls += "create"
                createdRequest = request
                Response.success(sessionDto(50, requireNotNull(request.client_uuid)))
            },
            addWithSession = { sessionId, request ->
                calls += "add:${request.product_id}"
                assertEquals(50L, sessionId)
                Response.success(
                    GlobalSessionItemDTO(
                        id = 500 + request.product_id,
                        session_id = sessionId,
                        product_id = request.product_id,
                        quantity = request.quantity,
                        version = 1,
                        created_at = "2026-09-13T00:00:00",
                        updated_at = "2026-09-13T00:00:00",
                        product_name = null,
                        distributor_name = null,
                    )
                )
            },
            completeSession = { sessionId ->
                calls += "complete"
                assertEquals(50L, sessionId)
                Response.success(completeDto(sessionDto(50, requireNotNull(createdRequest?.client_uuid))))
            },
        )

        // New service/repository instances model a process restart while Room
        // remains the durable source of truth.
        assertTrue(worker(remote).syncPendingOperations() is SyncResult.Success)

        assertEquals(listOf("create", "add:7", "add:8", "complete"), calls)
        assertNull(db.sessionDao().getById(local.id))
        assertEquals(false, db.sessionDao().getById(50)?.isActive)
        assertEquals(setOf(7L, 8L), db.sessionItemDao().getItems(50).map { it.productId }.toSet())
        assertTrue(db.pendingOperationDao().getUnfinishedForUser(0).isEmpty())
    }

    @Test fun lostCreateResponse_reusesClientUuidAndPromotesOnlyOnce() = runBlocking {
        db.sessionDao().deleteById(10)
        val local = repo().getOrCreateActiveSession(null)
        val requests = mutableListOf<CreateSessionRequest>()
        var loseResponse = true
        val remote = api(createSession = { request ->
            requests += request
            if (loseResponse) {
                loseResponse = false
                throw IOException("response lost after commit")
            }
            Response.success(sessionDto(50, requireNotNull(request.client_uuid)))
        })
        val service = worker(remote)

        assertTrue(service.syncPendingOperations() is SyncResult.Error)
        assertEquals("FAILED", db.pendingOperationDao().getUnfinishedForUser(0).single().status)
        assertTrue(service.syncPendingOperations() is SyncResult.Success)

        assertEquals(2, requests.size)
        assertEquals(requests[0].client_uuid, requests[1].client_uuid)
        assertNull(db.sessionDao().getById(local.id))
        assertEquals(requests[0].client_uuid, db.sessionDao().getById(50)?.clientUuid)
        assertTrue(db.pendingOperationDao().getUnfinishedForUser(0).isEmpty())
    }

    /** Team 3 already has list 50 open, holding 5 of product 7, so creating returns that list. */
    private fun teamApi(adds: MutableList<Pair<Long, AddItemRequest>>) = api(
        createSession = { request ->
            assertEquals(3L, request.team_id)
            Response.success(sessionDto(50, "teammate-uuid").copy(owner_user_id = null, team_id = 3))
        },
        addWithSession = { sessionId, request ->
            adds += sessionId to request
            Response.success(
                dto(quantity = request.quantity + if (request.product_id == 7L) 5 else 0)
                    .copy(id = 500 + request.product_id, session_id = sessionId, product_id = request.product_id)
            )
        },
        update = { _, _ -> error("Set a quantity on the teammates' list") },
        delete = { error("Removed a row from the teammates' list") },
        completeSession = { error("Closed the teammates' list") },
    )

    @Test fun completedOfflineTeamList_neverClosesOrRefillsTheTeammatesList() = runBlocking {
        val offline = repo()
        val ordered = offline.getOrCreateActiveSession(3)
        offline.addOrIncrementItem(ordered.id, 7, 2)
        offline.completeSessionWriteThrough(ordered.id)
        // Dictated after the PDFs, still offline: this one was not ordered yet.
        db.productDao().insert(ProductEntity(8, "Second product", 1))
        val next = offline.getOrCreateActiveSession(3)
        offline.addOrIncrementItem(next.id, 8, 1)

        val adds = mutableListOf<Pair<Long, AddItemRequest>>()
        assertTrue(worker(teamApi(adds)).syncPendingOperations() is SyncResult.Success)

        assertEquals(listOf(50L to 8L), adds.map { it.first to it.second.product_id })
        assertEquals(false, db.sessionDao().getById(ordered.id)?.isActive)
        assertEquals(2, db.sessionItemDao().getItem(ordered.id, 7)?.quantity)
        assertEquals(true, db.sessionDao().getById(50)?.isActive)
        assertTrue(db.pendingOperationDao().getUnfinishedForUser(0).isEmpty())
    }

    @Test fun offlineEdits_joinTheTeammatesListAsOneAddPerProduct() = runBlocking {
        db.productDao().insert(ProductEntity(8, "Second product", 1))
        db.productDao().insert(ProductEntity(9, "Removed product", 1))
        db.sessionDao().insert(SessionEntity(id = 50, isActive = false, teamId = 3, accountUserId = SessionEntity.TEAM_SHARED_ACCOUNT_ID))
        db.sessionItemDao().insert(SessionItemEntity(507, 50, 7, 5))
        val offline = repo()
        val local = offline.getOrCreateActiveSession(3)
        offline.addOrIncrementItem(local.id, 9, 4)
        offline.clearSession(local.id)
        offline.addOrIncrementItem(local.id, 7, 2)
        offline.addOrIncrementItem(local.id, 7, 1)
        offline.setItemQuantity(local.id, 7, 6)
        offline.addOrIncrementItem(local.id, 8, 1)
        offline.addOrIncrementItem(local.id, 9, 1)
        offline.deleteItem(local.id, 9)

        val adds = mutableListOf<Pair<Long, AddItemRequest>>()
        assertTrue(worker(teamApi(adds)).syncPendingOperations() is SyncResult.Success)

        assertEquals(listOf(Triple(50L, 7L, 6), Triple(50L, 8L, 1)),
            adds.map { Triple(it.first, it.second.product_id, it.second.quantity) })
        assertNull(db.sessionDao().getById(local.id))
        assertEquals(11, db.sessionItemDao().getItem(50, 7)?.quantity)
        assertEquals(1, db.sessionItemDao().getItem(50, 8)?.quantity)
        assertNull(db.sessionItemDao().getItem(50, 9))
        assertTrue(db.pendingOperationDao().getUnfinishedForUser(0).isEmpty())
    }

    @Test fun unauthorized_retainsIdentity_andRetriesAfterAuthentication() = runBlocking {
        queuedAdd()
        val before = db.pendingOperationDao().getUnfinished().single()
        assertTrue(worker(api(add = { error(401) })).syncPendingOperations() is SyncResult.Error)
        val failed = db.pendingOperationDao().getUnfinished().single()
        assertEquals(before.operationData, failed.operationData)
        assertEquals("FAILED", failed.status)
        assertTrue(failed.scheduledFor < Long.MAX_VALUE)
        assertTrue(worker(api()).syncPendingOperations() is SyncResult.Success)
        assertTrue(db.pendingOperationDao().getUnfinished().isEmpty())
    }

    @Test fun validationFailure_isRetained_andNotRetriedForever() = runBlocking {
        queuedAdd()
        val calls = AtomicInteger()
        val service = worker(api(add = { calls.incrementAndGet(); error(422) }))
        service.syncPendingOperations()
        service.syncPendingOperations()
        assertEquals(1, calls.get())
        assertEquals(Long.MAX_VALUE, db.pendingOperationDao().getUnfinished().single().scheduledFor)
        assertEquals(3, db.sessionItemDao().getItem(10, 7)!!.quantity)
    }

    @Test fun conflict_blocksLaterEdits_andPreservesLocalQuantity() = runBlocking {
        db.sessionItemDao().insert(SessionItemEntity(500, 10, 7, 1, 1))
        val offline = repo()
        offline.setItemQuantity(10, 7, 4)
        offline.addOrIncrementItem(10, 7, 2)
        val calls = AtomicInteger()
        val service = worker(api(add = { fail("Later edit overtook conflict"); Response.success(dto()) },
            update = { _, _ -> calls.incrementAndGet(); error(409) }))
        service.syncPendingOperations()
        service.syncPendingOperations()
        assertEquals(1, calls.get())
        assertEquals(2, db.pendingOperationDao().getUnfinished().size)
        assertEquals(6, db.sessionItemDao().getItem(10, 7)!!.quantity)
        assertFalse(SessionSnapshotStore(db).refresh(10) { Response.success(emptyList()) })
    }

    @Test fun interruptedKeyedRequest_isRecoveredAfterCancellation() = runBlocking {
        queuedAdd()
        val original = db.pendingOperationDao().getUnfinished().single().operationData
        val canceled = worker(api(add = { throw CancellationException("stopped") }))
        try { canceled.syncPendingOperations(); fail("Expected cancellation") } catch (_: CancellationException) { }
        assertFalse(canceled.syncStatus.value.isSyncing)
        assertEquals("IN_PROGRESS", db.pendingOperationDao().getUnfinished().single().status)
        assertEquals(original, db.pendingOperationDao().getUnfinished().single().operationData)
        worker(api()).syncPendingOperations()
        assertTrue(db.pendingOperationDao().getUnfinished().isEmpty())
    }

    @Test fun competingWorkers_sendOnlyOnce() = runBlocking {
        queuedAdd()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val remote = api(add = { calls.incrementAndGet(); entered.complete(Unit); release.await(); Response.success(dto()) })
        withTimeout(10000) {
            val first = async { worker(remote).syncPendingOperations() }
            entered.await()
            val second = async { worker(remote).syncPendingOperations() }
            release.complete(Unit)
            assertTrue(first.await() is SyncResult.Success)
            assertTrue(second.await() is SyncResult.Success)
        }
        assertEquals(1, calls.get())
    }

    @Test fun pendingEdit_preventsSnapshotReplacement() = runBlocking {
        queuedAdd()
        assertFalse(SessionSnapshotStore(db).refresh(10) { fail("Snapshot fetched despite pending edit"); Response.success(emptyList()) })
        assertEquals(3, db.sessionItemDao().getItem(10, 7)!!.quantity)
    }

    @Test fun missingSnapshotBody_preservesCachedItems() = runBlocking {
        db.sessionItemDao().insert(SessionItemEntity(500, 10, 7, 8))
        assertFalse(SessionSnapshotStore(db).refresh(10) { Response.success(null) })
        assertEquals(8, db.sessionItemDao().getItem(10, 7)!!.quantity)
    }

    @Test fun invalidSnapshot_rollsBackDeletion() = runBlocking {
        db.sessionItemDao().insert(SessionItemEntity(500, 10, 7, 8))
        try {
            SessionSnapshotStore(db).refresh(10) { Response.success(listOf(dto().copy(product_id = 999))) }
            fail("Expected foreign key failure")
        } catch (_: android.database.sqlite.SQLiteConstraintException) { }
        assertEquals(8, db.sessionItemDao().getItem(10, 7)!!.quantity)
    }

    @Test fun queuedAddThenUpdate_rekeysAndRebasesUnsentUpdate() = runBlocking {
        queuedAdd()
        repo().setItemQuantity(10, 7, 7)
        val service = worker(api(update = { id, request ->
            assertEquals(500L, id)
            assertEquals(5, request.version)
            assertEquals(7, request.quantity)
            Response.success(dto(7, 6))
        }))
        assertTrue(service.syncPendingOperations() is SyncResult.Success)
        assertEquals(7, db.sessionItemDao().getItem(10, 7)!!.quantity)
        assertEquals(6, db.sessionItemDao().getItem(10, 7)!!.version)
        assertTrue(db.pendingOperationDao().getUnfinished().isEmpty())
    }

    /**
     * Two products added offline, then an edit to the first. Meanwhile a teammate added a row,
     * so the server's id for the first one is the next id this phone would have used itself.
     */
    private suspend fun syncAfterATeammateAddedARow(
        edit: suspend SessionRepository.() -> Unit,
    ): Map<Long, Int> {
        db.productDao().insert(ProductEntity(8, "Second", 1))
        db.productDao().insert(ProductEntity(9, "Known", 1))
        db.sessionItemDao().insert(SessionItemEntity(id = 500, sessionId = 10, productId = 9))
        queuedAdd()
        repo().addOrIncrementItem(10, 8, 1)
        repo().edit()

        val server = mutableMapOf<Long, GlobalSessionItemDTO>()
        var nextId = 502L
        val service = worker(api(
            add = { request ->
                val row = dto(request.quantity, 1).copy(id = nextId++, product_id = request.product_id)
                server[row.id] = row
                Response.success(row)
            },
            update = { id, request ->
                val row = server.getValue(id).copy(quantity = request.quantity, version = request.version + 1)
                server[id] = row
                Response.success(row)
            },
            delete = { id -> server.remove(id); Response.success(Unit) },
        ))
        assertTrue(service.syncPendingOperations() is SyncResult.Success)
        val onServer = server.values.associate { it.product_id to it.quantity }
        val onPhone = db.sessionItemDao().getItems(10).filter { it.id != 500L }.associate { it.productId to it.quantity }
        assertEquals("the phone and the server agree", onServer, onPhone)
        return onServer
    }

    @Test fun offlineQuantity_reachesItsOwnProduct_whenATeammateAddedRows() = runBlocking {
        assertEquals(mapOf(7L to 20, 8L to 1), syncAfterATeammateAddedARow { setItemQuantity(10, 7, 20) })
    }

    @Test fun offlineDelete_removesItsOwnProduct_whenATeammateAddedRows() = runBlocking {
        assertEquals(
            mapOf(8L to 1),
            syncAfterATeammateAddedARow { deleteItem(10, 7) },
        )
    }

    @Test fun aRowAddedAfterADelete_neverReusesItsId() = runBlocking {
        db.productDao().insert(ProductEntity(8, "Second", 1))
        val items = db.sessionItemDao()
        items.addOrIncrement(10, 7)
        val first = items.getItem(10, 7)!!.id
        items.deleteById(first)
        items.addOrIncrement(10, 8)

        assertTrue(first < 0)
        assertTrue(items.getItem(10, 8)!!.id < first)
    }

    @Test fun newestRowsComeFirst_whetherOrNotTheServerHasThem() = runBlocking {
        db.productDao().insert(ProductEntity(8, "Second", 1))
        db.productDao().insert(ProductEntity(9, "Known", 1))
        db.productDao().insert(ProductEntity(11, "Known later", 1))
        val items = db.sessionItemDao()
        items.insert(SessionItemEntity(id = 500, sessionId = 10, productId = 9))
        items.insert(SessionItemEntity(id = 501, sessionId = 10, productId = 11))
        items.addOrIncrement(10, 7)
        items.addOrIncrement(10, 8)

        assertEquals(listOf(8L, 7L, 11L, 9L), items.getItemsWithProductFlow(10).first().map { it.productId })
        assertEquals(listOf(9L, 11L, 7L, 8L), items.getItems(10).map { it.productId })
    }

    @Test fun tapsMadeDuringARequest_allCount() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val sent = mutableListOf<UpdateItemRequest>()
        db.sending(api(
            add = { asked.complete(Unit); answer.await(); Response.success(dto(it.quantity)) },
            update = { _, r -> sent += r; Response.success(dto(r.quantity, r.version + 1)) },
        )) {
            edits.addOrIncrementItem(10, 7, 3)
            asked.await()
            repeat(2) { edits.changeItemQuantity(10, 7, by = 1) }
            assertEquals(5, db.sessionItemDao().getItem(10, 7)!!.quantity)
            answer.complete(Unit)
        }
        assertEquals(5, db.sessionItemDao().getItem(10, 7)!!.quantity)
        assertEquals(listOf(4 to 5, 5 to 6), sent.map { it.quantity to it.version })
    }

    @Test fun loweringStopsWhereAsked_andSendsNothingMore() = runBlocking {
        db.sessionItemDao().insert(SessionItemEntity(500, 10, 7, 2, 5))
        val sent = AtomicInteger()
        db.sending(api(update = { _, r -> sent.incrementAndGet(); Response.success(dto(r.quantity, r.version + 1)) })) {
            repeat(3) { edits.changeItemQuantity(10, 7, by = -1, atLeast = 1) }
        }
        assertEquals(1, db.sessionItemDao().getItem(10, 7)!!.quantity)
        assertEquals(1, sent.get())
    }

    @Test fun deletingARowWhileItsAddIsSent_removesItEverywhere() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val deleted = mutableListOf<Long>()
        db.sending(api(
            add = { asked.complete(Unit); answer.await(); Response.success(dto(it.quantity)) },
            delete = { deleted += it; Response.success(Unit) },
        )) {
            edits.addOrIncrementItem(10, 7, 3)
            asked.await()
            edits.deleteItem(10, 7)
            answer.complete(Unit)
        }
        assertNull(db.sessionItemDao().getItem(10, 7))
        assertEquals(listOf(500L), deleted)
    }

    @Test fun aProductAddedAgainAfterItsRemoval_keepsItsLaterQuantity() = runBlocking {
        val server = mutableMapOf<Long, GlobalSessionItemDTO>()
        val offline = repo()
        offline.addOrIncrementItem(10, 7, 3)
        offline.deleteItem(10, 7)
        offline.addOrIncrementItem(10, 7, 1)
        offline.setItemQuantity(10, 7, 6)
        var nextId = 500L
        val service = worker(api(
            add = { dto(it.quantity, 1).copy(id = nextId++).let { row -> server[row.id] = row; Response.success(row) } },
            update = { id, r ->
                val row = server[id]?.copy(quantity = r.quantity, version = r.version + 1)
                if (row == null) error(404) else { server[id] = row; Response.success(row) }
            },
            delete = { id -> server.remove(id); Response.success(Unit) },
        ))
        assertTrue(service.syncPendingOperations() is SyncResult.Success)
        assertEquals(listOf(501L to 6), server.values.map { it.id to it.quantity })
        assertEquals(501L to 6, db.sessionItemDao().getItem(10, 7)!!.let { it.id to it.quantity })
    }

    @Test fun editsMadeWhileAnOfflineListGetsItsServerId_landOnThatList() = runBlocking {
        db.sessionDao().deleteById(10)
        db.productDao().insert(ProductEntity(8, "Second product", 1))
        val local = repo().getOrCreateActiveSession(null)
        repo().addOrIncrementItem(local.id, 7, 2)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val adds = mutableListOf<Pair<Long, Int>>()
        val remote = api(
            createSession = {
                asked.complete(Unit)
                answer.await()
                Response.success(sessionDto(50, requireNotNull(it.client_uuid)))
            },
            addWithSession = { id, r ->
                adds += id to r.quantity
                Response.success(dto(r.quantity).copy(id = 500 + r.product_id, session_id = id, product_id = r.product_id))
            },
            update = { id, r -> Response.success(dto(r.quantity, r.version + 1).copy(id = id, session_id = 50)) },
        )
        coroutineScope {
            launch { worker(remote).syncPendingOperations() }
            asked.await()
            repo().changeItemQuantity(local.id, 7, by = 1)
            repo().addOrIncrementItem(local.id, 8, 4)
            answer.complete(Unit)
        }
        assertNull(db.sessionDao().getById(local.id))
        assertEquals(mapOf(7L to 3, 8L to 4), db.sessionItemDao().getItems(50).associate { it.productId to it.quantity })
        assertEquals(listOf(50L to 2, 50L to 4), adds)
        assertTrue(db.pendingOperationDao().getUnfinished().isEmpty())
    }

    @Test fun anOfflineListThatGotItsServerId_isNotClosedOrEmptiedByItsOldId() = runBlocking {
        db.sessionDao().deleteById(10)
        val local = repo().getOrCreateActiveSession(null)
        repo().addOrIncrementItem(local.id, 7, 2)
        val remote = api(
            createSession = { Response.success(sessionDto(50, requireNotNull(it.client_uuid))) },
            addWithSession = { id, r -> Response.success(dto(r.quantity).copy(session_id = id)) },
        )
        worker(remote).syncPendingOperations()

        assertTrue(runCatching { repo().completeSessionWriteThrough(local.id) }.isFailure)
        assertTrue(runCatching { repo().clearSession(local.id) }.isFailure)

        assertEquals(true, db.sessionDao().getById(50)?.isActive)
        assertEquals(2, db.sessionItemDao().getItem(50, 7)?.quantity)
        assertTrue(db.pendingOperationDao().getUnfinished().isEmpty())
    }

    @Test fun aPhraseFinishedAfterSignOut_goesToTheListOfWhoSaidIt() = runBlocking {
        db.sessionDao().deleteById(10)
        db.productDao().insert(ProductEntity(8, "Second product", 1))
        var signedIn: Long? = 1
        val list = SessionRepository(
            db.sessionDao(), db.sessionItemDao(), Outbox.None,
            PendingOperationRepository(db.pendingOperationDao()) { signedIn }, SessionTransaction.room(db),
        ) { signedIn }
        withContext(EditAccount(1)) {
            signedIn = 2
            val session = list.getOrCreateActiveSession(null)
            list.addOrIncrementItem(session.id, 7)
            list.addOrIncrementItem(session.id, 8)
        }
        assertNull(db.sessionDao().getActiveSession(2, null))
        assertEquals(2, db.sessionItemDao().getItems(db.sessionDao().getActiveSession(1, null)!!.id).size)
        assertEquals(3, db.pendingOperationDao().getUnfinishedForUser(1).size)
        assertTrue(db.pendingOperationDao().getUnfinishedForUser(2).isEmpty())
    }

    @Test fun theOpenListIsReloaded_beforeItsProductsAreSent() = runBlocking {
        db.sessionDao().deleteById(10)
        val local = repo().getOrCreateActiveSession(null)
        repo().addOrIncrementItem(local.id, 7, 2)
        val reloads = AtomicInteger()
        var reloadsBeforeTheAdd = 0
        val listening = launch(start = CoroutineStart.UNDISPATCHED, context = Dispatchers.Unconfined) {
            SessionEvents.refreshRequests.collect { reloads.incrementAndGet() }
        }
        worker(api(
            createSession = { Response.success(sessionDto(50, requireNotNull(it.client_uuid))) },
            addWithSession = { id, r ->
                reloadsBeforeTheAdd = reloads.get()
                Response.success(dto(r.quantity).copy(session_id = id))
            },
        )).syncPendingOperations()
        listening.cancel()
        assertEquals(1, reloadsBeforeTheAdd)
    }

    @Test fun anEditStillWaitingAtSignOut_isKeptForItsAccount() = runBlocking {
        var signedIn: Long? = 1
        val list = SessionRepository(
            db.sessionDao(), db.sessionItemDao(), Outbox.None,
            PendingOperationRepository(db.pendingOperationDao()) { signedIn }, SessionTransaction.room(db),
        ) { signedIn }
        SessionWriteCoordinator.mutex.lock()
        coroutineScope {
            launch(start = CoroutineStart.UNDISPATCHED) { list.addOrIncrementItem(10, 7, 3) }
            signedIn = 2
            SessionWriteCoordinator.mutex.unlock()
        }
        assertEquals("WAITING", db.pendingOperationDao().getUnfinishedForUser(1).single().status)
        assertTrue(db.pendingOperationDao().getUnfinishedForUser(2).isEmpty())
    }

    @Test fun queuedAddThenDelete_usesServerId_withoutResurrectingLocalRow() = runBlocking {
        queuedAdd()
        repo().deleteItem(10, 7)
        val calls = AtomicInteger()
        assertTrue(worker(api(delete = { id ->
            calls.incrementAndGet()
            assertEquals(500L, id)
            assertNull(db.sessionItemDao().getItem(10, 7))
            Response.success(Unit)
        })).syncPendingOperations() is SyncResult.Success)
        assertEquals(1, calls.get())
        assertNull(db.sessionItemDao().getItem(10, 7))
    }

    @Test fun backoff_preventsLaterOperationOvertakingHead() = runBlocking {
        queuedAdd()
        repo().addOrIncrementItem(10, 7, 1)
        val head = db.pendingOperationDao().getUnfinished().first()
        db.pendingOperationDao().markAsFailed(head.id, error = "offline", scheduledFor = 200)
        val service = SyncService(
            context,
            db,
            api(add = { fail("Sent during backoff"); Response.success(dto()) }),
            currentUserId = { 0L },
            now = { 100 },
        )
        val result = service.syncPendingOperations() as SyncResult.Error
        assertTrue(result.retryable)
        assertEquals(2, db.pendingOperationDao().getUnfinished().size)
    }
    @Test fun editDuringASnapshotRequest_doesNotWaitAndIsNotOverwritten() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var onServer = dto(2)
        var requests = 0
        withTimeout(10000) {
            val snapshot = async {
                SessionSnapshotStore(db).refresh(10) {
                    val answer = Response.success(listOf(onServer))
                    if (++requests == 1) {
                        entered.complete(Unit)
                        release.await()
                    }
                    answer
                }
            }
            entered.await()
            val server = api(add = { onServer = dto(3, 6); Response.success(onServer) })
            db.sending(server) { edits.addOrIncrementItem(10, 7, 1) }
            release.complete(Unit)
            assertTrue(snapshot.await())
        }
        assertEquals(2, requests)
        assertEquals(3, db.sessionItemDao().getItem(10, 7)!!.quantity)
    }

    @Test fun editQueuedDuringASnapshotRequest_isKept() = runBlocking {
        assertFalse(SessionSnapshotStore(db).refresh(10) {
            repo().addOrIncrementItem(10, 7, 4)
            Response.success(listOf(dto(2)))
        })
        assertEquals(4, db.sessionItemDao().getItem(10, 7)!!.quantity)
        assertEquals(1, db.pendingOperationDao().getUnfinished().size)
    }

    @Test fun temporaryServerError_retriesWithoutChangingIdentity() = runBlocking {
        queuedAdd()
        val keys = mutableListOf<String?>()
        var failOnce = true
        val service = worker(api(add = {
            keys.add(it.idempotency_key)
            if (failOnce) { failOnce = false; error(503) } else Response.success(dto())
        }))
        assertTrue(service.syncPendingOperations() is SyncResult.Error)
        assertTrue(service.syncPendingOperations() is SyncResult.Success)
        assertEquals(2, keys.size)
        assertNotNull(keys[0])
        assertEquals(keys[0], keys[1])
    }

    @Test fun interruptedLegacyAddWithoutKey_requiresReview() = runBlocking {
        val id = db.pendingOperationDao().insert(PendingOperationEntity(
            operationType = "ADD_SESSION_ITEM", resourceType = "SESSION_ITEM", resourceId = null,
            operationData = """{"type":"com.darius.listmanager.data.model.OperationData.AddSessionItem","sessionId":10,"productId":7,"quantity":3}""",
            status = "IN_PROGRESS",
            userId = 0L,
        ))
        val result = worker(api(add = { fail("Unsafe legacy replay"); Response.success(dto()) })).syncPendingOperations()
        assertTrue(result is SyncResult.Error)
        assertEquals(Long.MAX_VALUE, db.pendingOperationDao().getById(id)!!.scheduledFor)
    }

    @Test fun lostClearResponse_isHeldWithoutRepeatingClear() = runBlocking {
        db.sessionItemDao().insert(SessionItemEntity(500, 10, 7, 8))
        val calls = AtomicInteger()
        val remote = object : ListManagerApi by api() {
            override suspend fun clearSession(sessionId: Long): Response<Unit> {
                calls.incrementAndGet()
                throw IOException("Reply lost")
            }
        }
        db.sending(remote) { edits.clearSession(10) }
        assertNull(db.sessionItemDao().getItem(10, 7))
        assertEquals(Long.MAX_VALUE, db.pendingOperationDao().getUnfinished().single().scheduledFor)
        worker(remote).syncPendingOperations()
        assertEquals(1, calls.get())
        assertFalse(SessionSnapshotStore(db).refresh(10) { Response.success(listOf(dto(8))) })
    }

    @Test fun legacyPossiblySentPayload_isNeverRewrittenByAcknowledgement() = runBlocking {
        queuedAdd()
        val local = db.sessionItemDao().getItem(10, 7)!!
        val pending = PendingOperationRepository(db.pendingOperationDao())
        val id = pending.queueOperation(OperationType.UPDATE_SESSION_ITEM, ResourceType.SESSION_ITEM, local.id,
            OperationData.UpdateSessionItem(local.id, 9, 1, "already-sent-key"))
        val original = db.pendingOperationDao().getById(id)!!.operationData
        worker(api(update = { _, _ -> error(409) })).syncPendingOperations()
        assertEquals(original, db.pendingOperationDao().getById(id)!!.operationData)
    }

    @Test fun malformedSavedOperation_isRetainedForReview() = runBlocking {
        val id = db.pendingOperationDao().insert(PendingOperationEntity(
            operationType = "ADD_SESSION_ITEM", resourceType = "SESSION_ITEM", resourceId = null,
            operationData = "broken-json", status = "PENDING",
            userId = 0L,
        ))
        val result = worker(api()).syncPendingOperations() as SyncResult.Error
        assertFalse(result.retryable)
        assertEquals(Long.MAX_VALUE, db.pendingOperationDao().getById(id)!!.scheduledFor)
    }

    @Test fun catalogProductRefresh_preservesPendingSessionItem() = runBlocking {
        queuedAdd()
        db.productDao().insert(ProductEntity(7, "Renamed product", 1))
        assertEquals(3, db.sessionItemDao().getItem(10, 7)!!.quantity)
    }

    @Test fun catalogDistributorRefresh_preservesPendingSessionItem() = runBlocking {
        queuedAdd()
        db.distributorDao().upsert(DistributorEntity(1, "Renamed supplier"))
        assertEquals(3, db.sessionItemDao().getItem(10, 7)!!.quantity)
        assertNotNull(db.productDao().getById(7))
    }

    @Test fun offlineTeamSession_joiningExistingServerSession_mergesOverlappingItems() = runBlocking {
        db.sessionDao().deleteById(10)
        // Server already has active team session 42 with product 7 cached locally (qty 5).
        db.sessionDao().insert(
            SessionEntity(
                id = 42,
                name = "Team Live List",
                isActive = false, // stale locally before offline dictation
                teamId = 9,
                accountUserId = SessionEntity.TEAM_SHARED_ACCOUNT_ID,
            )
        )
        db.sessionItemDao().insert(SessionItemEntity(id = 900, sessionId = 42, productId = 7, quantity = 5, version = 2))

        val localRepository = repo()
        val local = localRepository.getOrCreateActiveSession(teamId = 9)
        assertTrue(local.id < 0)
        localRepository.addOrIncrementItem(local.id, 7, 3)

        val addSessionIds = mutableListOf<Long>()
        val remote = api(
            createSession = {
                // Server returns teammate's already-active session 42 instead of retiring it.
                Response.success(
                    GlobalSessionDTO(
                        id = 42,
                        name = "Team Live List",
                        is_active = true,
                        created_at = "2026-09-13T00:00:00",
                        completed_at = null,
                        version = 1,
                        owner_user_id = null,
                        team_id = 9,
                        client_uuid = null,
                    )
                )
            },
            addWithSession = { sessionId, request ->
                addSessionIds += sessionId
                Response.success(
                    GlobalSessionItemDTO(
                        id = 900,
                        session_id = sessionId,
                        product_id = request.product_id,
                        quantity = 5 + request.quantity,
                        version = 3,
                        created_at = "2026-09-13T00:00:00",
                        updated_at = "2026-09-13T00:00:00",
                        product_name = "Product",
                        distributor_name = "Supplier",
                    )
                )
            },
        )

        assertTrue(worker(remote).syncPendingOperations() is SyncResult.Success)
        assertEquals(listOf(42L), addSessionIds)
        assertNull(db.sessionDao().getById(local.id))
        assertEquals(true, db.sessionDao().getById(42)?.isActive)
        assertEquals(8, db.sessionItemDao().getItem(42, 7)?.quantity)
        assertTrue(db.pendingOperationDao().getUnfinishedForUser(0).isEmpty())
    }

}
