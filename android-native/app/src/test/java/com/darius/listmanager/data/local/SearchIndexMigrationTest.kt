package com.darius.listmanager.data.local

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.util.QueryVariants
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Upgrades a real version 10 file, built with the statements Room generated for that version,
 * through the production migrations. There is no destructive fallback here, so a missing or
 * wrong migration fails instead of emptying the database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchIndexMigrationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var database: AppDatabase? = null

    @Before
    fun clear() {
        context.deleteDatabase(NAME)
    }

    @After
    fun close() {
        database?.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun everyRowSurvivesAndTheSearchFindsDiacritics() {
        val before = createVersion10()
        assertTrue(before.values.all { it.isNotEmpty() })

        val migrated = open()
        val db = migrated.openHelper.writableDatabase

        assertEquals(11, db.version)
        before.forEach { (table, rows) ->
            val after = db.query("SELECT * FROM $table ORDER BY rowid").use { it.rows() }
            assertEquals(table, rows, after)
        }
        assertEquals(listOf(1L), migrated.spoken("pâine albă"))
        assertEquals(listOf(1L), migrated.spoken("franzelă"))
        assertEquals(listOf(2L), migrated.spoken("surubelnita"))
        assertEquals(listOf(3L), migrated.spoken("pensulă"))
        db.query("INSERT INTO products_fts(products_fts) VALUES('integrity-check')").use { it.count }
    }

    @Test
    fun theIndexFollowsProductsWrittenAfterTheUpgrade() = runBlocking {
        createVersion10()
        val migrated = open()
        val products = migrated.productDao()

        products.insert(ProductEntity(4, "Țeavă zincată", 1))
        assertEquals(listOf(4L), migrated.spoken("teava zincata"))

        products.update(ProductEntity(4, "Cârlig", 1, "agățătoare"))
        assertEquals(emptyList<Long>(), migrated.spoken("teava"))
        assertEquals(listOf(4L), migrated.spoken("carlig"))
        assertEquals(listOf(4L), migrated.spoken("agatatoare"))

        // A product that existed before the upgrade, changed and removed after it.
        products.update(ProductEntity(3, "Trafalet", 1))
        assertEquals(emptyList<Long>(), migrated.spoken("pensula"))
        assertEquals(listOf(3L), migrated.spoken("trafalet"))
        products.deleteById(3)
        products.deleteById(4)
        assertEquals(emptyList<Long>(), migrated.spoken("trafalet"))
        assertEquals(emptyList<Long>(), migrated.spoken("carlig"))
    }

    private fun open(): AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, NAME)
        .addMigrations(*AppDatabase.MIGRATIONS)
        .allowMainThreadQueries()
        .build()
        .also { database = it }

    private fun AppDatabase.spoken(phrase: String): List<Long> = runBlocking {
        productDao().searchFtsRaw(QueryVariants.toFtsQuery(QueryVariants.generate(phrase)))
            .map { it.id }
    }

    /** Creates and fills the file, and returns every table's rows. */
    private fun createVersion10(): Map<String, List<List<String?>>> {
        val file = context.getDatabasePath(NAME)
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            VERSION_10_SCHEMA.forEach(db::execSQL)
            ROWS.forEach(db::execSQL)
            db.version = 10
            // The old tokenizer keeps the diacritics, so this is what the upgrade has to change.
            db.rawQuery("SELECT docid FROM products_fts WHERE products_fts MATCH 'paine'", null)
                .use { assertEquals(0, it.count) }
            return TABLES.associateWith { table ->
                db.rawQuery("SELECT * FROM $table ORDER BY rowid", null).use { it.rows() }
            }
        } finally {
            db.close()
        }
    }

    private fun android.database.Cursor.rows(): List<List<String?>> = buildList {
        while (moveToNext()) {
            add(
                (0 until columnCount).map { column ->
                    if (getType(column) == android.database.Cursor.FIELD_TYPE_BLOB) {
                        getBlob(column).joinToString()
                    } else {
                        getString(column)
                    }
                }
            )
        }
    }

    private companion object {
        const val NAME = "search_index_migration.db"

        val TABLES = listOf(
            "distributors", "products", "sessions", "session_items", "unknown_products",
            "pending_operations", "needs_review", "product_embeddings", "inventory_items",
        )

        val ROWS = listOf(
            "INSERT INTO distributors VALUES (1, 'Furnizor Ștefan')",
            "INSERT INTO products VALUES (1, 'Pâine albă', 1, 'franzelă')",
            "INSERT INTO products VALUES (2, 'Șurubelniță lată', 1, NULL)",
            "INSERT INTO products VALUES (3, 'Pensula rotunda', 1, '')",
            "INSERT INTO sessions VALUES (-1, 'Listă offline', 100, 1, NULL, 7, 'offline-uuid')",
            "INSERT INTO session_items VALUES (20, -1, 1, 4, 1)",
            "INSERT INTO unknown_products VALUES (1, 'trambul galben')",
            "INSERT INTO pending_operations VALUES (1, 'ADD_SESSION_ITEM', 'SESSION_ITEM', 20, " +
                "'{}', 'PENDING', 2, 'offline', 1, 2, 3, 'LATEST_WINS', 7)",
            "INSERT INTO needs_review VALUES (1, 'ciment', -1, 123)",
            "INSERT INTO product_embeddings VALUES (1, x'01020304', 'v1')",
            "INSERT INTO inventory_items VALUES (1, 'Șurub 4x40', 2, 5.5, 1200, 123, 'inv-1', 3, 7, NULL)",
        )

        val VERSION_10_SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS `distributors` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `distributorName` TEXT NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_distributors_distributorName` ON `distributors` (`distributorName`)",
            "CREATE TABLE IF NOT EXISTS `products` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `distributorId` INTEGER NOT NULL, `aliases` TEXT, FOREIGN KEY(`distributorId`) REFERENCES `distributors`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_products_distributorId` ON `products` (`distributorId`)",
            "CREATE VIRTUAL TABLE IF NOT EXISTS `products_fts` USING FTS4(`name` TEXT NOT NULL, `aliases` TEXT NOT NULL, content=`products`)",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_BEFORE_UPDATE BEFORE UPDATE ON `products` BEGIN DELETE FROM `products_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_BEFORE_DELETE BEFORE DELETE ON `products` BEGIN DELETE FROM `products_fts` WHERE `docid`=OLD.`rowid`; END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_AFTER_UPDATE AFTER UPDATE ON `products` BEGIN INSERT INTO `products_fts`(`docid`, `name`, `aliases`) VALUES (NEW.`rowid`, NEW.`name`, NEW.`aliases`); END",
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_AFTER_INSERT AFTER INSERT ON `products` BEGIN INSERT INTO `products_fts`(`docid`, `name`, `aliases`) VALUES (NEW.`rowid`, NEW.`name`, NEW.`aliases`); END",
            "CREATE TABLE IF NOT EXISTS `sessions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `isActive` INTEGER NOT NULL, `teamId` INTEGER, `accountUserId` INTEGER NOT NULL DEFAULT -1, `clientUuid` TEXT)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_sessions_clientUuid` ON `sessions` (`clientUuid`)",
            "CREATE TABLE IF NOT EXISTS `session_items` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sessionId` INTEGER NOT NULL, `productId` INTEGER NOT NULL, `quantity` INTEGER NOT NULL, `version` INTEGER NOT NULL, FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`productId`) REFERENCES `products`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE INDEX IF NOT EXISTS `index_session_items_sessionId` ON `session_items` (`sessionId`)",
            "CREATE INDEX IF NOT EXISTS `index_session_items_productId` ON `session_items` (`productId`)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_session_items_sessionId_productId` ON `session_items` (`sessionId`, `productId`)",
            "CREATE TABLE IF NOT EXISTS `unknown_products` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `spokenText` TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `pending_operations` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `operationType` TEXT NOT NULL, `resourceType` TEXT NOT NULL, `resourceId` INTEGER, `operationData` TEXT NOT NULL, `status` TEXT NOT NULL, `retryCount` INTEGER NOT NULL, `lastError` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `scheduledFor` INTEGER NOT NULL, `conflictStrategy` TEXT NOT NULL, `userId` INTEGER)",
            "CREATE TABLE IF NOT EXISTS `needs_review` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `spokenText` TEXT NOT NULL, `sessionId` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `product_embeddings` (`productId` INTEGER NOT NULL, `vector` BLOB NOT NULL, `modelVersion` TEXT NOT NULL, PRIMARY KEY(`productId`), FOREIGN KEY(`productId`) REFERENCES `products`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            "CREATE TABLE IF NOT EXISTS `inventory_items` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `productId` INTEGER, `quantity` REAL, `priceBani` INTEGER, `createdAt` INTEGER NOT NULL, `itemUuid` TEXT NOT NULL, `version` INTEGER NOT NULL DEFAULT 1, `accountUserId` INTEGER NOT NULL DEFAULT -1, `teamId` INTEGER)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_inventory_items_itemUuid` ON `inventory_items` (`itemUuid`)",
            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'e2b5006cc5e3de68a472c6d107938190')",
        )
    }
}
