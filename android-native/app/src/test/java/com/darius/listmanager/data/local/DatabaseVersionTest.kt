package com.darius.listmanager.data.local

import android.database.sqlite.SQLiteDatabase
import com.darius.listmanager.data.local.entity.UnknownProductEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** What the production database settings do with a file written by another app version. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DatabaseVersionTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    @After
    fun clear() {
        context.deleteDatabase(NAME)
    }

    @Test
    fun aDatabaseFromANewerAppIsRefusedAndKeepsItsRows() {
        createCurrent()
        setVersion(NEWER)

        val older = open()
        try {
            assertThrows(IllegalStateException::class.java) { older.openHelper.writableDatabase }
        } finally {
            older.close()
        }

        assertEquals(NEWER, onDisk { it.version })
        assertEquals(1, onDisk { db -> db.rawQuery("SELECT * FROM unknown_products", null).use { it.count } })

        // Installing the newer app again finds everything where it was.
        setVersion(CURRENT)
        assertEquals(listOf("trambul galben"), spokenTexts())
    }

    @Test
    fun aDevelopmentDatabaseFromBeforeVersion7IsRecreated() {
        createCurrent()
        setVersion(6)

        assertEquals(emptyList<String>(), spokenTexts())
        assertEquals(CURRENT, onDisk { it.version })
    }

    private fun createCurrent() {
        val db = open()
        try {
            runBlocking { db.unknownDao().insert(UnknownProductEntity(spokenText = "trambul galben")) }
        } finally {
            db.close()
        }
        assertEquals(CURRENT, onDisk { it.version })
    }

    private fun spokenTexts(): List<String> {
        val db = open()
        return try {
            runBlocking { db.unknownDao().getAll().map { it.spokenText } }
        } finally {
            db.close()
        }
    }

    private fun open(): AppDatabase = AppDatabase.builder(context, NAME).allowMainThreadQueries().build()

    private fun setVersion(version: Int) = onDisk { it.version = version }

    private fun <T> onDisk(block: (SQLiteDatabase) -> T): T = SQLiteDatabase.openDatabase(
        context.getDatabasePath(NAME).path, null, SQLiteDatabase.OPEN_READWRITE,
    ).use(block)

    private companion object {
        const val NAME = "database_version_test"
        const val CURRENT = 11
        const val NEWER = 12
    }
}
