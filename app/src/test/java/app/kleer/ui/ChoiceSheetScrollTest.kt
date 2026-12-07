package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A long choice sheet on a phone opens with the current choice in sight (GitHub issue #17). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChoiceSheetScrollTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theCurrentChoiceNearTheEndOfALongListIsOnScreen() {
        val options = (1..60).map { "Choice $it" to it }
        compose.setContent { KleerTheme(false) { ChoiceSheet("Pick one", options, 55, {}, {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("Choice 55").assertIsDisplayed()
    }
}
