package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * On a television a control that turns itself off while it holds focus ("Sync now" while it syncs, "Refresh sources"
 * while they load) keeps the remote. Compose takes focus away from a disabled control, and it then fell to the first
 * thing on the screen, usually "Back": a second OK left the page. Found all over the app by the review of 2026-12-07.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class BusyFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aButtonThatGoesBusyUnderFocusKeepsItAndIgnoresPresses() {
        var busy by mutableStateOf(false)
        var presses by mutableIntStateOf(0)
        val focus = FocusRequester()
        compose.setContent {
            CompositionLocalProvider(LocalTelevision provides true) {
                Column {
                    CinemaButton("Back", {})
                    CinemaButton(if (busy) "Syncing…" else "Sync now", { presses++ }, Modifier.focusRequester(focus), enabled = !busy)
                    CinemaButton("Other", {}, enabled = !busy)
                }
            }
        }
        compose.runOnIdle { focus.requestFocus() }
        compose.onNodeWithText("Sync now").assertIsFocused()
        busy = true
        compose.waitForIdle()
        compose.onNodeWithText("Syncing…").assertIsFocused().assertIsNotEnabled()
        // Still pressable as far as the framework goes, so the press has to be swallowed.
        compose.onNodeWithText("Syncing…").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(0, presses)
        // A control that was not focused when it went off stays out of the remote's way.
        assertNotNull(compose.onNodeWithText("Other").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled))
        busy = false
        compose.waitForIdle()
        compose.onNodeWithText("Sync now").assertIsFocused()
        compose.onNodeWithText("Sync now").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(1, presses)
    }

    @Test fun aFieldThatGoesBusyUnderFocusKeepsIt() {
        var busy by mutableStateOf(false)
        val focus = FocusRequester()
        compose.setContent {
            CompositionLocalProvider(LocalTelevision provides true) {
                Column {
                    CinemaButton("Back", {})
                    TvSafeTextField("you@example.com", {}, "Email", focusRequester = focus, enabled = !busy)
                }
            }
        }
        compose.runOnIdle { focus.requestFocus() }
        busy = true
        compose.waitForIdle()
        compose.onNodeWithText("Back").assertIsNotFocused()
        busy = false
        compose.waitForIdle()
        compose.onNodeWithText("Back").assertIsNotFocused()
    }
}
