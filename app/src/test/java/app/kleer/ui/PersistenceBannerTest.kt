package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.kleer.core.CoreError
import app.kleer.core.CoreErrorCategory
import app.kleer.core.CoreOperation
import app.kleer.playback.PlaybackState
import app.kleer.player.PlaybackSettingsState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Save warnings are one banner that can be dismissed for the session (issue #14). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PersistenceBannerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val storageFailure = CoreError(CoreOperation.STORAGE, "cache", CoreErrorCategory.STORAGE)

    @Test fun aWarningWithNothingToRetryCanBeDismissedAndStaysDismissed() {
        var playback by mutableStateOf(PlaybackState(progressFailure = CoreErrorCategory.STORAGE, canRetryProgress = false))
        compose.setContent { KleerTheme(false) { PersistenceWarnings(emptyList(), playback, {}, {}, {}) } }
        compose.onNodeWithText("Playback history could not be saved.").assertExists()
        compose.onNodeWithContentDescription("Dismiss warning").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Playback history could not be saved.").assertDoesNotExist()
        // The same failure reported again this session stays dismissed.
        playback = PlaybackState(progressFailure = CoreErrorCategory.STORAGE, canRetryProgress = false)
        compose.waitForIdle()
        compose.onNodeWithText("Playback history could not be saved.").assertDoesNotExist()
    }

    @Test fun aNewKindOfFailureShowsEvenAfterADismissal() {
        var errors by mutableStateOf(emptyList<CoreError>())
        val playback = PlaybackState(progressFailure = CoreErrorCategory.STORAGE, canRetryProgress = false)
        compose.setContent { KleerTheme(false) { PersistenceWarnings(errors, playback, {}, {}, {}) } }
        compose.onNodeWithContentDescription("Dismiss warning").performClick()
        compose.waitForIdle()
        errors = listOf(storageFailure)
        compose.waitForIdle()
        compose.onNodeWithText("Private storage is unavailable. Changes may not survive a restart.").assertExists()
    }

    @Test fun severalWarningsCollapseIntoOneBannerWhoseDetailsKeepEachRetry() {
        val settings = PlaybackSettingsState(ready = true, readFailure = IllegalStateException("read"),
            saveFailure = IllegalStateException("save"))
        val playback = PlaybackState(progressFailure = CoreErrorCategory.STORAGE, canRetryProgress = true)
        var reads = 0; var saves = 0; var progress = 0
        compose.setContent {
            KleerTheme(false) {
                PersistenceWarnings(listOf(storageFailure), playback, {}, {}, { progress++ }, playbackSettings = settings,
                    retrySettingsRead = { reads++ }, retrySettingsSave = { saves++ })
            }
        }
        compose.onNodeWithText("4 problems saving your changes.").assertExists()
        compose.onNodeWithText("Playback settings could not be loaded.").assertDoesNotExist()
        compose.onNodeWithText("Retry all").performClick()
        assertEquals(Triple(1, 1, 1), Triple(reads, saves, progress))
        compose.onNodeWithText("Details").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Playback settings could not be loaded.").assertExists()
        compose.onNodeWithText("Private storage is unavailable. Changes may not survive a restart.").assertExists()
        compose.onNodeWithText("Retry saving settings").performClick()
        assertEquals(2, saves)
        compose.onNodeWithContentDescription("Dismiss warning").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("4 problems saving your changes.").assertDoesNotExist()
        compose.onNodeWithText("Playback settings could not be loaded.").assertDoesNotExist()
    }
}
