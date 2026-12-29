package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.kleer.update.AppUpdater
import app.kleer.update.ReleaseInfo
import app.kleer.update.UpdateState
import org.junit.Rule
import org.junit.Test

/** Check focus inside the separate TV dialog window on Android. */
class UpdateSigningTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun aSigningMismatchExplainsDataLossAndFocusesCloseInsteadOfRetry() {
        val info = ReleaseInfo("9.9.9", "https://example.test/kleer.apk", 60_000_000, "00", "## What's new")
        val problem = requireNotNull(AppUpdater.releaseSigningProblem(setOf("0123456789abcdef")))
        lateinit var input: InputModeManager
        val open = mutableStateOf(false)
        compose.setContent {
            input = LocalInputModeManager.current
            if (open.value) KleerTheme(true) {
                UpdateSheetContent(info, UpdateState(available = info, signingProblem = problem), false, "", {}, {}, {}, {})
            }
        }
        compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        compose.waitUntil { input.inputMode == InputMode.Keyboard }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithText(problem).assertIsDisplayed()
        compose.onNodeWithText("Close").assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Download update").assertDoesNotExist()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Install update").assertDoesNotExist()
        compose.onNodeWithText("Your addons, library and progress stay as they are.").assertDoesNotExist()
    }
}
