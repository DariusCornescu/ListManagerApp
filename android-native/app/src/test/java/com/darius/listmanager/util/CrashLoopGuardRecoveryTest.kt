package com.darius.listmanager.util

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.InventoryItemEntity
import com.darius.listmanager.data.local.entity.NeedsReviewEntity
import com.darius.listmanager.data.local.entity.PendingOperationEntity
import com.darius.listmanager.data.local.entity.ProductEmbeddingEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.local.entity.UnknownProductEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.RandomAccessFile
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CrashLoopGuardRecoveryTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private fun openDiskDb(): AppDatabase = Room.databaseBuilder(
        context,
        AppDatabase::class.java,
        "list_manager_db",
    ).allowMainThreadQueries().build()

    private fun triggerCrashLoop() {
        repeat(CrashLoopPolicy.HEAL_THRESHOLD) {
            assertFalse(CrashLoopGuard.onAppStart(context))
            ShadowSystemClock.advanceBy(Duration.ofMillis(10))
            CrashLoopGuard.onCrash(context)
        }
    }

    @Before
    fun setUp() {
        context.getSharedPreferences("crash_loop_guard", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("catalog_sync", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.deleteDatabase("list_manager_db")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("crash_loop_guard", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("catalog_sync", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.deleteDatabase("list_manager_db")
    }

    @Test
    fun threeRapidStartupCrashes_clearCacheButPreserveUnsentWork() = runBlocking {
        val db = openDiskDb()
        try {
            db.distributorDao().insert(DistributorEntity(id = 1, distributorName = "ServerDist"))
            db.distributorDao().insert(DistributorEntity(id = 2, distributorName = "OfflineDist"))
            db.productDao().insert(ProductEntity(id = 10, name = "CachedProduct", distributorId = 1))
            db.productDao().insert(ProductEntity(id = 20, name = "OfflineReferenced", distributorId = 2))
            db.productEmbeddingDao().upsert(ProductEmbeddingEntity(10, byteArrayOf(1, 2, 3, 4), "v1"))

            // Server-mirrored session (safe to clear) + offline session (must keep)
            db.sessionDao().insert(SessionEntity(id = 100, name = "Server List", isActive = true, accountUserId = 1))
            db.sessionItemDao().insert(SessionItemEntity(id = 1000, sessionId = 100, productId = 10, quantity = 2))
            db.sessionDao().insert(SessionEntity(id = -1, name = "Offline List", isActive = true, accountUserId = 1))
            db.sessionItemDao().insert(SessionItemEntity(id = 2000, sessionId = -1, productId = 20, quantity = 4))

            // Unsent / local-only tables that must survive recovery
            db.pendingOperationDao().insert(
                PendingOperationEntity(
                    operationType = "ADD_SESSION_ITEM",
                    resourceType = "SESSION_ITEM",
                    resourceId = 2000,
                    operationData = "{}",
                    status = "PENDING",
                    userId = 1,
                )
            )
            db.unknownDao().insert(UnknownProductEntity(spokenText = "trambul galben"))
            db.needsReviewDao().insert(NeedsReviewEntity(spokenText = "ciment", sessionId = -1, createdAt = 123L))
            db.inventoryItemDao().insert(
                InventoryItemEntity(
                    name = "Surub 4x40",
                    quantity = 5.0,
                    priceBani = 1200,
                    createdAt = 123L,
                    itemUuid = "inv-1",
                )
            )
        } finally {
            db.close()
        }

        context.getSharedPreferences("catalog_sync", Context.MODE_PRIVATE)
            .edit().putString("products_etag", "\"etag-1\"").commit()

        triggerCrashLoop()

        assertTrue(CrashLoopGuard.onAppStart(context))
        assertTrue(context.getDatabasePath("list_manager_db").exists())
        assertNull(
            context.getSharedPreferences("catalog_sync", Context.MODE_PRIVATE)
                .getString("products_etag", null)
        )

        val healed = openDiskDb()
        try {
            // Re-syncable cache cleared
            assertTrue(healed.productEmbeddingDao().getAllForVersion("v1").isEmpty())
            assertNull(healed.sessionDao().getById(100))
            assertTrue(healed.sessionItemDao().getItems(100).isEmpty())
            assertNull(healed.productDao().getById(10))
            assertNull(healed.distributorDao().getById(1))

            // Unsent work & offline session preserved
            assertEquals(1, healed.pendingOperationDao().getUnfinished().size)
            assertEquals(listOf("trambul galben"), healed.unknownDao().getAll().map { it.spokenText })
            assertEquals(listOf("ciment"), healed.needsReviewDao().getAll().map { it.spokenText })
            assertEquals(listOf("inv-1"), healed.inventoryItemDao().getUnclaimed().map { it.itemUuid })
            assertEquals(1, healed.sessionItemDao().getItems(-1).size)
            assertEquals("OfflineReferenced", healed.productDao().getById(20)?.name)
        } finally {
            healed.close()
        }

        // Streak was reset
        assertFalse(CrashLoopGuard.onAppStart(context))
    }

    @Test
    fun threeRapidStartupCrashes_deleteDatabaseWhenFileIsCorrupt() {
        val dbFile = context.getDatabasePath("list_manager_db")
        dbFile.parentFile?.mkdirs()
        dbFile.writeBytes("not a valid sqlite database header".toByteArray())
        assertTrue(dbFile.exists())

        triggerCrashLoop()

        assertTrue(CrashLoopGuard.onAppStart(context))
        assertFalse(dbFile.exists())
        assertFalse(CrashLoopGuard.onAppStart(context))
    }

    @Test
    fun failedCleanupOnHealthyDatabase_keepsEverythingAndRetriesOnNextStart() = runBlocking {
        seedCachedAndUnsentRows()
        // Any failure that isn't corruption: here the last cleanup steps are refused.
        execOnDisk("CREATE TRIGGER block_cleanup BEFORE DELETE ON distributors BEGIN SELECT RAISE(ABORT, 'blocked'); END")

        triggerCrashLoop()

        assertFalse(CrashLoopGuard.onAppStart(context))
        val kept = openDiskDb()
        try {
            assertEquals(1, kept.pendingOperationDao().getUnfinished().size)
            assertEquals(listOf("trambul galben"), kept.unknownDao().getAll().map { it.spokenText })
            // The steps before the failure were rolled back.
            assertEquals("CachedProduct", kept.productDao().getById(10)?.name)
        } finally {
            kept.close()
        }

        execOnDisk("DROP TRIGGER block_cleanup")

        assertTrue(CrashLoopGuard.onAppStart(context))
        val healed = openDiskDb()
        try {
            assertEquals(1, healed.pendingOperationDao().getUnfinished().size)
            assertNull(healed.productDao().getById(10))
        } finally {
            healed.close()
        }
        assertFalse(CrashLoopGuard.onAppStart(context))
    }

    @Test
    fun damagedPagesBehindAValidHeader_deleteDatabase() = runBlocking {
        seedCachedAndUnsentRows()
        val dbFile = context.getDatabasePath("list_manager_db")
        RandomAccessFile(dbFile, "rw").use { file ->
            val pageSize = 4096
            assertTrue(file.length() > 2 * pageSize)
            file.seek(pageSize.toLong())
            file.write(ByteArray((file.length() - pageSize).toInt()) { 0x5A })
        }

        triggerCrashLoop()

        assertTrue(CrashLoopGuard.onAppStart(context))
        assertFalse(dbFile.exists())
    }

    private suspend fun seedCachedAndUnsentRows() {
        val db = openDiskDb()
        try {
            db.distributorDao().insert(DistributorEntity(id = 1, distributorName = "ServerDist"))
            db.productDao().insert(ProductEntity(id = 10, name = "CachedProduct", distributorId = 1))
            db.pendingOperationDao().insert(
                PendingOperationEntity(
                    operationType = "ADD_SESSION_ITEM",
                    resourceType = "SESSION_ITEM",
                    resourceId = 2000,
                    operationData = "{}",
                    status = "PENDING",
                    userId = 1,
                )
            )
            db.unknownDao().insert(UnknownProductEntity(spokenText = "trambul galben"))
        } finally {
            db.close()
        }
    }

    private fun execOnDisk(sql: String) {
        SQLiteDatabase.openDatabase(
            context.getDatabasePath("list_manager_db").path, null, SQLiteDatabase.OPEN_READWRITE,
        ).use { it.execSQL(sql) }
    }
}
