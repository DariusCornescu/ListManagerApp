package com.darius.listmanager.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.darius.listmanager.data.local.dao.*
import com.darius.listmanager.data.local.entity.*
import com.darius.listmanager.util.DatabaseSeeder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Database(
    entities = [
        DistributorEntity::class,
        ProductEntity::class,
        ProductFts::class,
        SessionEntity::class,
        SessionItemEntity::class,
        UnknownProductEntity::class,
        PendingOperationEntity::class,
        NeedsReviewEntity::class,
        ProductEmbeddingEntity::class,
        InventoryItemEntity::class
    ],
    version = 11,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun distributorDao(): DistributorDao
    abstract fun productDao(): ProductDao
    abstract fun sessionDao(): SessionDao
    abstract fun sessionItemDao(): SessionItemDao
    abstract fun unknownDao(): UnknownDao
    abstract fun pendingOperationDao(): PendingOperationDao
    abstract fun needsReviewDao(): NeedsReviewDao
    abstract fun productEmbeddingDao(): ProductEmbeddingDao
    abstract fun inventoryItemDao(): InventoryItemDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = builder(context.applicationContext, "list_manager_db")
                    .addCallback(object : RoomDatabase.Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            super.onCreate(db)
                            // Seed database on first creation
                            INSTANCE?.let { database ->
                                CoroutineScope(Dispatchers.IO).launch {
                                    DatabaseSeeder.seed(database)
                                }
                            }
                        }
                    })
                    .build()
                INSTANCE = instance
                instance
            }
        }

        /**
         * Only the development versions before 7 may be recreated. Any other version this
         * build can't open, such as one written by a newer build, fails instead of silently
         * deleting unsent work.
         */
        internal fun builder(context: Context, name: String): RoomDatabase.Builder<AppDatabase> =
            Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(*MIGRATIONS)
                .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1, 2, 3, 4, 5, 6)

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Existing rows cannot be attributed safely. Keep them on disk
                // under a quarantine scope rather than assigning them to the
                // next account that signs in.
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN accountUserId INTEGER NOT NULL DEFAULT -1"
                )
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN clientUuid TEXT")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_sessions_clientUuid " +
                        "ON sessions(clientUuid)"
                )
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Existing rows keep every value and stay unclaimed until an account opens the
                // inventory; see InventoryRepository.adoptLegacyRows.
                db.execSQL("ALTER TABLE inventory_items ADD COLUMN itemUuid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE inventory_items ADD COLUMN version INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE inventory_items ADD COLUMN accountUserId INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE inventory_items ADD COLUMN teamId INTEGER")
                db.execSQL("UPDATE inventory_items SET itemUuid = lower(hex(randomblob(16)))")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_inventory_items_itemUuid " +
                        "ON inventory_items(itemUuid)"
                )
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Only the search index changes tokenizer. It holds no data of its own, so it
                // is dropped and rebuilt from the products table.
                listOf("BEFORE_UPDATE", "BEFORE_DELETE", "AFTER_UPDATE", "AFTER_INSERT").forEach {
                    db.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_products_fts_$it")
                }
                db.execSQL("DROP TABLE IF EXISTS `products_fts`")
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `products_fts` USING FTS4(" +
                        "`name` TEXT NOT NULL, `aliases` TEXT NOT NULL, " +
                        "tokenize=unicode61, content=`products`)"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_BEFORE_UPDATE " +
                        "BEFORE UPDATE ON `products` BEGIN " +
                        "DELETE FROM `products_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_BEFORE_DELETE " +
                        "BEFORE DELETE ON `products` BEGIN " +
                        "DELETE FROM `products_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_AFTER_UPDATE " +
                        "AFTER UPDATE ON `products` BEGIN " +
                        "INSERT INTO `products_fts`(`docid`, `name`, `aliases`) " +
                        "VALUES (NEW.`rowid`, NEW.`name`, NEW.`aliases`); END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_products_fts_AFTER_INSERT " +
                        "AFTER INSERT ON `products` BEGIN " +
                        "INSERT INTO `products_fts`(`docid`, `name`, `aliases`) " +
                        "VALUES (NEW.`rowid`, NEW.`name`, NEW.`aliases`); END"
                )
                db.execSQL("INSERT INTO `products_fts`(`products_fts`) VALUES('rebuild')")
            }
        }

        // Declared after the migrations: a companion initializes its properties in order.
        val MIGRATIONS = arrayOf(MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11)
    }
}
