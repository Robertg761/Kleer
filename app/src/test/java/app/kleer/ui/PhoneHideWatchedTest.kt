package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.browse.libraryPosterKey
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.hideWatchedKey
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import app.kleer.settings.GuestProfileId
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

/** "Hide watched titles" and the Library's "Unwatched" filter by touch. Film 2 is finished. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneHideWatchedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val settings = AppSettings.inMemory()

    @Before fun install() { FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); AppSettingsRuntime.install(settings) }
    @After fun tearDown() { core?.close(); AppSettingsRuntime.install(null); FeatureStarter.resetForTests(); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        // The looper's clock moves with Compose's: the browse model waits a short merge window on it before it filters.
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(name: String) = compose.onAllNodes(hasText(name) or hasContentDescription(name)).fetchSemanticsNodes().isNotEmpty()

    private fun start() {
        val standIn = TvShellDriver.standInCore(library = listOf(TvShellDriver.finished("top-movie-1", "movie", "Film 2"))).also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
    }

    @Test fun theSwitchInSettingsLeavesTheFinishedFilmOutOfHome() {
        start()
        assertTrue(showing("Film 2"))
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:browsing")
        settle(500)
        tap("Hide watched titles")
        assertTrue(settings.get(hideWatchedKey(GuestProfileId), false))
        tap("Home")
        settle(1_000)
        assertTrue(showing("Film 3"))
        assertFalse(showing("Film 2"))
    }

    @Test fun theLibrarysUnwatchedChip() {
        start()
        tap("Library")
        tap("Filter & sort")
        // The expanded filters push the last row below the fold in portrait.
        val grid = compose.onAllNodes(hasScrollToKeyAction()).onFirst()
        fun checkWatchedPoster() {
            grid.performScrollToKey(libraryPosterKey("movie", "top-movie-1"))
            settle(500)
            compose.onNodeWithContentDescription("Film 2").assertIsDisplayed()
        }
        checkWatchedPoster()
        grid.performScrollToKey("header")
        settle(500)
        tap("Unwatched")
        assertTrue(showing("5 of 6"))
        assertFalse(showing("Film 2"))
        assertTrue(showing("War"))
        tap("Unwatched")
        assertTrue(showing("6 titles"))
        checkWatchedPoster()
    }
}
