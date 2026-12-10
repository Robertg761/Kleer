package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.core.LibraryEntry
import app.kleer.features.FeatureInbox
import app.kleer.features.FeatureModule
import app.kleer.features.FeaturePane
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.HomeRowsArrangement
import app.kleer.features.HomeRowsTransform
import app.kleer.features.ScheduleCache
import app.kleer.features.ScheduledEpisode
import app.kleer.features.SeriesSchedule
import app.kleer.features.UpcomingEpisodes
import app.kleer.features.UpcomingPage
import app.kleer.features.UpcomingRowsTransform
import app.kleer.features.UpcomingStore
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A profile following two series: one with an episode out yesterday, one with episodes coming. */
internal object UpcomingFixtures {
    val dir: File = Files.createTempDirectory("upcoming").toFile()
    private val zone: ZoneId = ZoneId.systemDefault()
    private fun on(offset: Long) = LocalDate.now(zone).plusDays(offset).toString()
    fun install(withSchedule: Boolean = true) {
        val store = UpcomingStore(dir)
        val now = System.currentTimeMillis()
        if (withSchedule) store.write("p1", ScheduleCache(mapOf(
            "tt0000001" to SeriesSchedule("tt0000001", "Severance", null, now, false, listOf(
                ScheduledEpisode(2, 5, "Trojan's Horse", on(-1)), ScheduledEpisode(2, 6, "Attila", on(6)))),
            "tt0000002" to SeriesSchedule("tt0000002", "Slow Horses", null, now, false, listOf(
                ScheduledEpisode(5, 1, "Missing", on(1)), ScheduledEpisode(5, 2, "Unseen", on(8)))))))
        else store.write("p1", ScheduleCache.Empty)
        UpcomingStore.installed.value = store
        val library = listOf(
            LibraryEntry("tt0000001", "series", "Severance", null, false, false, "tt0000001:2:5", 1, 0, now - 1000),
            LibraryEntry("tt0000002", "series", "Slow Horses", null, true, false, null, 0, 0, now - 2000))
        val module = object : FeatureModule {
            override val panes: List<FeaturePane> = listOf(UpcomingPage)
            override val homeRows: List<HomeRowsTransform> = listOf(
                UpcomingRowsTransform(source = { null }, profiles = { flowOf("p1") }, libraries = { flowOf(library) }), HomeRowsArrangement)
        }
        FeatureRegistry.installForTests(listOf(module)); FeatureStarter.resetForTests()
        AppSettingsRuntime.install(AppSettings.inMemory())
    }
    fun remove() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); AppSettingsRuntime.install(null)
        UpcomingStore.installed.value = null; UpcomingEpisodes.state.value = null
    }
}

/** The "New episodes" row and the Upcoming page on the TV, by remote. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvUpcomingEpisodesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)

    @After fun tearDown() { tv.close(); UpcomingFixtures.remove() }

    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true, ignoreCase = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun theRowShowsUnderContinueWatchingAndSeeAllOpensTheCalendar() {
        UpcomingFixtures.install()
        tv.start()
        // The browse model merges changes over a short window on the looper's clock before Home shows the new row.
        repeat(30) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); tv.settle(50) }
        val path = mutableListOf<String>()
        while (!tv.focused().contains("Severance") && path.size < 6) { tv.press(KEYCODE_DPAD_DOWN, 700); path += tv.focused() }
        assertTrue(path.toString(), tv.focused().contains("Severance"))
        assertTrue(path.toString(), path.size == 2)   // Continue watching, then this row
        assertTrue(showing("New episodes"))
        assertTrue(showing("New S2 E5"))
        shot("14-upcoming-tv-home")
        // OK opens the series; Back returns to its card.
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        assertTrue(showing("The title's page"))
        tv.press(KEYCODE_BACK, 1_500)
        assertTrue(tv.focused(), tv.focused().contains("Severance"))
        // See all, after the row's one card, opens the calendar.
        tv.press(KEYCODE_DPAD_RIGHT, 700)
        val onSeeAll = tv.focused()
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        assertTrue(onSeeAll + " -> " + tv.focused(), showing("Upcoming episodes"))
        assertTrue(showing("Tomorrow"))   // "Recently aired" sits below the first screen (checked in the model test)
        assertTrue(showing("S5 E1 · Missing"))
        val first = tv.awaitFocusWhere { it.contains("Slow Horses") }
        assertTrue(first, first.contains("Slow Horses"))
        shot("14-upcoming-tv-calendar")
        // Down walks the list; OK opens the series; Back returns to the same line, and Back again to Home.
        tv.press(KEYCODE_DPAD_DOWN, 700)
        val second = tv.focused()
        assertTrue(second, second.contains("Severance"))
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        assertTrue(showing("The title's page"))
        tv.press(KEYCODE_BACK, 1_500)
        assertTrue(tv.focused(), tv.focused() == second)
        tv.press(KEYCODE_BACK, 1_500)
        assertTrue(showing("New episodes"))
        assertTrue(tv.focused(), !tv.focused().contains("Slow Horses"))
    }

    @Test fun withNothingFollowedThereIsNoRowAndTheCalendarSaysWhy() {
        UpcomingFixtures.install(withSchedule = false)
        tv.start()
        // The browse model merges changes over a short window on the looper's clock before Home shows the new row.
        repeat(30) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); tv.settle(50) }
        assertTrue(!showing("New episodes"))
        compose.runOnUiThread { FeatureInbox.open("upcoming") }
        tv.settle(1_500)
        assertTrue(showing("Series you save or watch will show their next episodes here."))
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
