package com.darius.listmanager.usecase

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.SessionRepository
import com.darius.listmanager.data.repository.SessionTransaction
import com.darius.listmanager.data.usecase.UndoAddUseCase
import com.darius.listmanager.network.ListManagerApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class UndoAddUseCaseTest {
    private lateinit var database: AppDatabase
    private val offlineApi = Proxy.newProxyInstance(
        ListManagerApi::class.java.classLoader, arrayOf(ListManagerApi::class.java)
    ) { _, _, _ -> throw IOException("No connection") } as ListManagerApi

    @Before fun open() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database.distributorDao().insert(DistributorEntity(1, "Distribuitor"))
        database.productDao().insert(ProductEntity(2, "Lapte", 1))
        database.sessionDao().insert(SessionEntity(id = 1))
        Unit
    }

    @After fun close() = database.close()

    /** The quantity left after undoing an add of [added], null when the product is gone. */
    private fun undo(current: Int?, added: Int): Int? = runBlocking {
        val items = database.sessionItemDao()
        if (current != null) items.insert(SessionItemEntity(5, 1, 2, current))
        val repository = SessionRepository(
            database.sessionDao(), items, offlineApi,
            PendingOperationRepository(database.pendingOperationDao()), SessionTransaction.room(database),
        )
        UndoAddUseCase(repository).execute(sessionId = 1, productId = 2, added = added)
        items.getItem(1, 2)?.quantity
    }

    @Test fun removesTheProduct_whenThisAddWasAllThereWas() = assertNull(undo(current = 2, added = 2))

    @Test fun keepsWhatWasThereBeforeTheAdd() = assertEquals(3, undo(current = 5, added = 2))

    @Test fun keepsWhatSomeoneElseAddedAfterwards() = assertEquals(8, undo(current = 9, added = 1))

    @Test fun neverGoesBelowZero_whenSomeoneLoweredItMeanwhile() = assertNull(undo(current = 1, added = 3))

    @Test fun doesNothing_whenTheProductIsAlreadyGone() {
        assertNull(undo(current = null, added = 2))
        assertTrue(runBlocking { database.pendingOperationDao().getUnfinishedForUser(0) }.isEmpty())
    }
}
