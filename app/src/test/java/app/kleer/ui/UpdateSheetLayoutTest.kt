package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.kleer.update.ReleaseInfo
import app.kleer.update.UpdateState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Long release notes scroll on their own; Download and Later stay on the TV card (issue #12). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpdateSheetLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun actionsStayInViewBelowLongReleaseNotes() {
        val notes = (1..40).joinToString("\n") { "- Fixed thing number $it so that it works the way it should on every screen" }
        val info = ReleaseInfo("9.9.9", "https://example.test/kleer.apk", 60_000_000, "00", "## What's new\n$notes")
        compose.setContent {
            KleerTheme(true) {
                UpdateSheetContent(info, UpdateState(available = info, installedVersion = "0.1.6"), false, "", {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("Download update").assertIsDisplayed()
        compose.onNodeWithText("Later").assertIsDisplayed()
        compose.onNodeWithText("What's new").assertIsDisplayed()
    }
}
