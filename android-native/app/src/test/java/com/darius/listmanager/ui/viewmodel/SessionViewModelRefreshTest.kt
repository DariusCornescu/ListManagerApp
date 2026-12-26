package com.darius.listmanager.ui.viewmodel

import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.PendingOperationEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.repository.SessionWriteCoordinator
import com.darius.listmanager.data.workspace.WorkspaceSessionResolver.ResolveResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What the list does while a refresh waits for the server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SessionViewModelRefreshTest {
    private lateinit var database: AppDatabase
    private lateinit var viewModel: SessionViewModel

    private var serverCalls = 0
    private var asked = false
    private val secondAnswer = CompletableDeferred<Unit>()
    private val state get() = viewModel.uiState.value

    @Before
    fun openListWithOneProduct() {
        // The singleton outlives a Robolectric test, its SQLite connection does not.
        forgetDatabase()
        val app = RuntimeEnvironment.getApplication()
        database = AppDatabase.getInstance(app)
        viewModel = SessionViewModel(app) {
            serverCalls++
            if (serverCalls > 1) secondAnswer.await()
            ResolveResult.Offline
        }
        waitUntil("the empty list") { !state.isLoading }
        inDatabase {
            val session = database.sessionDao().getActiveSession(0, null)!!
            database.distributorDao().upsert(DistributorEntity(1, "Distribuitor"))
            database.productDao().insert(ProductEntity(7, "Lapte", 1))
            database.sessionItemDao().insert(SessionItemEntity(sessionId = session.id, productId = 7, quantity = 2))
            // Edits wait behind this one, so no test sends a request.
            database.pendingOperationDao().insert(
                PendingOperationEntity(
                    operationType = "COMPLETE_SESSION", resourceType = "SESSION", resourceId = 1,
                    operationData = "{}", status = "WAITING", userId = 0,
                )
            )
        }
        waitUntil("the product") { state.items.size == 1 }
    }

    @After
    fun close() {
        secondAnswer.complete(Unit)
        // The write lock is process-wide: a test must not end while its ViewModel holds it.
        waitUntil("the write lock") { !SessionWriteCoordinator.mutex.isLocked }
        viewModel.viewModelScope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        database.close()
        forgetDatabase()
    }

    @Test
    fun anOpenListStaysVisibleAndEditableWhileTheServerAnswers() {
        viewModel.refresh()
        waitUntil("the refresh") { serverCalls == 2 }

        assertEquals(listOf(7L), state.items.map { it.productId })
        assertFalse(state.isLoading)

        viewModel.changeQuantity(state.items.single(), by = 3)
        waitUntil("the new quantity") { state.items.single().quantity == 5 }
    }

    @Test
    fun quickTapsBeforeLeavingTheScreen_areAllSaved() {
        val shown = state.items.single()
        // Stands for an earlier edit that is still being sent.
        assertTrue(SessionWriteCoordinator.mutex.tryLock())

        viewModel.changeQuantity(shown, by = 1)
        viewModel.changeQuantity(shown, by = 1)
        shadowOf(Looper.getMainLooper()).idle()
        viewModel.viewModelScope.cancel()
        SessionWriteCoordinator.mutex.unlock()

        waitUntil("both taps") {
            var saved = 0
            inDatabase { saved = database.sessionItemDao().getItem(shown.sessionId, 7)!!.quantity }
            saved == 4
        }
    }

    @Test
    fun aListEmptiedBeforeItsPdfs_isNotClosed() {
        val sessionId = state.items.single().sessionId
        inDatabase { database.sessionItemDao().deleteAllInSession(sessionId) }

        viewModel.generatePdfs()
        waitUntil("the message") { state.message != null }

        assertEquals(null, state.generatedPdfs)
        inDatabase { assertTrue(database.sessionDao().getById(sessionId)!!.isActive) }
    }

    /** The screen opened again, with a server that answers only when [answer] is done. */
    private fun reopen(answer: suspend () -> ResolveResult) {
        viewModel.viewModelScope.cancel()
        viewModel = SessionViewModel(RuntimeEnvironment.getApplication()) { asked = true; answer() }
        waitUntil("the request") { asked }
    }

    @Test
    fun theSavedListShowsBeforeTheServerAnswers_thenItsAnswerReplacesIt() {
        val teammates = CompletableDeferred<Unit>()
        reopen {
            teammates.await()
            database.sessionDao().activateServerSession(77, "Lista nouă", 0, null)
            database.sessionItemDao().insert(SessionItemEntity(900, 77, 7, 9))
            ResolveResult.Resolved(77)
        }
        waitUntil("the saved list") { state.items.map { it.quantity } == listOf(2) }
        assertFalse(state.isLoading)

        viewModel.changeQuantity(state.items.single(), by = 1)
        waitUntil("the edit") { state.items.single().quantity == 3 }

        teammates.complete(Unit)
        waitUntil("the server's list") { state.items.map { it.sessionId to it.quantity } == listOf(77L to 9) }
    }

    @Test
    fun theSavedListShowsWhileAnEditIsBeingSent() {
        // Stands for the replay, which holds the lock for as long as a request takes.
        assertTrue(SessionWriteCoordinator.mutex.tryLock())
        try {
            reopen { ResolveResult.Offline }
            waitUntil("the saved list") { state.items.map { it.quantity } == listOf(2) }
        } finally {
            SessionWriteCoordinator.mutex.unlock()
        }
    }

    @Test
    fun anEmptySavedListKeepsLoadingUntilTheServerAnswers() {
        val sessionId = state.items.single().sessionId
        inDatabase { database.sessionItemDao().deleteAllInSession(sessionId) }
        val answer = CompletableDeferred<Unit>()
        reopen { answer.await(); ResolveResult.Offline }
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue(state.isLoading)

        // Nothing came from the server, so the list really is empty.
        answer.complete(Unit)
        waitUntil("the empty list") { !state.isLoading }
        assertTrue(state.items.isEmpty())
    }

    @Test
    fun aCompletedListIsNotShownWhileTheNextOneLoads() {
        val sessionId = state.items.single().sessionId
        inDatabase { database.sessionDao().completeSession(sessionId) }

        viewModel.refresh()
        waitUntil("the refresh") { serverCalls == 2 }

        assertTrue(state.items.isEmpty())
        assertTrue(state.isLoading)
    }

    private fun inDatabase(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) { block() }

    private fun forgetDatabase() {
        AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(10)
        }
    }
}
