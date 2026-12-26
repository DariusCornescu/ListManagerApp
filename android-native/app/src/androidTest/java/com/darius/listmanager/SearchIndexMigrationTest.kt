package com.darius.listmanager

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The search index upgrade against the device's own SQLite. */
@RunWith(AndroidJUnit4::class)
class SearchIndexMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() {
        context.deleteDatabase(NAME)
    }

    @Test
    fun upgradeFromVersion10FindsDiacritics() = runBlocking {
        context.deleteDatabase(NAME)
        open().use {
            it.distributorDao().insert(DistributorEntity(1, "Furnizor"))
            it.productDao().insert(ProductEntity(1, "Pâine albă", 1))
            it.productDao().insert(ProductEntity(2, "Şurub ţeapăn", 1))
        }
        downgradeIndexToVersion10()

        open().use {
            val dao = it.productDao()
            assertEquals(listOf(1L), dao.searchFtsRaw("\"paine alba\"").map { p -> p.id })
            assertEquals(listOf(2L), dao.searchFtsRaw("\"surub teapan\"").map { p -> p.id })
            dao.insert(ProductEntity(3, "Țeavă", 1))
            assertEquals(listOf(3L), dao.searchFtsRaw("teava").map { p -> p.id })
        }
    }

    private fun open(): AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, NAME)
        .addMigrations(*AppDatabase.MIGRATIONS)
        .build()

    private inline fun AppDatabase.use(block: (AppDatabase) -> Unit) {
        try {
            block(this)
        } finally {
            close()
        }
    }

    /** Version 10 differed only in the index's tokenizer and Room's identity hash. */
    private fun downgradeIndexToVersion10() {
        val db = SQLiteDatabase.openDatabase(
            context.getDatabasePath(NAME).path, null, SQLiteDatabase.OPEN_READWRITE,
        )
        try {
            db.execSQL("DROP TABLE products_fts")
            db.execSQL(
                "CREATE VIRTUAL TABLE products_fts USING FTS4(`name` TEXT NOT NULL, " +
                    "`aliases` TEXT NOT NULL, content=`products`)"
            )
            db.execSQL("INSERT INTO products_fts(products_fts) VALUES('rebuild')")
            db.execSQL(
                "UPDATE room_master_table SET identity_hash = 'e2b5006cc5e3de68a472c6d107938190'"
            )
            db.version = 10
        } finally {
            db.close()
        }
    }

    private companion object {
        const val NAME = "search_index_migration.db"
    }
}
