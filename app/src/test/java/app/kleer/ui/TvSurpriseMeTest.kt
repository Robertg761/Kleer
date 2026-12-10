package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.SurpriseRandom
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.random.Random

/** The Library's "Surprise me" with a remote: OK opens a title page, Back returns to the button, and again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvSurpriseMeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)

    @Before fun install() { FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); SurpriseRandom.random = Random(3) }
    @After fun tearDown() { tv.close(); FeatureStarter.resetForTests(); SurpriseRandom.random = Random.Default }

    @Test fun okOpensATitlePageAndBackReturnsToTheButton() {
        tv.start(TvShellDriver.standInCore())
        tv.press(KEYCODE_DPAD_LEFT, 800)
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("All", 200)
        var presses = 0
        while (tv.focused() != "Surprise me" && presses++ < 10) tv.press(KEYCODE_DPAD_RIGHT, 400)
        assertEquals("Surprise me", tv.focused())
        // The row ends at the button.
        tv.press(KEYCODE_DPAD_RIGHT, 400)
        assertEquals("Surprise me", tv.focused())
        shot("library-surprise-button")
        repeat(2) {
            tv.press(KEYCODE_DPAD_CENTER, 2_000)
            tv.awaitFocusWhere { it.contains("The title's page") }
            assertTrue(compose.onAllNodesWithText("Your library").fetchSemanticsNodes().isEmpty())
            if (it == 0) shot("surprise-title-page")
            tv.press(KEYCODE_BACK, 2_500)
            tv.awaitFocus("Surprise me", 200)
        }
    }

    /** The chips row is one line in reading order: Right and Left walk it, Down goes to the grid, Up to the selected chip. */
    @Test fun theChipsRowReadsLeftToRightAndEachNewControlMovesAsTheChipsDo() {
        tv.start(TvShellDriver.standInCore())
        tv.press(KEYCODE_DPAD_LEFT, 800)
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("All", 200)
        val order = listOf("All", "Movies", "Series", "In progress", "Unwatched", "Sort", "Surprise me")
        fun at() = tv.focused().let { f -> if (f.startsWith("Sort")) "Sort" else f }
        for (next in order.drop(1)) { tv.press(KEYCODE_DPAD_RIGHT, 400); assertEquals(next, at()) }
        // The row ends at its last item.
        tv.press(KEYCODE_DPAD_RIGHT, 400); assertEquals("Surprise me", at())
        for (previous in order.dropLast(1).reversed()) { tv.press(KEYCODE_DPAD_LEFT, 400); assertEquals(previous, at()) }
        // Left from the first chip goes to the rail.
        tv.press(KEYCODE_DPAD_LEFT, 600); assertEquals("Library", tv.focused())
        tv.press(KEYCODE_DPAD_RIGHT, 800); assertEquals("All", at())
        for ((index, control) in listOf("Unwatched", "Sort", "Surprise me").withIndex()) {
            repeat(4 + index) { tv.press(KEYCODE_DPAD_RIGHT, 400) }
            assertEquals(control, at())
            // Down into the grid (its first card), Up back to the selected chip.
            tv.press(KEYCODE_DPAD_DOWN, 600)
            assertTrue("down from $control: ${tv.focused()}", at() !in order)
            tv.press(KEYCODE_DPAD_UP, 600)
            assertEquals("All", at())
        }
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
