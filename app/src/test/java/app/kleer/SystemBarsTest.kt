package app.kleer

import android.graphics.Color
import android.view.View
import androidx.activity.ComponentActivity
import org.robolectric.RobolectricTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/** Android 9 to 14 do not draw apps behind the bars unless asked; the layouts assume they do, as on Android 15. Android 9 and 10 take the
 * request as window flags, which is what can be read back here; 11 to 14 take it through the framework call. */
@RunWith(RobolectricTestRunner::class)
class SystemBarsTest {
    @Test @Config(sdk = [28, 29])
    fun theAppDrawsBehindTransparentBarsWithLightIcons() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        activity.drawBehindSystemBars()
        val window = activity.window
        @Suppress("DEPRECATION") val flags = window.decorView.systemUiVisibility
        assertTrue("content is laid out under the status bar", flags and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN != 0)
        assertTrue("content is laid out under the navigation bar", flags and View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION != 0)
        @Suppress("DEPRECATION") assertEquals(Color.TRANSPARENT, window.statusBarColor)
        @Suppress("DEPRECATION") assertEquals(0, flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
    }
}
