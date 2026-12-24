package com.darius.listmanager.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.darius.listmanager.ui.screens.LoginContent
import com.darius.listmanager.ui.theme.AppTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The theme, with its variable font, and a form screen compose on the oldest supported Android. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MinSdkUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun loginScreenRenders() {
        rule.setContent {
            AppTheme(darkTheme = false) {
                LoginContent(
                    isLoading = false,
                    error = null,
                    registrationSuccess = false,
                    onLogin = { _, _ -> },
                    onRegister = { _, _, _ -> },
                    onClearError = {},
                    onContinueOffline = {},
                )
            }
        }

        rule.onNodeWithText("Intră în cont").assertExists()
    }
}
