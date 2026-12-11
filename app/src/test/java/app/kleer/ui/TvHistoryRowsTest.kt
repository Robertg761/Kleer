package app.kleer.ui

import android.view.KeyEvent.*
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.FeatureModule
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.HistoryCache
import app.kleer.features.HistoryPicks
import app.kleer.features.HistoryRow
import app.kleer.features.HistoryRowsStore
import app.kleer.features.HistoryRowsTransform
import app.kleer.features.HomeRowsArrangement
import app.kleer.features.HomeRowsTransform
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.flowOf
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

/** Home with a profile's cached history rows (the stand-in core's own rows around them). */
internal object HistoryRowsFixtures {
    val dir: File = Files.createTempDirectory("history-rows").toFile()
    fun install() {
        val store = HistoryRowsStore(dir)
        val films = (1..12).map { HistoryPicks.title("top-movie-${it + 1}", "movie", "Pick ${it}", null) }
        store.write("p1", HistoryCache(System.currentTimeMillis(), "fresh", listOf(
            HistoryRow(HistoryPicks.Keys[0], HistoryPicks.heading("Dune: Part Two"), "", films))))
        HistoryRowsStore.installed.value = store
        // No source: nothing is fetched; the cache is what shows.
        val module = object : FeatureModule {
            override val homeRows: List<HomeRowsTransform> = listOf(
                HistoryRowsTransform(source = { null }, profiles = { flowOf("p1") }), HomeRowsArrangement)
        }
        FeatureRegistry.installForTests(listOf(module)); FeatureStarter.resetForTests()
        AppSettingsRuntime.install(AppSettings.inMemory())
    }
    fun remove() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); AppSettingsRuntime.install(null)
        HistoryRowsStore.installed.value = null
    }
}

/** A history row on the TV's Home: drawn from the cache below the first row, focus untouched, reachable by remote. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvHistoryRowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)

    @Before fun install() = HistoryRowsFixtures.install()
    @After fun tearDown() { tv.close(); HistoryRowsFixtures.remove() }

    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun theHistoryRowShowsBelowTheFirstRowAndFocusStaysOnTheBillboard() {
        tv.start()
        // The browse model merges changes over a short window on the looper's clock before Home shows the new row.
        repeat(30) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); tv.settle(50) }
        // The billboard still has focus (start() waited on it), and still shows the first addon row's titles.
        assertTrue(tv.focused(), tv.focused().startsWith("More info about Film"))
        // Down: Continue watching, then the first addon row, then the history row.
        val path = mutableListOf<String>()
        while (!tv.focused().contains("Pick") && path.size < 6) { tv.press(KEYCODE_DPAD_DOWN, 700); path += tv.focused() }
        assertTrue(path.toString(), tv.focused().contains("Pick 1"))
        assertEquals(path.toString(), 3, path.size)
        assertTrue(path.toString(), path[1].contains("Film"))
        assertTrue(showing("Because you watched Dune"))
        shot("11-history-rows-tv-home")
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
