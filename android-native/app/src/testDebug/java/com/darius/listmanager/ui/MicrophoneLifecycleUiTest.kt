package com.darius.listmanager.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Looper
import android.speech.RecognitionService
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.repository.SessionWriteCoordinator
import com.darius.listmanager.data.speech.SpeechState
import com.darius.listmanager.ui.screens.HomeScreen
import com.darius.listmanager.ui.screens.InventoryScreen
import com.darius.listmanager.ui.theme.AppTheme
import com.darius.listmanager.ui.viewmodel.HomeViewModel
import com.darius.listmanager.ui.viewmodel.InventoryViewModel
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer

/** The microphone stops when its screen is no longer visible, and stays off on return. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
class MicrophoneLifecycleUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private var createdViewModel: ViewModel? = null

    /**
     * Startup work holds the process-wide write lock, during the inventory refresh across
     * its network call, and resumes on the main looper. Left running when the looper is
     * reset, it keeps the lock and hangs later tests. Cancel it, then let it unwind.
     */
    @After fun finishViewModelWork() {
        val viewModel = createdViewModel ?: return
        rule.runOnUiThread { viewModel.viewModelScope.cancel() }
        rule.waitUntil(30_000) {
            shadowOf(Looper.getMainLooper()).idle()
            !SessionWriteCoordinator.mutex.isLocked
        }
        // Left open, its finalizer runs after Robolectric has freed the native connection
        // and crashes the test JVM.
        AppDatabase.getInstance(app).close()
        forgetDatabase()
    }

    /** The database singleton outlives a Robolectric test, its SQLite connection does not. */
    @Before fun forgetDatabase() {
        AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
    }

    @Before fun installRecognizer() {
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
    }

    private fun assertStopsWithTheScreen(start: () -> Unit, speechState: () -> SpeechState) {
        rule.runOnUiThread { start() }
        rule.waitForIdle()
        assertEquals(SpeechState.Listening, speechState())
        val recognizer = ShadowSpeechRecognizer.getLatestSpeechRecognizer()

        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        rule.waitForIdle()

        assertEquals(SpeechState.Idle, speechState())
        assertTrue(shadowOf(recognizer).isDestroyed)

        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        assertEquals(SpeechState.Idle, speechState())
    }

    @Test
    fun homeScreen_stopsListeningWhenStopped() {
        val viewModel = HomeViewModel(app).also { createdViewModel = it }
        rule.setContent {
            AppTheme {
                HomeScreen(
                    onOpenDrawer = {},
                    onNavigateToSession = {},
                    onNavigateToResolve = {},
                    onNavigateToSettings = {},
                    onNavigateToAccount = {},
                    viewModel = viewModel,
                )
            }
        }

        assertStopsWithTheScreen(viewModel::startListening) { viewModel.uiState.value.speechState }
    }

    @Test
    fun inventoryScreen_stopsListeningWhenStopped() {
        val viewModel = InventoryViewModel(app).also { createdViewModel = it }
        rule.setContent { AppTheme { InventoryScreen(onBack = {}, viewModel = viewModel) } }

        assertStopsWithTheScreen(viewModel::startListening) { viewModel.uiState.value.speechState }
    }
}
