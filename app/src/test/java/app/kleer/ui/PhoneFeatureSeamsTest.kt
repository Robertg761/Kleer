package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.features.FeatureRegistry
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

/** The feature seams on a phone: a module's Settings row opens its page, and Back (the button or the system's) closes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneFeatureSeamsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val module = SeamTestModule()

    @Before fun install() = FeatureRegistry.installForTests(listOf(module))
    @After fun tearDown() { core?.close(); FeatureRegistry.installForTests(null); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun start() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:seam-test")
        settle(500)
    }

    @Test fun signedOutQuickSettingsHasNoProfileChooser() {
        start()
        tap("Settings")
        assertTrue(showing("Quick settings"))
        assertFalse(showing("Profiles"))
    }

    @Test fun theRowOpensThePageAndItsBackButtonReturnsToSettings() {
        start()
        tap(SeamTestModule.PAGE_ROW)
        assertTrue(showing("A page from a test module"))
        assertEquals(false, module.paneSawTelevision)
        // A full-screen page: no tab bar under it.
        assertFalse(compose.onAllNodes(hasText("Library")).fetchSemanticsNodes().isNotEmpty())
        tap("Back")
        assertFalse(showing("A page from a test module"))
        assertTrue(showing(SeamTestModule.PAGE_ROW))
    }

    @Test fun unpairedPhoneCanReachTvPairing() {
        FeatureRegistry.installForTests(listOf(module, object : app.kleer.features.FeatureModule {
            override val settings = listOf(app.kleer.features.TvLinkPhoneSettings)
        }))
        start()
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:tv-link-tv")
        settle(500)
        assertTrue(showing("YOUR TV"))
        assertTrue(showing("Connect a TV on this Wi-Fi"))
    }

    @Test fun theSystemBackClosesThePageAndATitleItOpenedReturnsToIt() {
        start()
        tap(SeamTestModule.PAGE_ROW)
        tap(SeamTestModule.OPEN_TITLE)
        assertTrue(showing("The title's page"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(1_500)
        assertTrue(showing("A page from a test module"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(1_500)
        assertFalse(showing("A page from a test module"))
        assertTrue(showing(SeamTestModule.PAGE_ROW))
    }

    @Test fun serviceKeysDisappearWhenKidsModeTurnsOn() {
        val settings = app.kleer.settings.AppSettings.inMemory()
        app.kleer.settings.AppSettingsRuntime.install(settings)
        try {
            FeatureRegistry.installForTests(listOf(module, app.kleer.features.TitlePageFeatures))
            start()
            compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:service-keys")
            settle(500)
            assertTrue(showing("SERVICE KEYS"))
            settings.set(app.kleer.features.kids.ProfileGuard.kidsKey(app.kleer.settings.GuestProfileId), true)
            settle(500)
            assertFalse(showing("SERVICE KEYS"))
        } finally { app.kleer.settings.AppSettingsRuntime.install(null) }
    }

    /** Three module buttons (the planned Trailer, Play on TV and Download) all show and answer a tap. */
    private fun threeButtons() {
        module.moreActions = listOf("Play on TV", "Download")
        start()
        tap(SeamTestModule.PAGE_ROW)
        tap(SeamTestModule.OPEN_TITLE)
        assertTrue(showing("The title's page"))
        for (label in listOf("Play on TV", "Download")) {
            tap("More actions for The title's page")
            val node = compose.onNodeWithContentDescription("$label The title's page").assertIsDisplayed().fetchSemanticsNode()
            // More actions has its own window. Measure each button against the sheet's root.
            val root = generateSequence(node) { it.parent }.last().boundsInRoot
            val bounds = node.boundsInRoot
            assertTrue(label, bounds.width > 40f && bounds.left >= root.left - 1f && bounds.right <= root.right + 1f)
            tap("$label The title's page")
        }
        assertEquals(listOf("Play on TV", "Download"), module.pressed)
        tap("More actions for The title's page")
        assertTrue(compose.onAllNodes(hasContentDescription("Test action for The title's page")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun backFromACatalogOpenedInSearchReturnsToSearch() {
        start()
        tap("Search")
        tap("Catalogs")
        tap(app.kleer.browse.catalogChipLabel("Popular", "movie"))
        assertTrue(compose.onAllNodes(hasContentDescription("Search titles")).fetchSemanticsNodes().isNotEmpty())
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(1_500)
        assertTrue(showing("Browse catalogs"))
        assertTrue(compose.onAllNodes(hasContentDescription("Search titles")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun threeTitleButtonsFitInPortrait() = threeButtons()

    @Config(qualifiers = "w852dp-h393dp-land-xxhdpi")
    @Test fun threeTitleButtonsFitInLandscape() = threeButtons()
}
