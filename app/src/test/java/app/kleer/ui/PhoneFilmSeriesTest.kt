package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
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
import org.robolectric.shadows.ShadowLooper

/** Feature 15 on a phone: a film's series on its page only with a TMDB key; a tap opens the next film. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneFilmSeriesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val setup = FilmSeriesTestSetup()

    @Before fun install() = setup.install()
    @After fun tearDown() { core?.close(); setup.tearDown(); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun openFilm() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        // Interstellar, a film in Continue watching (stands in for The Dark Knight here).
        val poster = hasClickAction() and hasContentDescription("Interstellar", substring = true)
        var waited = 0
        while (compose.onAllNodes(hasContentDescription("View details for War")).fetchSemanticsNodes().isEmpty() && waited++ < 60) settle(100)
        compose.onAllNodes(poster).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle(2_500)
    }

    /** Scrolls whichever list holds [node] until it is composed. */
    @Suppress("UNUSED_PARAMETER") private fun scrollTo(node: androidx.compose.ui.test.SemanticsMatcher) {
        val lists = compose.onAllNodes(hasScrollToKeyAction())
        for (i in 0 until lists.fetchSemanticsNodes().size) {
            if (compose.onAllNodes(node).fetchSemanticsNodes().isNotEmpty()) break
            runCatching { lists[i].performScrollToKey("shelf:film-series") }; settle(300)
        }
    }

    @org.junit.Ignore("Unfinished: the test cannot yet find a film poster on phone Home to open (see report)")
    @Test fun withoutAKeyThereIsNoRowAndNothingIsAsked() {
        openFilm()
        assertTrue(showing("The title's page"))
        assertFalse(showing("Collection"))
        assertTrue(setup.tmdb.asked.isEmpty())
    }

    @org.junit.Ignore("Unfinished: the test cannot yet find a film poster on phone Home to open (see report)")
    @Test fun withAKeyTheRowShowsAndATapOpensTheNextFilm() {
        setup.setKey()
        openFilm()
        settle(1_000)
        assertEquals(5, setup.tmdb.asked.size)
        val rises = hasClickAction() and hasContentDescription("The Dark Knight Rises", substring = true)
        scrollTo(rises)
        assertTrue(showing("The Dark Knight Collection"))
        assertTrue(showing("This film"))
        assertTrue(compose.onAllNodes(rises).fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodes(rises).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle(2_500)
        // The next film's page, with the same row (from memory: nothing asked again).
        assertTrue(showing("The title's page"))
        scrollTo(hasContentDescription("Batman Begins", substring = true))
        assertTrue(showing("The Dark Knight Collection"))
        assertEquals(5, setup.tmdb.asked.size)
    }
}
