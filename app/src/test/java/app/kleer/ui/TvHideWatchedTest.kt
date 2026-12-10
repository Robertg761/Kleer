package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.hideWatchedKey
import app.kleer.features.libraryUnwatchedKey
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import app.kleer.settings.GuestProfileId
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

/** "Hide watched titles" and the Library's "Unwatched" filter with a remote. Film 2 is finished. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvHideWatchedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val settings = AppSettings.inMemory()

    @Before fun install() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); AppSettingsRuntime.install(settings)
    }
    @After fun tearDown() { tv.close(); AppSettingsRuntime.install(null); FeatureStarter.resetForTests() }

    private fun core() = TvShellDriver.standInCore(library = listOf(TvShellDriver.finished("top-movie-1", "movie", "Film 2")))
    /** Starts the TV shell and lets the browse model's merge window (on the looper's clock) pass, so the filter has worked. */
    private fun begin() {
        tv.start(core())
        repeat(10) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); tv.settle(50) }
    }
    private fun press(key: Int, expected: String, wait: Long = 800) {
        tv.press(key, wait)
        tv.awaitFocus(expected, 200)
    }
    private fun showing(name: String) = compose.onAllNodes(hasText(name) or hasContentDescription(name)).fetchSemanticsNodes().isNotEmpty()
    /** The Library's count: "6 titles" with Film 2, "5 of 6" without it. */
    private fun counted(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Test fun offHomeIsAsBefore() {
        begin()
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "Film 1")
        press(KEYCODE_DPAD_RIGHT, "Film 2", 400)
    }

    @Test fun onAFinishedFilmIsLeftOutOfHomeRows() {
        settings.set(hideWatchedKey(GuestProfileId), true)
        begin()
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "Film 1")
        press(KEYCODE_DPAD_RIGHT, "Film 3", 400)
        assertFalse(showing("Film 2"))
        shot("home-hidden")
    }

    @Test fun theSwitchInSettingsByRemote() {
        begin()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Settings", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        var presses = 0
        while (!tv.focused().startsWith("Hide watched titles") && presses++ < 30) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertEquals("Hide watched titles, Off", tv.focused())
        shot("settings-off")
        press(KEYCODE_DPAD_CENTER, "Hide watched titles, Films you have watched, and series you are caught up on, are left out of Home and catalogs")
        assertTrue(settings.get(hideWatchedKey(GuestProfileId), false))
        shot("settings-on")
        press(KEYCODE_DPAD_CENTER, "Hide watched titles, Off")
        assertFalse(settings.get(hideWatchedKey(GuestProfileId), false))
    }

    @Test fun theLibrarysUnwatchedChipByRemote() {
        begin()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
        assertTrue(counted("6 titles"))
        repeat(4) { tv.press(KEYCODE_DPAD_RIGHT, 400) }
        assertEquals("Unwatched", tv.focused())
        press(KEYCODE_DPAD_CENTER, "Unwatched", 1_200)
        assertTrue(counted("5 of 6"))
        assertTrue(settings.get(libraryUnwatchedKey(GuestProfileId), false))
        shot("library-unwatched")
        // Down into the grid and Up back to the selected type chip, as before.
        tv.press(KEYCODE_DPAD_DOWN, 600)
        tv.press(KEYCODE_DPAD_UP, 600)
        // Back leaves the Library for its rail item, as from the other chips; the filter stays on when it comes back.
        tv.press(KEYCODE_BACK, 1_500)
        tv.awaitFocus("Library", 200)
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
        assertTrue(counted("5 of 6"))
        // Off again: the finished film is back.
        repeat(4) { tv.press(KEYCODE_DPAD_RIGHT, 400) }
        press(KEYCODE_DPAD_CENTER, "Unwatched", 1_200)
        assertTrue(counted("6 titles"))
    }

    @Test fun eachProfileHasItsOwnSwitch() {
        settings.set(hideWatchedKey("someone-else"), true)
        begin()
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "Film 1")
        press(KEYCODE_DPAD_RIGHT, "Film 2", 400)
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
