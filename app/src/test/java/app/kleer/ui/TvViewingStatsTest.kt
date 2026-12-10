package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.GenreCache
import app.kleer.features.ViewingLog
import app.kleer.features.ViewingLogEntry
import app.kleer.features.ViewingStatsSources
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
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

/** Viewing stats with a remote: opened from Settings, read with Down, a poster opens its title, Back goes back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvViewingStatsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val dir: File = Files.createTempDirectory("stats").toFile()

    @Before fun install() {
        app.kleer.features.FeatureStarter.resetForTests()
        ViewingStatsSources.today = { LocalDate.of(2026, 12, 10) }
        val log = ViewingLog(dir)
        log.since(LocalDate.of(2026, 11, 1).toEpochDay().toInt())
        log.add("guest", LocalDate.of(2026, 12, 6).toEpochDay().toInt(), "series", "top-series-0", 3 * 3_600_000L)
        log.add("guest", LocalDate.of(2026, 11, 20).toEpochDay().toInt(), "movie", "top-movie-0", 2 * 3_600_000L)
        ViewingLog.installForTests(log)
        // Genres already remembered from an earlier visit.
        val genres = File(dir, "genres.tsv").apply { writeText("top-series-0\tDrama\tCrime\ntop-series-1\tComedy\ntop-movie-0\tDrama\tSci-Fi") }
        GenreCache.installForTests(GenreCache(genres, { _, _ -> GenreCache.GenreAnswer.Failed }))
    }
    @After fun tearDown() {
        tv.close(); ViewingLog.installForTests(null); GenreCache.installForTests(null)
        ViewingStatsSources.today = { LocalDate.now() }; app.kleer.features.FeatureStarter.resetForTests(); dir.deleteRecursively()
    }

    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun openStats() {
        tv.start(TvShellDriver.standInCore(history = true))
        tv.press(KEYCODE_DPAD_LEFT, 800); tv.awaitFocus("Home", 200)
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Settings", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        var presses = 0
        while (!tv.focused().startsWith("Viewing stats") && presses++ < 30) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertTrue(tv.focused(), tv.focused().startsWith("Viewing stats"))
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
    }

    @Test fun thePageReadsWithTheRemoteAPosterOpensItsTitleAndBackReturns() {
        openStats()
        assertTrue(tv.focused() + " :: " + dump(), showing("TIME WATCHED"))
        // All time from the synced history: 30 + 3 + 12 + 2 hours.
        assertTrue(showing("47 h"))
        // This month from the log (3 h on 6 Dec), exact; this year adds an estimate from before the log began.
        assertTrue(showing("3 h"))
        assertTrue(showing("About"))
        assertTrue(showing("earlier viewing is estimated"))
        shot("tv-viewing-stats")
        // Down reads on to the posters; no stop traps focus.
        var presses = 0
        var genres = false
        while (!tv.focused().startsWith("Show 1") && presses++ < 10) { tv.press(KEYCODE_DPAD_DOWN, 600); genres = genres || showing("Top genres") && showing("Drama") }
        assertTrue(genres)
        assertTrue(tv.focused(), tv.focused().startsWith("Show 1"))
        tv.press(KEYCODE_DPAD_RIGHT, 600)
        assertTrue(tv.focused(), tv.focused().startsWith("Show 2"))
        tv.press(KEYCODE_DPAD_LEFT, 600)
        // Further down: "Your year" and the note, then Up comes back.
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 600) }
        assertTrue(showing("Your 2026"))
        shot("tv-viewing-stats-year")
        presses = 0
        while (!tv.focused().startsWith("Show 1") && presses++ < 6) tv.press(KEYCODE_DPAD_UP, 600)
        assertTrue(tv.focused(), tv.focused().startsWith("Show 1"))
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        assertTrue(showing("The title's page"))
        tv.press(KEYCODE_BACK, 2_500)
        assertTrue(tv.focused(), tv.focused().startsWith("Show 1"))
        tv.press(KEYCODE_BACK, 2_500)
        assertFalse(showing("TIME WATCHED"))
        assertTrue(tv.focused(), tv.focused().startsWith("Viewing stats"))
    }

    private fun dump(): String = compose.onAllNodes(androidx.compose.ui.test.hasText("", substring = true)).fetchSemanticsNodes()
        .joinToString(" | ") { it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.joinToString() }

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
