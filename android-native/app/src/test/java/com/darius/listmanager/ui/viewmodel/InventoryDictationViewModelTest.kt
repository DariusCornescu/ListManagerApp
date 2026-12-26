package com.darius.listmanager.ui.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.util.PreparedCatalogCache
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowSpeechRecognizer

/** Which rows a dictated phrase leaves in the inventory, driven through the real recognizer code. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class InventoryDictationViewModelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var database: AppDatabase
    private lateinit var inventory: InventoryViewModel
    private lateinit var job: Job
    private val viewModels = ViewModelStore()

    private fun setDatabaseSingleton(value: AppDatabase?) {
        AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, value)
    }

    @Before
    fun setup() {
        val service = ComponentName("test.recognizer", "test.recognizer.Service")
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply {
                serviceInfo = ServiceInfo().apply {
                    packageName = service.packageName
                    name = service.className
                }
            },
        )
        database = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        setDatabaseSingleton(database)
        PreparedCatalogCache.clear()
        AuthState.setLoggedIn(true, "tester", 7L)
        inventory = ViewModelProvider(viewModels, ViewModelProvider.AndroidViewModelFactory(app))[InventoryViewModel::class.java]
        job = inventory.viewModelScope.coroutineContext.job
        inventory.setContinuous(true)
        inventory.startListening()
        idle()
    }

    @After
    fun close() {
        viewModels.clear()
        await { job.isCompleted }
        database.close()
        setDatabaseSingleton(null)
        AuthState.clear()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out; rows ${rows()}" }
            idle()
            Thread.sleep(5)
        }
        idle()
    }

    private fun words(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    }

    private fun recognizer() = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    private fun partial(text: String) { recognizer().triggerOnPartialResults(words(text)); idle() }
    private fun result(text: String) { recognizer().triggerOnResults(words(text)); idle() }

    /** Read from the database: what the person would still have after a restart. */
    private fun rows(): List<String> = database.openHelper.readableDatabase
        .query("SELECT name, quantity, priceBani FROM inventory_items ORDER BY id DESC").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add("${cursor.getString(0)}|${cursor.getString(1)}|${cursor.getString(2)}")
                }
            }.sorted()
        }

    @Test
    fun aCorrectedPartial_leavesOneRightRow() {
        partial("lapte 2")
        partial("lapte 2 pâine")
        assertEquals("nothing is saved while the words can still change", emptyList<String>(), rows())
        assertEquals(listOf("lapte", "pâine"), inventory.uiState.value.drafts.map { it.nameText })

        partial("lapte 20 5 lei pâine 3")
        result("lapte 20 5 lei pâine 3 2 lei")
        await { rows().size == 2 }

        assertEquals(listOf("lapte|20|500", "pâine|3|200"), rows())
        assertEquals(emptyList<Any>(), inventory.uiState.value.drafts)
    }

    @Test
    fun anErrorMidPhrase_losesNoRow() {
        partial("lapte 2 5 lei pâine 3 2 lei")
        recognizer().triggerOnError(SpeechRecognizer.ERROR_NETWORK)
        await { rows().size == 2 }

        assertEquals(listOf("lapte|2|500", "pâine|3|200"), rows())
    }

    @Test
    fun leavingTheScreen_savesTheRowsHeard_evenIfItCloses() {
        partial("lapte 2 5 lei pâine 3 2 lei")
        inventory.stopListening()
        viewModels.clear()
        await { rows().size == 2 }

        assertEquals(listOf("lapte|2|500", "pâine|3|200"), rows())
    }

    @Test
    fun leavingTheScreen_afterAPhrase_doesNotSaveItAgain() {
        partial("lapte 2 5 lei")
        result("lapte 2 5 lei")
        await { rows().size == 1 }
        inventory.stopListening()
        idle()

        assertEquals(listOf("lapte|2|500"), rows())
    }
}
