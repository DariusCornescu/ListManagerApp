package com.darius.listmanager.repository

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.PendingOperationEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.model.OperationData
import com.darius.listmanager.data.repository.Outbox
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.SessionRepository
import com.darius.listmanager.data.repository.SessionTransaction
import com.darius.listmanager.network.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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

/** What each kind of edit does to the phone's list, its queue and the server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SessionRepositoryWriteThroughTest {
    private lateinit var db: AppDatabase
    private val api = FakeApi()

    private class FakeApi private constructor(unused: ListManagerApi) : ListManagerApi by unused {
        constructor() : this(
            Proxy.newProxyInstance(ListManagerApi::class.java.classLoader, arrayOf(ListManagerApi::class.java)) { _, m, _ ->
                error("Unexpected API call: ${m.name}")
            } as ListManagerApi
        )

        val addCalls = mutableListOf<Pair<Long, AddItemRequest>>()
        val updateCalls = mutableListOf<Pair<Long, UpdateItemRequest>>()
        val deleteCalls = mutableListOf<Long>()
        val clearCalls = mutableListOf<Long>()
        val completeCalls = mutableListOf<Long>()
        var item: suspend () -> Response<GlobalSessionItemDTO> = { throw IOException("no network") }
        var removal: suspend () -> Response<Unit> = { Response.success(Unit) }

        val calls get() = addCalls.size + updateCalls.size + deleteCalls.size + clearCalls.size + completeCalls.size

        override suspend fun addSessionItem(sessionId: Long, request: AddItemRequest): Response<GlobalSessionItemDTO> {
            addCalls += sessionId to request
            return item()
        }
        override suspend fun updateSessionItem(itemId: Long, request: UpdateItemRequest): Response<GlobalSessionItemDTO> {
            updateCalls += itemId to request
            return item()
        }
        override suspend fun deleteSessionItem(itemId: Long): Response<Unit> {
            deleteCalls += itemId
            return removal()
        }
        override suspend fun clearSession(sessionId: Long): Response<Unit> {
            clearCalls += sessionId
            return removal()
        }
        override suspend fun completeSession(sessionId: Long): Response<CompleteSessionResponse> {
            completeCalls += sessionId
            val closed = GlobalSessionDTO(
                id = sessionId, name = "List", is_active = false, created_at = "2026-06-10T00:00:00",
                completed_at = "2026-06-10T00:01:00", version = 1, owner_user_id = 0, team_id = null,
            )
            return Response.success(CompleteSessionResponse(closed, emptyMap(), 0, 0))
        }
    }

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        db.distributorDao().insert(DistributorEntity(1, "Supplier"))
        db.productDao().insert(ProductEntity(7, "Product", 1))
        db.sessionDao().insert(SessionEntity(id = 10))
        // An offline list, not created on the server yet.
        db.sessionDao().insert(SessionEntity(id = -1, isActive = false))
        Unit
    }

    @After fun close() = db.close()

    private suspend fun edit(change: suspend SessionRepository.() -> Unit) = db.sending(api) { send(change) }

    private suspend fun onServer(quantity: Int = 2, version: Int = 4, sessionId: Long = 10) =
        db.sessionItemDao().insert(SessionItemEntity(300, sessionId, 7, quantity, version))

    private suspend fun row(sessionId: Long = 10) = db.sessionItemDao().getItem(sessionId, 7)

    private suspend fun queue(): List<PendingOperationEntity> = db.pendingOperationDao().getUnfinished()

    private fun PendingOperationEntity.data() = Json.decodeFromString<OperationData>(operationData)

    private fun dto(id: Long, quantity: Int, version: Int) = GlobalSessionItemDTO(
        id = id, session_id = 10, product_id = 7, quantity = quantity, version = version,
        created_at = "2026-06-10T00:00:00", updated_at = "2026-06-10T00:00:00",
        product_name = null, distributor_name = null,
    )

    @Test fun requestSerialization_preservesBackendIdempotencyField() {
        val gson = com.google.gson.Gson()
        val add = gson.toJsonTree(AddItemRequest(7, 3, "add-key")).asJsonObject
        val update = gson.toJsonTree(UpdateItemRequest(4, 2, "update-key")).asJsonObject
        assertEquals("add-key", add.get("idempotency_key").asString)
        assertEquals("update-key", update.get("idempotency_key").asString)
        assertEquals(7, add.get("product_id").asInt)
        assertEquals(2, update.get("version").asInt)
        assertFalse(add.has("idempotencyKey"))
    }

    @Test fun `an edit is queued before its request`() = runBlocking {
        var queued = 0
        api.item = { queued = queue().size; Response.success(dto(500, 1, 1)) }
        edit { addOrIncrementItem(10, 7) }
        assertEquals("The edit must survive a crash during the request", 1, queued)
    }

    @Test fun `a canceled request keeps its edit, and the next one still goes out`() = runBlocking {
        api.item = { throw CancellationException("stopped") }
        db.sending(api) {
            send { addOrIncrementItem(10, 7) }
            assertEquals("IN_PROGRESS", queue().single().status)
            api.item = { Response.success(dto(500, 1, 1)) }
            send { addOrIncrementItem(10, 7) }
        }
        assertTrue(queue().isEmpty())
    }

    @Test fun `a lost answer is asked for again with the same identity`() = runBlocking {
        val seen = mutableSetOf<String>()
        var serverQuantity = 0
        var loseResponse = true
        api.item = {
            val request = api.addCalls.last().second
            if (seen.add(requireNotNull(request.idempotency_key))) serverQuantity += request.quantity
            if (loseResponse) {
                loseResponse = false
                throw IOException("response lost after commit")
            }
            Response.success(dto(500, serverQuantity, 1))
        }
        edit { addOrIncrementItem(10, 7, 3) }
        assertEquals(3, row()!!.quantity)
        db.sending(api) { outbox.requestSend() }

        assertEquals(2, api.addCalls.size)
        assertEquals(1, seen.size)
        assertEquals(3, serverQuantity)
        assertTrue(queue().isEmpty())
    }

    @Test fun `legacy queued add receives a durable key before its first replay`() = runBlocking {
        val legacy = Json.encodeToString(OperationData.serializer(), OperationData.AddSessionItem(10, 7, 3))
        db.pendingOperationDao().insert(PendingOperationEntity(
            operationType = "ADD_SESSION_ITEM", resourceType = "SESSION_ITEM",
            resourceId = null, operationData = legacy, status = "PENDING",
        ))
        val pending = PendingOperationRepository(db.pendingOperationDao())
        val stored = db.pendingOperationDao().getAllPending().single()
        val first = pending.prepareForReplay(stored)
        val second = pending.prepareForReplay(stored)
        assertNotNull((first.data() as OperationData.AddSessionItem).idempotencyKey)
        assertEquals(first.operationData, second.operationData)
        assertEquals(first.operationData, db.pendingOperationDao().getAllPending().single().operationData)
    }

    @Test fun `two distinct adds receive different identities`() = runBlocking {
        edit { addOrIncrementItem(10, 7); addOrIncrementItem(10, 7) }
        val keys = queue().map { (it.data() as OperationData.AddSessionItem).idempotencyKey }
        assertTrue(keys.all { !it.isNullOrBlank() })
        assertEquals(2, keys.toSet().size)
    }

    @Test fun `server error retains the queued local edit`() = runBlocking {
        api.item = { Response.error(503, "unavailable".toResponseBody()) }
        edit { addOrIncrementItem(10, 7, 3) }
        assertEquals(3, row()!!.quantity)
        assertEquals(1, queue().size)
    }

    @Test fun `online add gives the local row the server id`() = runBlocking {
        api.item = { Response.success(dto(500, 1, 1)) }
        edit { addOrIncrementItem(10, 7, 1) }

        val (sessionId, request) = api.addCalls.single()
        assertEquals(10L, sessionId)
        assertEquals(AddItemRequest(product_id = 7, quantity = 1), request.copy(idempotency_key = null))
        assertEquals(SessionItemEntity(500, 10, 7, 1, 1), db.sessionItemDao().getItems(10).single())
        assertTrue(queue().isEmpty())
    }

    @Test fun `offline add is saved and queued once`() = runBlocking {
        edit { addOrIncrementItem(10, 7, 3) }

        assertEquals(3, row()!!.quantity)
        val data = queue().single().data() as OperationData.AddSessionItem
        assertEquals(Triple(10L, 7L, 3), Triple(data.sessionId, data.productId, data.quantity))
    }

    @Test fun `edits of an offline list wait for the list itself`() = runBlocking {
        // Without its creation first in the queue, nothing here may be sent.
        val list = SessionRepository(
            db.sessionDao(), db.sessionItemDao(), Outbox.None,
            PendingOperationRepository(db.pendingOperationDao()),
            SessionTransaction.room(db),
        )
        list.addOrIncrementItem(-1, 7, 2)
        assertEquals(2, row(-1)!!.quantity)
        list.setItemQuantity(-1, 7, 5)
        list.deleteItem(-1, 7)
        list.clearSession(-1)
        list.completeSessionWriteThrough(-1)

        assertEquals(
            listOf("ADD_SESSION_ITEM", "UPDATE_SESSION_ITEM", "DELETE_SESSION_ITEM", "CLEAR_SESSION", "COMPLETE_SESSION"),
            queue().map { it.operationType },
        )
        assertTrue(queue().all { it.status == "WAITING" })
        assertNull(row(-1))
    }

    @Test fun `offline delete is queued with the row's id`() = runBlocking {
        onServer()
        api.removal = { throw IOException("no network") }
        edit { deleteItem(10, 7) }

        assertNull(row())
        assertEquals(300L, (queue().single().data() as OperationData.DeleteSessionItem).itemId)
    }

    @Test fun `deleting a product that is not on the list does nothing`() = runBlocking {
        edit { deleteItem(10, 7) }
        assertEquals(0, api.calls)
        assertTrue(queue().isEmpty())
    }

    @Test fun `completing closes the list here and on the server`() = runBlocking {
        edit { completeSessionWriteThrough(10) }
        assertFalse(db.sessionDao().getById(10)!!.isActive)
        assertEquals(listOf(10L), api.completeCalls)
        assertTrue(queue().isEmpty())
    }

    @Test fun `clearing empties the list here and on the server`() = runBlocking {
        onServer()
        edit { clearSession(10) }
        assertNull(row())
        assertEquals(listOf(10L), api.clearCalls)
        assertTrue(queue().isEmpty())
    }

    @Test fun `a new quantity is sent with the row's version and takes the server's`() = runBlocking {
        onServer()
        api.item = { Response.success(dto(300, 5, 5)) }
        edit { setItemQuantity(10, 7, 5) }

        val (itemId, request) = api.updateCalls.single()
        assertEquals(300L, itemId)
        assertEquals(UpdateItemRequest(quantity = 5, version = 4), request.copy(idempotency_key = null))
        assertEquals(5 to 5, row()!!.let { it.quantity to it.version })
        assertTrue(queue().isEmpty())
    }

    @Test fun `quantity zero deletes, and a row already gone is fine`() = runBlocking {
        onServer()
        api.removal = { Response.error(404, "gone".toResponseBody()) }
        edit { setItemQuantity(10, 7, 0) }
        assertNull(row())
        assertEquals(listOf(300L), api.deleteCalls)
        assertTrue(queue().isEmpty())
    }

    @Test fun `offline quantity keeps the version and identity it was sent with`() = runBlocking {
        onServer()
        edit { setItemQuantity(10, 7, 9) }

        assertEquals(9, row()!!.quantity)
        val data = queue().single().data() as OperationData.UpdateSessionItem
        assertEquals(Triple(300L, 9, 4), Triple(data.itemId, data.quantity, data.version))
        assertEquals(data.idempotencyKey, api.updateCalls.single().second.idempotency_key)
    }
}
