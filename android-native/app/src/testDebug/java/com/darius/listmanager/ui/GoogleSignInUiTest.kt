package com.darius.listmanager.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.darius.listmanager.data.workspace.Workspace
import com.darius.listmanager.network.GoogleLinkDTO
import com.darius.listmanager.ui.components.AppTopBar
import com.darius.listmanager.ui.screens.AccountContent
import com.darius.listmanager.ui.screens.GoogleAccountSection
import com.darius.listmanager.ui.screens.GooglePasswordContent
import com.darius.listmanager.ui.screens.LoginContent
import com.darius.listmanager.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GoogleSignInUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Before fun turnAnimationsOff() {
        Settings.Global.putFloat(rule.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
    }

    private fun shoot(name: String) {
        rule.waitForIdle()
        runCatching {
            val view = rule.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val dir = File("build/ui-snapshots").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }.onFailure { println("Snapshot skipped: ${it.message}") }
    }

    private fun show(content: @Composable () -> Unit) = rule.setContent {
        AppTheme(darkTheme = false) {
            Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                content()
            }
        }
    }

    private var googleTaps = 0

    @Composable
    private fun Login(onGoogle: (() -> Unit)?, enabled: Boolean = true) = LoginContent(
        isLoading = false,
        error = null,
        registrationSuccess = false,
        onLogin = { _, _ -> },
        onRegister = { _, _, _ -> },
        onClearError = {},
        onContinueOffline = {},
        onGoogle = onGoogle,
        googleEnabled = enabled,
    )

    @Test
    fun `the login screen offers Google, also while creating an account`() {
        show { Login({ googleTaps++ }) }
        shoot("google-login")

        rule.onNodeWithText("Continuă cu Google").performScrollTo().performClick()
        rule.onNodeWithText("Nu ai cont? Creează unul").performScrollTo().performClick()
        rule.onNodeWithText("Continuă cu Google").performScrollTo().performClick()

        assertEquals(2, googleTaps)
    }

    @Test
    fun `without a client ID the login screen is as it was`() {
        show { Login(onGoogle = null) }
        shoot("google-login-before")

        rule.onNodeWithText("Continuă cu Google").assertDoesNotExist()
    }

    @Test
    fun `the button waits while a choice is in progress`() {
        show { Login({ googleTaps++ }, enabled = false) }

        rule.onNodeWithText("Continuă cu Google").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `the password is sent only once something is typed`() {
        var sent: String? = null
        show {
            GooglePasswordContent(
                title = "Conectează contul existent",
                message = "Există deja un cont cu acest email. Scrie parola lui o singură dată ca să-l legi de Google.",
                busy = false,
                error = "Parolă incorectă.",
                onConfirm = { sent = it },
                onDismiss = {},
            )
        }
        rule.onNodeWithText("Parolă incorectă.").assertExists()
        rule.onNodeWithText("Conectează").assertIsNotEnabled()

        rule.onNode(hasSetTextAction()).performTextInput("parola-mea")
        shoot("google-password")
        rule.onNodeWithText("Conectează").assertIsEnabled().performClick()

        assertEquals("parola-mea", sent)
    }

    @Test
    fun `while the password is checked the sheet cannot be cancelled`() {
        show {
            GooglePasswordContent(
                title = "Confirmă cu parola", message = "m", busy = true, error = null,
                onConfirm = {}, onDismiss = {},
            )
        }

        rule.onNodeWithText("Anulează").assertIsNotEnabled()
    }

    private val notConnected = GoogleLinkDTO(available = true, linked = false, email = null, has_password = true)
    private val connected = notConnected.copy(linked = true, email = "ion@example.com")

    private var connects = 0
    private var disconnects = 0

    @Composable
    private fun Account(link: GoogleLinkDTO?) = Column {
        AppTopBar("Contul meu", onBack = {})
        AccountContent(
            username = "ion",
            role = "USER",
            email = "ion@example.com",
            fullName = "Ion Popescu",
            company = null,
            address = null,
            currentWorkspace = Workspace.Personal,
            teams = emptyList(),
            onPickWorkspace = {},
            onManageTeams = {},
            modifier = Modifier.padding(0.dp),
            googleSection = {
                if (link != null) GoogleAccountSection(link, false, { connects++ }, { disconnects++ })
            },
        )
    }

    @Test
    fun `the account screen without the section is as it was`() {
        show { Account(null) }
        shoot("google-account-before")

        rule.onNodeWithText("Cont Google").assertDoesNotExist()
    }

    @Test
    fun `an account not yet connected offers to connect`() {
        show { Account(notConnected) }

        rule.onNodeWithText("Conectează Google").performScrollTo()
        shoot("google-account-connect")
        rule.onNodeWithText("Conectează Google").performClick()

        assertEquals(1, connects)
    }

    @Test
    fun `a connected account shows the Google address and can disconnect`() {
        show { Account(connected) }

        rule.onNodeWithText("Deconectează Google").performScrollTo()
        shoot("google-account-connected")
        rule.onNodeWithText("Deconectează Google").performClick()

        assertEquals(1, disconnects)
    }

    @Test
    fun `without a password Google cannot be disconnected`() {
        show { Account(connected.copy(has_password = false)) }

        rule.onNodeWithText("Deconectează Google").assertDoesNotExist()
        rule.onNodeWithText("setează întâi o parolă", substring = true).assertExists()
    }
}
