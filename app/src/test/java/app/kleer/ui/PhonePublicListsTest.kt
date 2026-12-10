package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import app.kleer.features.PublicLists
import app.kleer.features.PublicListsCopy
import app.kleer.features.publicListsKey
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

/** Feature 16 on a phone: Settings, Home, Lists on Home; a pasted link is read and becomes a Home row; a bad one is explained. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhonePublicListsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val setup = PublicListsTestSetup()

    @Before fun install() = setup.install()
    @After fun tearDown() { core?.close(); setup.tearDown(); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String, substring: Boolean = true) =
        compose.onAllNodesWithText(text, substring = substring, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun paste(text: String) {
        val field = compose.onAllNodes(hasSetTextAction()).onFirst()
        field.performTextClearance(); field.performTextInput(text); settle(300)
    }
    private fun awaitShowing(text: String) { var n = 0; while (!showing(text) && n++ < 60) settle(100) }

    @Test fun aPastedListIsReadAndShowsOnHomeAndABadLinkIsExplained() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:home")
        settle(500)
        assertTrue(showing("Add a public MDBList or TMDB list as a row"))
        tap("Lists on Home")
        assertTrue(showing("Paste the link of a public list"))
        assertFalse("No phone hand-off on a phone", showing("Send from phone"))
        assertTrue(showing("TMDB lists need your TMDB key"))
        // A link that is not a list.
        paste("https://www.imdb.com/title/tt0111161/")
        tap("Add list")
        awaitShowing("That link is not an MDBList or TMDB list")
        assertTrue(showing("That link is not an MDBList or TMDB list"))
        // A TMDB list without a key: said, nothing saved, nothing asked.
        paste("https://www.themoviedb.org/list/28")
        tap("Add list")
        awaitShowing(PublicListsCopy.NeedsKey)
        assertTrue(showing(PublicListsCopy.NeedsKey))
        RatingsTestSetup.shot(compose, "16-lists-phone-needs-key", ::settle)
        assertTrue(setup.http.asked.isEmpty())
        // An MDBList list: read, saved for this profile, listed.
        paste("https://mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week")
        tap("Add list")
        awaitShowing("It shows as a row on Home")
        assertTrue(showing("Added “Top watched movies of the week”"))
        assertTrue(showing("MDBList · 5 titles"))
        val profile = app.kleer.settings.currentProfileId(standIn)
        assertEquals(listOf("Top watched movies of the week"), PublicLists.decodeSaved(setup.settings.get(publicListsKey(profile))).map { it.name })
        RatingsTestSetup.shot(compose, "16-lists-phone-page", ::settle)
        // Back to Settings, then Home: the list is a row.
        tap("Back")
        tap("Home")
        var tries = 0
        while (!showing("Top watched movies of the week") && tries++ < 8) {
            compose.onAllNodes(hasScrollToKeyAction())[0].performScrollToIndex(tries); settle(500)
        }
        assertTrue(showing("Top watched movies of the week"))
        assertTrue(compose.onAllNodes(hasContentDescription("Klaus", substring = true)).fetchSemanticsNodes().isNotEmpty() || showing("Klaus"))
        RatingsTestSetup.shot(compose, "16-lists-phone-home", ::settle)
    }
}
