@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.CoreErrorCategory
import app.kleer.playback.PlaybackState
import app.kleer.player.PlaybackSettingsState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PlaybackSettingsWarningTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun settingsAndHistoryWarningsCoexistRetryIndependentlyAndClearIndependently() {
        var settings by mutableStateOf(PlaybackSettingsState(ready = true,
            readFailure = IllegalStateException("private-read-detail"),
            saveFailure = IllegalStateException("private-save-detail")))
        var playback by mutableStateOf(PlaybackState(progressFailure = CoreErrorCategory.STORAGE, canRetryProgress = true))
        var reads = 0
        var saves = 0
        var progress = 0
        compose.setContent {
            KleerTheme(false) {
                PersistenceWarnings(emptyList(), playback, {}, {}, { progress++ },
                    playbackSettings = settings, retrySettingsRead = { reads++ }, retrySettingsSave = { saves++ })
            }
        }
        // Several failures share one banner; Details lists each with its own retry.
        compose.onNodeWithText("3 problems saving your changes.").assertExists()
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText("Playback settings could not be loaded.").assertExists()
        compose.onNodeWithText("Playback settings could not be saved.").assertExists()
        compose.onNodeWithText("Playback history could not be saved.").assertExists()
        compose.onNodeWithText("Retry loading settings").performScrollTo().performClick()
        compose.onNodeWithText("Retry saving settings").performScrollTo().performClick()
        compose.onNodeWithText("Retry saving progress").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, reads); assertEquals(1, saves); assertEquals(1, progress) }
        compose.onNodeWithText("private-read-detail", substring = true).assertDoesNotExist()
        compose.onNodeWithText("private-save-detail", substring = true).assertDoesNotExist()
        compose.runOnIdle { playback = PlaybackState() }
        compose.onNodeWithText("Playback history could not be saved.").assertDoesNotExist()
        compose.onNodeWithText("Playback settings could not be loaded.").assertExists()
        compose.onNodeWithText("Playback settings could not be saved.").assertExists()
        compose.runOnIdle { settings = settings.copy(saveFailure = null) }
        compose.onNodeWithText("Playback settings could not be saved.").assertDoesNotExist()
        compose.onNodeWithText("Playback settings could not be loaded.").assertExists()
        compose.runOnIdle { settings = settings.copy(readFailure = null) }
        compose.onNodeWithText("Playback settings could not be loaded.").assertDoesNotExist()
    }
}
