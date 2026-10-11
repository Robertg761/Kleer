package app.kleer.addons

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.ui.KleerTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Run on the constrained landscape device too: the dismissal must stay outside scrolling content. */
class ConfigurationQrLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun closeRemainsVisibleAndUsable() {
        var dismissed = false
        val bitmap = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
        compose.setContent { KleerTheme(false) { ConfigurationQrDialog(bitmap, false) { dismissed = true } } }
        compose.onNodeWithText("Close QR").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(dismissed) }
    }
}
