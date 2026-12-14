package com.darius.listmanager.usecase

import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.NeedsReviewEntity
import com.darius.listmanager.data.local.entity.PendingOperationEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.local.entity.UnknownProductEntity
import com.darius.listmanager.data.model.SyncResult
import com.darius.listmanager.data.repository.PendingOperationRepository
import com.darius.listmanager.data.repository.SessionRepository
import com.darius.listmanager.data.repository.SessionTransaction
import com.darius.listmanager.data.usecase.PrePdfCheckResult
import com.darius.listmanager.data.usecase.PreparePrePdfCheckUseCase
import com.darius.listmanager.data.workspace.Workspace
import com.darius.listmanager.data.workspace.WorkspaceSessionResolver
import com.darius.listmanager.network.ListManagerApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PreparePrePdfCheckUseCaseTest {
    private lateinit var db: AppDatabase
    private lateinit var sessionRepository: SessionRepository

    @Before
    fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        db.distributorDao().insert(DistributorEntity(1, "Distribuitor B"))
        db.distributorDao().insert(DistributorEntity(2, "Distribuitor A"))
        db.productDao().insert(ProductEntity(10, "Lapte", 2))
        db.productDao().insert(ProductEntity(11, "Paine", 2))
        db.productDao().insert(ProductEntity(12, "Faina", 1))
        db.sessionDao().insert(SessionEntity(id = 50, name = "Live", isActive = true, accountUserId = 1))
        db.sessionItemDao().insert(SessionItemEntity(100, 50, 10, 2))
        db.sessionItemDao().insert(SessionItemEntity(101, 50, 11, 3))
        db.sessionItemDao().insert(SessionItemEntity(102, 50, 12, 4))

        val unusedApi = Proxy.newProxyInstance(
            ListManagerApi::class.java.classLoader,
            arrayOf(ListManagerApi::class.java),
        ) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ListManagerApi
        sessionRepository = SessionRepository(
            sessionDao = db.sessionDao(),
            sessionItemDao = db.sessionItemDao(),
            api = unusedApi,
            pendingOps = PendingOperationRepository(db.pendingOperationDao(), currentUserId = { 1L }),
            transaction = SessionTransaction.room(db),
            currentUserId = { 1L },
        )
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun syncsBeforeReadingSummaryAndGroupsByDistributor() = runBlocking {
        val calls = mutableListOf<String>()
        val useCase = PreparePrePdfCheckUseCase(
            sessionRepository = sessionRepository,
            needsReviewDao = db.needsReviewDao(),
            unknownDao = db.unknownDao(),
            pendingOperationDao = db.pendingOperationDao(),
            syncPendingOperations = {
                calls += "push"
                SyncResult.Success()
            },
            resolveWorkspace = {
                calls += "pull"
                // Teammate item arrives during pull
                db.productDao().insert(ProductEntity(13, "Zahar", 1))
                db.sessionItemDao().insert(SessionItemEntity(103, 50, 13, 1))
                WorkspaceSessionResolver.ResolveResult.Resolved(50)
            },
            currentUserId = { 1L },
            isLoggedIn = { true },
        )

        val result = useCase.execute(Workspace.Personal) as PrePdfCheckResult.Ready
        val summary = result.summary

        assertEquals(listOf("push", "pull"), calls)
        assertFalse(summary.hasWarnings)
        assertNull(summary.syncWarning)
        assertEquals(50L, summary.sessionId)
        assertEquals(4, summary.totalItems)
        assertEquals(10, summary.totalQuantity)
        assertEquals(2, summary.distributors.size)
        assertEquals("Distribuitor A", summary.distributors[0].distributorName)
        assertEquals(2, summary.distributors[0].itemCount)
        assertEquals(5, summary.distributors[0].totalQuantity)
        assertEquals("Distribuitor B", summary.distributors[1].distributorName)
        assertEquals(2, summary.distributors[1].itemCount)
        assertEquals(5, summary.distributors[1].totalQuantity)
    }

    @Test
    fun surfacesReviewUnknownPendingConflictsAndOfflineWarnings() = runBlocking {
        db.needsReviewDao().insert(NeedsReviewEntity(spokenText = "ciment", sessionId = 50, createdAt = 1L))
        db.unknownDao().insert(UnknownProductEntity(spokenText = "trambul galben"))
        db.unknownDao().insert(UnknownProductEntity(spokenText = "alta piesa"))
        db.pendingOperationDao().insert(
            PendingOperationEntity(
                operationType = "UPDATE_SESSION_ITEM",
                resourceType = "SESSION_ITEM",
                resourceId = 100,
                operationData = "{}",
                status = "FAILED",
                scheduledFor = Long.MAX_VALUE,
                userId = 1L,
            )
        )

        val useCase = PreparePrePdfCheckUseCase(
            sessionRepository = sessionRepository,
            needsReviewDao = db.needsReviewDao(),
            unknownDao = db.unknownDao(),
            pendingOperationDao = db.pendingOperationDao(),
            syncPendingOperations = { SyncResult.Error("Offline", retryable = true) },
            resolveWorkspace = { WorkspaceSessionResolver.ResolveResult.Offline },
            currentUserId = { 1L },
            isLoggedIn = { true },
        )

        val result = useCase.execute(Workspace.Personal, fallbackSessionId = 50L) as PrePdfCheckResult.Ready
        val summary = result.summary

        assertTrue(summary.hasWarnings)
        assertNotNull(summary.syncWarning)
        assertEquals(1, summary.needsReviewCount)
        assertEquals(2, summary.unknownCount)
        assertEquals(1, summary.pendingOpsCount)
        assertEquals(1, summary.heldConflictsCount)
    }

    @Test
    fun propagatesAccessLostFromWorkspaceResolve() = runBlocking {
        val useCase = PreparePrePdfCheckUseCase(
            sessionRepository = sessionRepository,
            needsReviewDao = db.needsReviewDao(),
            unknownDao = db.unknownDao(),
            pendingOperationDao = db.pendingOperationDao(),
            syncPendingOperations = { SyncResult.Success() },
            resolveWorkspace = { WorkspaceSessionResolver.ResolveResult.AccessLost },
            currentUserId = { 1L },
            isLoggedIn = { true },
        )

        val result = useCase.execute(Workspace.Team(7, "Magazin"))
        assertEquals(PrePdfCheckResult.AccessLost, result)
    }
}
