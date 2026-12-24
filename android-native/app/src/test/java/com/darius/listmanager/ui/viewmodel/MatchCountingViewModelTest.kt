package com.darius.listmanager.ui.viewmodel

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.darius.listmanager.data.learning.MatchLearningStore
import com.darius.listmanager.data.learning.PendingAlias
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.util.PreparedCatalogCache
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * What Home and Review count. The app has no session yet, so the adds go into an offline
 * one and nothing is sent anywhere.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MatchCountingViewModelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var database: AppDatabase
    private val viewModels = ViewModelStore()
    private val jobs = mutableListOf<Job>()

    /** ViewModels reach the database through its singleton, so the test one goes in there. */
    private fun setDatabaseSingleton(value: AppDatabase?) {
        AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, value)
    }

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        setDatabaseSingleton(database)
        PreparedCatalogCache.clear()
        AuthState.setLoggedIn(true, "tester", USER)
        runBlocking {
            database.distributorDao().insert(DistributorEntity(1, "Supplier"))
            listOf("Lapte Zuzu 1L", "Surub lemn set A", "Surub lemn set B", "Surub lemn set C", "Surub lemn set D")
                .forEachIndexed { index, name ->
                    database.productDao().insert(ProductEntity(index + 1L, name, 1))
                }
        }
    }

    @After
    fun close() {
        viewModels.clear()
        await { jobs.all { it.isCompleted } }
        database.close()
        setDatabaseSingleton(null)
        AuthState.clear()
    }

    private fun <T : ViewModel> create(type: Class<T>): T =
        ViewModelProvider(viewModels, ViewModelProvider.AndroidViewModelFactory(app))[type]
            .also { jobs += it.viewModelScope.coroutineContext.job }

    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out; counted ${counts()}" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun counts(): Map<String, Int> = MatchLearningStore.create(app).read(USER).counts

    private fun HomeViewModel.say(phrase: String) {
        processSpokenText(phrase)
        await { !uiState.value.isProcessing }
    }

    @Test
    fun anAutomaticAddAndItsUndoAreCounted() {
        val home = create(HomeViewModel::class.java)
        home.say("lapte zuzu 1l")
        assertEquals(mapOf("auto_add" to 1), counts())

        home.undoLastAdded()
        await { counts()["auto_add_undo"] == 1 }
        home.undoLastAdded()
        assertEquals(mapOf("auto_add" to 1, "auto_add_undo" to 1), counts())
    }

    @Test
    fun anUnrecognisedPhraseIsCountedAsUnknown() {
        create(HomeViewModel::class.java).say("xqjw kkzz")

        assertEquals(mapOf("unknown_count" to 1), counts())
    }

    @Test
    fun aQuestionOnHomeCountsShownOnceThenThePositionPicked() {
        val home = create(HomeViewModel::class.java)
        home.say("surub lemn set")
        val prompt = home.uiState.value.suggestionPrompt!!
        assertTrue("needs four candidates", prompt.candidates.size == 4)
        assertEquals(mapOf("review_shown" to 1), counts())

        home.pickSuggestion(prompt.candidates[1])
        await { home.uiState.value.lastAdded != null }
        assertEquals(mapOf("review_shown" to 1, "review_selected_second" to 1), counts())
        assertEquals(
            listOf(PendingAlias(prompt.candidates[1].product.id, "surub lemn set")),
            aliases(),
        )

        // Picked by the person, so undoing it says nothing about the automatic adds.
        home.undoLastAdded()
        await { runBlocking { database.sessionItemDao().getReferencedProductIds().isEmpty() } }
        assertEquals(mapOf("review_shown" to 1, "review_selected_second" to 1), counts())
    }

    @Test
    fun closingTheQuestionIsNotADismissal() {
        val home = create(HomeViewModel::class.java)
        home.say("surub lemn set")
        home.dismissSuggestion()

        assertEquals(mapOf("review_shown" to 1), counts())
    }

    @Test
    fun reviewCountsEachPickDismissalAndMoveOnce() {
        runBlocking {
            repeat(4) { database.needsReviewDao().insert(reviewRow()) }
        }
        val review = create(NeedsReviewViewModel::class.java)
        await { review.uiState.value.items.size == 4 }
        assertEquals("opening Review shows nothing new", emptyMap<String, Int>(), counts())

        val items = review.uiState.value.items
        val fourth = items[0].candidates[3].product
        review.addCandidate(items[0].id, items[0].spokenText, fourth.id, fourth.name)
        review.addCandidate(items[0].id, items[0].spokenText, fourth.id, fourth.name)
        val first = items[1].candidates[0].product
        review.addCandidate(items[1].id, items[1].spokenText, first.id, first.name)
        review.sendToUnknown(items[2].id, items[2].spokenText)
        review.dismiss(items[3].id)
        await { review.uiState.value.items.isEmpty() && counts().values.sum() == 4 }

        assertEquals(
            mapOf(
                "review_selected_other" to 1,
                "review_selected_first" to 1,
                "unknown_count" to 1,
                "review_dismissed" to 1,
            ),
            counts(),
        )
        // One suggestion per picked phrase; moving and dismissing suggest nothing.
        assertEquals(
            listOf(PendingAlias(fourth.id, "surub lemn set"), PendingAlias(first.id, "surub lemn set")),
            aliases(),
        )
    }

    @Test
    fun rowsAlreadyRankedKeepTheirSuggestionsWhenTheListChanges() {
        runBlocking { repeat(2) { database.needsReviewDao().insert(reviewRow()) } }
        val review = create(NeedsReviewViewModel::class.java)
        await { review.uiState.value.items.size == 2 }
        val kept = review.uiState.value.items.last()

        review.dismiss(review.uiState.value.items.first().id)
        await { review.uiState.value.items.size == 1 }

        assertSame(kept.candidates, review.uiState.value.items.single().candidates)
    }

    private fun aliases() = MatchLearningStore.create(app).read(USER).aliases

    private fun reviewRow() = com.darius.listmanager.data.local.entity.NeedsReviewEntity(
        spokenText = "surub lemn set",
        sessionId = -1,
        createdAt = System.currentTimeMillis(),
    )

    private companion object {
        const val USER = 4242L
    }
}
