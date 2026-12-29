@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import app.kleer.addons.AddonController
import app.kleer.core.CoreDriver
import app.kleer.core.CoreFacade
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

/** Shell policy with real Compose focus and Back dispatch; no native profile or library writes. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class TvShellNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: CoreFacade

    @Test fun backFromLibraryReturnsHomeBeforeActivityExit() = shell { exits ->
        activate("Library")
        compose.onNodeWithText("Your library").assertExists()
        returnToLibraryRail()
        back()
        assertEquals("Back in a TV root section must return Home first", 0, exits())
        action("Home").assertIsFocused()
        compose.onNodeWithText("More info").assertExists()
        back()
        assertEquals("A second Back from the Home rail may exit", 1, exits())
    }

    @Test fun backFromHomeContentReturnsToRailBeforeActivityExit() = shell { exits ->
        focus("More info")
        back()
        assertEquals("Back in Home content must offer the rail before exiting", 0, exits())
        action("Home").assertIsFocused()
        back()
        assertEquals(1, exits())
    }

    @Test fun returningHomeWithBackKeepsRailAheadOfSavedContentFocus() = shell { exits ->
        focus("More info")
        activate("Library")
        returnToLibraryRail()
        back()
        assertEquals(0, exits())
        action("Home").assertIsFocused()
    }

    @Test fun emptyLibraryBrowseHomeReturnsToHomeContent() = shell {
        focus("More info")
        activate("Library")
        compose.onNode(hasScrollToNodeAction() and SemanticsMatcher.keyIsDefined(
            androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToNode(hasText("Browse Home"))
        activate("Browse Home")
        awaitFocus("More info")
    }

    @Test fun leftFromSettingsContentReturnsToSelectedRailItem() = shell {
        activate("Settings")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Open torrent"))
        focus("Open torrent")
        action("Open torrent").performKeyInput { pressKey(Key.DirectionLeft) }
        action("Settings").assertIsFocused()
    }

    @Test fun returningFromManageAddonsRestoresItsVisibleFocus() = shell {
        activate("Settings")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Manage addons"))
        activate("Manage addons")
        action("Add addon").assertIsDisplayed().assertIsFocused()
        back()
        action("Manage addons").assertIsDisplayed().assertIsFocused()
    }

    @Test fun addonRailEntryKeepsKeyboardClosedUntilManifestFieldIsEntered() = shell {
        activate("Addons")
        assertSafeAddonEntryThenEnterManifest()
    }

    @Test fun settingsAddonEntryKeepsKeyboardClosedUntilManifestFieldIsEntered() = shell {
        activate("Settings")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Manage addons"))
        activate("Manage addons")
        assertSafeAddonEntryThenEnterManifest()
    }

    @Test fun okOnSearchRailEntersQueryRatherThanDisabledSearchAction() = shell {
        // Since 0.1.3 OK on Search goes straight into the (empty) field, so the rail folds away.
        activate("Search")
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithTag("search-field").assertIsFocused() }.isSuccess }
        compose.onNodeWithTag("search-field").assertIsFocused()
    }

    @Test fun delayedHomeRowsCannotStealFocusAfterExplicitRailReturn() {
        val driver = Driver()
        shell(driver) {
            focus("More info")
            activate("Library")
            returnToLibraryRail()
            driver.rowsVisible = false
            compose.waitUntil(5_000) { core.state.value.catalogRows.isEmpty() }
            back()
            action("Home").assertIsFocused()
            compose.onNodeWithText("More info").assertDoesNotExist()
            // The destination has finished its entrance and one-frame rail request before
            // the catalog response arrives. Its old focused card must not restore later.
            compose.mainClock.advanceTimeBy(300)
            driver.rowsVisible = true
            compose.waitUntil(5_000) { compose.onAllNodesWithText("More info").fetchSemanticsNodes().isNotEmpty() }
            action("Home").assertIsFocused()
        }
    }

    @Test fun freshTvTitleEntryStartsAtPrimaryActionInsteadOfSavedDeepEpisode() = shell(Driver(series = true)) {
        activate("More info")
        focusDeepEpisode()
        back()
        activate("More info")
        compose.onNodeWithContentDescription("Choose an episode of Fixture title").assertIsDisplayed().assertIsFocused()
    }

    @Test fun sourceReturnKeepsTvEpisodeFocusWithinTheSameTitleVisit() = shell(Driver(series = true)) {
        activate("More info")
        focusDeepEpisode()
        action("S1 · E7 · Episode 7").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("Choose your source").assertExists()
        back()
        action("S1 · E7 · Episode 7").assertIsDisplayed().assertIsFocused()
    }

    @Test fun freshPhoneTitleEntryPreservesItsExistingEpisodeRestoration() = shell(Driver(series = true), television = false) {
        activate("More info")
        focusDeepEpisode()
        back()
        activate("More info")
        action("S1 · E7 · Episode 7").assertIsDisplayed().assertIsFocused()
    }

    private fun focusDeepEpisode() {
        compose.onNode(hasScrollToNodeAction() and SemanticsMatcher.keyIsDefined(
            androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToNode(hasText("S1 · E7 · Episode 7"))
        focus("S1 · E7 · Episode 7")
    }

    private fun assertSafeAddonEntryThenEnterManifest() {
        action("Add addon").assertIsDisplayed().assertIsFocused()
        compose.onNodeWithTag("addon-manifest-input").assertDoesNotExist()
        activate("Add addon")
        action("Set up with your phone").assertIsFocused()
        activate("Set up on this TV")
        activate("Use a setup link")
        val field = compose.onNodeWithTag("addon-manifest-input")
        field.assertIsDisplayed().assertIsFocused()
        compose.runOnIdle {
            val insets = requireNotNull(ViewCompat.getRootWindowInsets(compose.activity.window.decorView))
            assertFalse("Moving to the link must not open the keyboard before OK", insets.isVisible(WindowInsetsCompat.Type.ime()))
        }
        field.performKeyInput { pressKey(Key.DirectionCenter) }
        val manifest = "https://example.test/comet/s/synthetic/config%2Fvalue%3D/manifest.json"
        field.performTextInput(manifest)
        compose.onNodeWithContentDescription("Hide Setup link").performClick()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        compose.runOnIdle {
            assertEquals(manifest, ViewModelProvider(compose.activity)[AddonController::class.java].state.value.input)
        }
    }

    private fun action(label: String) = compose.onNode(hasText(label) and hasClickAction() and isEnabled())
    private fun awaitFocus(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(label) and isFocused()).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun returnToLibraryRail() {
        // OK on a rail destination enters its content. The first Back returns to that section's rail.
        awaitFocus("Browse Home")
        back()
        awaitFocus("Library")
    }
    private fun focus(label: String) {
        action(label).performSemanticsAction(SemanticsActions.RequestFocus)
        action(label).assertIsFocused()
    }
    private fun activate(label: String) {
        focus(label)
        action(label).performKeyInput { pressKey(Key.DirectionCenter) }
    }
    private fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    private fun shell(driver: Driver = Driver(), television: Boolean = true, check: (() -> Int) -> Unit) {
        var exits = 0
        compose.runOnIdle {
            compose.activity.onBackPressedDispatcher.addCallback(compose.activity, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { exits++ }
            })
        }
        core = CoreFacade(driver)
        try {
            compose.setContent {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                KleerTheme(television) { BrowseShell(core, television, null, {}) }
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("More info").fetchSemanticsNodes().isNotEmpty() }
            check { exits }
        } finally { core.close() }
    }

    private class Driver(private val series: Boolean = false) : CoreDriver {
        @Volatile var rowsVisible = true
        override fun dispatch(field: String, action: JsonObject) = Unit
        override fun close() = Unit
        override fun snapshot(): String {
            val type = if (series) "series" else "movie"
            val catalogs = if (rowsVisible) """[[{"request":{"base":"https://fixture.invalid/manifest.json","path":{"resource":"catalog","type":"$type","id":"featured","extra":[]}},"content":{"type":"Ready","content":[{"id":"opaque","type":"$type","name":"Fixture title"}]}}]]""" else "[]"
            val videos = if (series) (1..8).joinToString(",") {
                """{"id":"episode-$it","title":"Episode $it","season":1,"episode":$it}"""
            } else ""
            return """{
              "ctx":{"profile":{"addons":[{"transportUrl":"https://fixture.invalid/manifest.json","manifest":{"id":"fixture","name":"Fixture","types":["$type"],"catalogs":[{"id":"featured","type":"$type","name":"Featured"}]}}]}},
              "board":{"catalogs":$catalogs},
              "metaDetails":{"selected":{"metaPath":{"id":"opaque","type":"$type"},"streamPath":{"id":"episode-7","type":"$type"}},
                "metaItems":[{"content":{"type":"Ready","content":{"id":"opaque","type":"$type","name":"Fixture title","videos":[$videos]}}}],"streams":[]}
            }"""
        }
    }
}
