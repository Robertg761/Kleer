package app.kleer

import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.util.TypedValue
import app.kleer.ui.CinemaColors
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A cold start shows the window, then the startup screen: both must be the same dark, or the screen flashes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupColourTest {
    @Test fun windowBackgroundIsTheStartupScreensInk() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.setTheme(R.style.Theme_Kleer)
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.windowBackground, value, true)
        assertEquals(CinemaColors.Ink.toArgb(), value.data)
    }
}
