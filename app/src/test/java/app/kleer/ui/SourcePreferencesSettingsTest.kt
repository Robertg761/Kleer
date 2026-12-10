package app.kleer.ui

import android.view.KeyEvent.*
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
import app.kleer.browse.QualityCeiling
import app.kleer.browse.SourcePreferences
import app.kleer.browse.SourcePreferencesRuntime
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.SourcePreferenceNames
import app.kleer.features.SourcesFeatures
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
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
import org.robolectric.shadows.ShadowLooper

/** The Sources card in Settings, through the Sources lane's module: with a remote on a TV and by touch on a phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SourcePreferencesSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private var core: app.kleer.core.CoreFacade? = null
    private val settings = AppSettings.inMemory()

    @Before fun install() {
        SourcePreferences.store(settings, SourcePreferences(ceiling = QualityCeiling.FHD))
        AppSettingsRuntime.install(settings)
        FeatureRegistry.installForTests(listOf(SourcesFeatures)); FeatureStarter.resetForTests()
    }
    @After fun tearDown() {
        tv.close(); core?.close(); FeatureRegistry.installForTests(null); FeatureStarter.resetForTests()
        AppSettingsRuntime.install(null); SourcePreferencesRuntime.bind(null); TvShellDriver.forgetSharedPlayer()
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    // The source list ranks with what it observes: a preference changed while it is open reorders it at once.
    @Config(sdk = [34])
    @Test fun whatTheSourceListRanksWithFollowsAChange() {
        SourcePreferencesRuntime.bind(settings)
        var seen: SourcePreferences? = null
        var compositions = 0
        compose.setContent { seen = SourcePreferencesRuntime.observed(); compositions++ }
        compose.waitForIdle()
        assertEquals(QualityCeiling.FHD, seen?.ceiling)
        compose.runOnIdle { SourcePreferences.store(settings, SourcePreferences(ceiling = QualityCeiling.HD)) }
        compose.waitForIdle()
        assertEquals(QualityCeiling.HD, seen?.ceiling)
        assertEquals(SourcePreferencesRuntime.live(), seen)
        val before = compositions
        compose.runOnIdle { SourcePreferences.store(settings, SourcePreferences(ceiling = QualityCeiling.HD)) }
        compose.waitForIdle()
        assertTrue("storing the same again changes nothing on screen", compositions - before <= 1)
    }

    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    @Test fun theThreeRowsAreReachedWithTheRemoteAndShowWhatIsStored() {
        tv.start(TvShellDriver.standInCore())
        tv.press(KEYCODE_DPAD_LEFT, 800)
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Settings", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        val quality = "${SourcePreferenceNames.QUALITY}, 1080p"
        var presses = 0
        while (tv.focused() != quality && presses++ < 40) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertEquals(quality, tv.focused())
        assertTrue(showing(SourcePreferenceNames.CARD.uppercase()) || showing(SourcePreferenceNames.CARD))
        tv.press(KEYCODE_DPAD_DOWN, 400)
        assertEquals("${SourcePreferenceNames.SIZE}, No limit", tv.focused())
        tv.press(KEYCODE_DPAD_DOWN, 400)
        assertEquals("${SourcePreferenceNames.KIND}, ${SourcePreferenceNames.NO_PREFERENCE}", tv.focused())
        // The shell started the module: Play's ranking now reads these settings.
        assertEquals(QualityCeiling.FHD, SourcePreferencesRuntime.live().ceiling)
        SourcePreferences.store(settings, SourcePreferences(ceiling = QualityCeiling.HD))
        assertEquals(QualityCeiling.HD, SourcePreferencesRuntime.live().ceiling)
        compose.mainClock.advanceTimeBy(500)
        assertTrue(showing("720p"))
    }

    @Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
    @Test fun aPhoneShowsTheRowsAndATapOpensTheChoices() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:source-preferences")
        settle(500)
        assertTrue(showing(SourcePreferenceNames.QUALITY))
        assertTrue(showing(SourcePreferenceNames.SIZE))
        assertTrue(showing(SourcePreferenceNames.KIND))
        assertTrue(showing("1080p"))
        tap(SourcePreferenceNames.SIZE)
        assertTrue("the sheet lists the ladder", showing("Films 20 GB, episodes 5 GB"))
    }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
}
