package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.HomeFeatures
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** "Home rows" with a remote: hide a row, move one, Back, and Home shows them as chosen with focus somewhere sane. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvHomeRowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)

    @Before fun install() {
        FeatureRegistry.installForTests(listOf(HomeFeatures)); FeatureStarter.resetForTests()
        AppSettingsRuntime.install(AppSettings.inMemory())
    }
    @After fun tearDown() {
        tv.close(); FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); AppSettingsRuntime.install(null)
    }

    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun top(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().first().boundsInRoot.top
    private fun awaitStarts(prefix: String) = tv.awaitFocusWhere { it.startsWith(prefix) }

    private fun openThePage() {
        tv.start()
        tv.press(KEYCODE_DPAD_LEFT, 800); tv.awaitFocus("Home", 200)
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Settings", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        var presses = 0
        while (!tv.focused().startsWith("Home rows") && presses++ < 30) tv.press(KEYCODE_DPAD_DOWN, 400)
        awaitStarts("Home rows")
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        assertTrue(showing("OK shows or hides a row. The arrows beside it move it up or down."))
        awaitStarts("Popular Movies")
    }

    @Test fun hideARowMoveAnotherAndHomeFollows() {
        openThePage()
        // OK hides the focused row; focus stays on it.
        tv.press(KEYCODE_DPAD_CENTER, 800)
        assertTrue(awaitStarts("Popular Movies").contains("Hidden"))
        // Move past Customize to the Up arrow. Two presses take the row to the top, focus with it.
        tv.press(KEYCODE_DPAD_DOWN, 500); tv.press(KEYCODE_DPAD_DOWN, 500)
        awaitStarts("New Movies")
        tv.press(KEYCODE_DPAD_RIGHT, 500)
        assertEquals("Customize New Movies", tv.focused())
        tv.press(KEYCODE_DPAD_RIGHT, 500)
        tv.awaitFocus("Move New Movies up", 200)
        tv.press(KEYCODE_DPAD_CENTER, 800)
        tv.awaitFocus("Move New Movies up", 200)
        tv.press(KEYCODE_DPAD_CENTER, 800)
        tv.awaitFocus("Move New Movies up", 200)
        assertTrue(top("New Movies") < top("Popular Movies"))
        shot("12-home-rows-tv-page")

        // Back returns to Settings, on the row that opened the page.
        tv.press(KEYCODE_BACK, 1_500)
        awaitStarts("Home rows")
        // To Home through the rail.
        tv.press(KEYCODE_DPAD_LEFT, 800)
        var presses = 0
        while (tv.focused() != "Home" && presses++ < 8) tv.press(KEYCODE_DPAD_UP, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.settle(1_500)
        assertFalse(showing("Popular Movies"))
        assertTrue(showing("New Movies"))
        // Focus is somewhere on Home, never on nothing.
        val focus = tv.awaitFocusWhere { it != "(nothing)" }
        assertFalse(focus, focus.contains("Popular Movies"))
        // Down into the shelves: the first is the one moved to the top.
        shot("12-home-rows-tv-home")
    }

    @Test fun resetPutsHomesOwnOrderBack() {
        openThePage()
        tv.press(KEYCODE_DPAD_CENTER, 800)
        assertTrue(awaitStarts("Popular Movies").contains("Hidden"))
        var presses = 0
        while (tv.focused() != "Reset to the usual order" && presses++ < 20) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertEquals("Reset to the usual order", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 1_000)
        assertTrue(awaitStarts("Popular Movies").contains("Shown"))
        assertFalse(showing("Reset to the usual order"))
    }

    /** Sixteen more rows at the end of Home, so the page scrolls. */
    private object ManyRows : app.kleer.features.FeatureModule {
        val extra = (1..16).map { app.kleer.features.FeatureRows.row("extra-$it", "Extra row $it", "movie", emptyList(), loading = true) }
        override val homeRows = listOf<app.kleer.features.HomeRowsTransform>(object : app.kleer.features.HomeRowsTransform {
            override fun create(env: app.kleer.features.ContentFilterEnv) = object : app.kleer.features.LiveHomeRows {
                override val active = kotlinx.coroutines.flow.MutableStateFlow(true)
                override fun apply(rows: List<app.kleer.core.CatalogRow>) = rows + extra
            }
        })
    }

    @Test fun aRowMovedAtTheBottomOfTheScreenStaysInView() {
        FeatureRegistry.installForTests(listOf(HomeFeatures, ManyRows))
        openThePage()
        val screen = compose.onAllNodes(androidx.compose.ui.test.isRoot()).fetchSemanticsNodes().first().boundsInRoot
        fun focusedBounds() = compose.onAllNodes(androidx.compose.ui.test.isFocused()).fetchSemanticsNodes().first().boundsInRoot
        // Walk down until the list has scrolled: the focused row is then at the bottom of the screen.
        repeat(9) { tv.press(KEYCODE_DPAD_DOWN, 300) }
        val name = tv.focused().substringBefore(",").trim()
        assertTrue(name, focusedBounds().bottom > screen.bottom * 0.6f)
        tv.press(KEYCODE_DPAD_RIGHT, 300)
        assertEquals("Customize $name", tv.focused())
        tv.press(KEYCODE_DPAD_RIGHT, 300)
        assertEquals("Move $name up", tv.focused())
        tv.press(KEYCODE_DPAD_RIGHT, 500)
        val down = tv.focused()
        assertEquals("Move $name down", down)
        val height = focusedBounds().height
        assertTrue(height > 0)
        fun moveAndCheck(arrow: String) {
            tv.press(KEYCODE_DPAD_CENTER, 1_000)
            tv.awaitFocus(arrow, 300)
            val bounds = focusedBounds()
            assertTrue("$arrow off screen: $bounds in $screen", bounds.top >= screen.top && bounds.bottom <= screen.bottom)
            assertEquals("The moved arrow is fully visible", height, bounds.height, 1f)
        }
        repeat(3) { moveAndCheck(down) }
        // Move past the top of the visible list as well.
        tv.press(KEYCODE_DPAD_LEFT, 300)
        repeat(6) { moveAndCheck("Move $name up") }
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        tv.settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) tv.settle(50)
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
