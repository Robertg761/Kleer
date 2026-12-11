package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.features.GenreCache
import app.kleer.features.ViewingLog
import app.kleer.features.ViewingStatsSources
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** Viewing stats on a phone: a scrolling page from Settings; a poster opens its title; Back returns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneViewingStatsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val dir: File = Files.createTempDirectory("stats").toFile()

    @Before fun install() {
        ViewingStatsSources.today = { LocalDate.of(2026, 12, 10) }
        ViewingLog.installForTests(ViewingLog(dir).also { it.since(LocalDate.of(2026, 12, 10).toEpochDay().toInt()) })
        GenreCache.installForTests(GenreCache(File(dir, "genres.tsv").apply { writeText("top-series-0\tDrama\ntop-series-1\tComedy") },
            { _, _ -> GenreCache.GenreAnswer.Failed }))
    }
    @After fun tearDown() {
        core?.close(); TvShellDriver.forgetSharedPlayer(); ViewingLog.installForTests(null); GenreCache.installForTests(null)
        ViewingStatsSources.today = { LocalDate.now() }; dir.deleteRecursively()
    }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun thePageScrollsAPosterOpensItsTitleAndBackReturns() {
        val standIn = TvShellDriver.standInCore(history = true).also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:viewing-stats")
        settle(500)
        tap("Viewing stats")
        settle(1_000)
        assertTrue(showing("TIME WATCHED"))
        // The log began today and holds nothing yet: hours say so, labelled with that day; no history hours.
        assertTrue(dump(), showing("Since 10 Dec 2026"))
        assertTrue(showing("None yet"))
        assertTrue(showing("This month, since 10 Dec"))
        assertFalse(showing("47\u00A0h"))
        assertFalse(showing("About"))
        shot("phone-viewing-stats")
        compose.onAllNodes(hasScrollToKeyAction()).onFirst().performScrollToKey("genres")
        settle(500)
        assertTrue(dump(), showing("TOP GENRES"))
        compose.onAllNodes(hasScrollToKeyAction()).onFirst().performScrollToKey("top")
        settle(500)
        shot("phone-viewing-stats-titles")
        tap("Show 2")
        assertTrue(showing("The title's page"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(1_500)
        assertTrue(showing("MOST WATCHED"))
        tap("Back")
        assertFalse(showing("TIME WATCHED"))
        assertTrue(showing("Viewing stats"))
    }

    private fun dump(): String = compose.onAllNodes(androidx.compose.ui.test.hasText("", substring = true)).fetchSemanticsNodes()
        .joinToString(" | ") { it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.joinToString() }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) settle(50)
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
