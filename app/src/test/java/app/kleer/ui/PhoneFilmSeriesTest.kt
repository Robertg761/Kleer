package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyChild
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToIndex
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
        // Interstellar, third in Continue watching (stands in for The Dark Knight here). A phone composes only the
        // first two cards of that row, so the row is scrolled to it first.
        val war = hasContentDescription("Choose an episode of War")
        val poster = hasClickAction() and hasContentDescription("View details for Interstellar")
        var waited = 0
        while (compose.onAllNodes(war).fetchSemanticsNodes().isEmpty() && waited++ < 60) settle(100)
        compose.onNode(hasScrollToIndexAction() and hasAnyChild(war)).performScrollToIndex(2)
        settle(500)
        compose.onAllNodes(poster).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle(2_500)
    }

    /** Scrolls the title page to the film series row, then the row to [node]. */
    private fun scrollTo(node: SemanticsMatcher) {
        val lists = compose.onAllNodes(hasScrollToKeyAction())
        for (i in 0 until lists.fetchSemanticsNodes().size) runCatching { lists[i].performScrollToKey("shelf:film-series") }
        settle(500)
        var i = 0
        while (compose.onAllNodes(node).fetchSemanticsNodes().isEmpty() && i < 4) { series().performScrollToIndex(i++); settle(300) }
    }

    /** The film series row (a row of posters that holds Batman Begins, the series' first film). */
    private fun series() = compose.onNode(hasScrollToIndexAction() and hasAnyChild(hasContentDescription("Batman Begins", substring = true)))

    /** What each poster of the series row says, left to right (only the ones composed). */
    private fun cards() = series().fetchSemanticsNode().children
        .mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() }

    @Test fun withoutAKeyThereIsNoRowAndNothingIsAsked() {
        openFilm()
        assertTrue(showing("The title's page"))
        assertFalse(showing("Collection"))
        assertTrue(setup.tmdb.asked.isEmpty())
    }

    @Test fun withAKeyTheRowShowsAndATapOpensTheNextFilm() {
        setup.setKey()
        openFilm()
        settle(1_000)
        assertEquals(5, setup.tmdb.asked.size)
        val rises = hasClickAction() and hasContentDescription("The Dark Knight Rises", substring = true)
        scrollTo(rises)
        assertTrue(showing("The Dark Knight Collection"))
        // Watching order (release order), the page's own film marked; the film with no date yet is left out.
        val order = cards()
        assertEquals(order.toString(), 3, order.size)
        assertTrue(order[0], order[0].contains("Batman Begins") && order[0].contains("2005") && !order[0].contains("this film"))
        assertTrue(order[1], order[1].contains("The Dark Knight") && order[1].contains("this film"))
        assertTrue(order[2], order[2].contains("The Dark Knight Rises") && !order[2].contains("this film"))
        assertTrue(showing("THIS FILM"))
        app.kleer.ui.RatingsTestSetup.shot(compose, "phone-film-series", ::settle)
        compose.onAllNodes(rises).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle(2_500)
        // The next film's page, with the same row (from memory: nothing asked again), now marking that film.
        assertTrue(showing("The title's page"))
        scrollTo(hasContentDescription("Batman Begins", substring = true))
        assertTrue(showing("The Dark Knight Collection"))
        assertTrue(cards().toString(), cards().single { it.contains("this film") }.contains("The Dark Knight Rises"))
        assertEquals(5, setup.tmdb.asked.size)
    }
}
