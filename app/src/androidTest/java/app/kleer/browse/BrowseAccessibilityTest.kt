package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.lifecycle.SavedStateHandle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import app.kleer.core.*
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BrowseAccessibilityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun model() = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {},
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    @Test fun shortSynopsisThatOverflowsFourLinesCanExpand() {
        val model = model()
        val media = MediaItem("film", "movie", "Film", description =
            "A story about a traveler returning to a familiar town. Every doorway recalls another memory, and each person she meets has a different account of why she left.",
            payload = buildJsonObject {})
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                KleerTheme(false) {
                    Box(Modifier.width(240.dp).height(600.dp)) {
                        DetailScreen(BrowseUiState(details = media), model, {}, onStreams = { _, _ -> })
                    }
                }
            }
        }
        compose.onNodeWithText("Read more").assertExists().performScrollTo().performClick()
        compose.onNodeWithText("Show less").assertExists()
    }

    @Test fun libraryActionsIdentifyTheirTitle() {
        val model = model()
        val entry = LibraryEntry("film", "movie", "The Film", null, true, false, null, 0, 0)
        compose.setContent {
            KleerTheme(false) {
                LibraryScreen(BrowseUiState(library = listOf(entry)), model, { _, _ -> })
            }
        }
        // The grid shows posters; every per-title action lives behind the overflow button.
        compose.onNodeWithContentDescription("More actions for The Film").performClick()
        compose.onNodeWithContentDescription("Mark The Film watched").assertExists()
        compose.onNodeWithContentDescription("View The Film").assertExists()
        compose.onNodeWithContentDescription("Remove The Film from library").assertExists()
    }

    @Test fun emptySourcePickerWithNoProviderOffersSetup() {
        val model = model()
        var setup = false
        val media = MediaItem("film", "movie", "The Film", payload = buildJsonObject {})
        compose.setContent {
            KleerTheme(false) {
                StreamPickerScreen(BrowseUiState(details = media, metaId = "film", videoId = "film",
                    streamsLoading = false), model, {}, {}, onSetupProvider = { setup = true })
            }
        }
        compose.onNodeWithText("Add a source addon").performClick()
        assertTrue(setup)
        compose.onNodeWithText("None of your addons offers sources", substring = true).assertIsDisplayed()
    }
    @Test fun restoredSourceMetadataFailureOffersEnabledRefresh() {
        val source = MutableStateFlow(CoreSnapshot())
        val commands = mutableListOf<CoreCommand>()
        val model = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            SavedStateHandle(mapOf("browse.type" to "movie", "browse.meta" to "film", "browse.video" to "film")))
        compose.setContent {
            val state by model.state.collectAsState()
            KleerTheme(false) { StreamPickerScreen(state, model, {}, {}) }
        }
        compose.runOnIdle { source.value = CoreSnapshot(selectedMetaId = "film", detailsLoading = false,
            errors = listOf(CoreError(CoreOperation.DETAILS, "film", CoreErrorCategory.NETWORK))) }
        compose.onNodeWithText("Try again").assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(commands.filterIsInstance<CoreCommand.LoadDetails>().last().forceReload) }
    }

    @Test fun declaredCatalogChoicesEnforceProviderLimit() {
        val catalog = AddonCatalog("filtered", "movie", "Filtered", listOf("genre"), listOf("genre"),
            listOf(AddonExtra("genre", true, listOf("Drama", "Comedy", "Action"), 2)))
        val addon = AddonInfo("a", "fixture", "Fixture", listOf("movie"), listOf(catalog))
        val source = MutableStateFlow(CoreSnapshot(addons = listOf(addon)))
        val commands = mutableListOf<CoreCommand>()
        val model = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
        compose.setContent { KleerTheme(false) { SearchScreen(BrowseUiState(addons = listOf(addon)), model, { _, _ -> }) } }
        compose.onNodeWithText("Catalogs").performClick()
        compose.onNodeWithText("Filtered Movies").performClick()
        compose.onNodeWithContentDescription("genre: Drama").performScrollTo().performClick()
        compose.onNodeWithContentDescription("genre: Comedy").performScrollTo().performClick()
        compose.onNodeWithContentDescription("genre: Action").assertIsNotEnabled()
        compose.onNodeWithText("Open catalog").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("Drama", "Comedy"), (commands.single() as CoreCommand.LoadCatalog).extraSelections["genre"])
        }
    }

    @Test fun typeFilteredSearchHasClearFilterRecoveryWithoutUnrelatedSpinner() {
        val model = model()
        val movie = MediaItem("film", "movie", "A movie", payload = buildJsonObject {})
        val row = CatalogRow("search", "a", "movie", "search", "Search", listOf(movie), false)
        val addon = AddonInfo("a", "fixture", "Fixture", listOf("movie"),
            listOf(AddonCatalog("search", "movie", "Search", listOf("search"))))
        compose.setContent {
            KleerTheme(false) { SearchScreen(BrowseUiState(query = "film", searchRows = listOf(row), addons = listOf(addon),
                loading = true, searchLoading = false), model, { _, _ -> }) }
        }
        compose.onNodeWithText("Series").performClick()
        compose.onNodeWithText("Searching…").assertDoesNotExist()
        compose.onNodeWithText("Clear result filter").performScrollTo().performClick()
        compose.onNodeWithContentDescription("A movie").assertExists()
    }

    @Test fun restoredSearchControlsAndClearFiltersFollowExternallyOpenedCatalog() {
        val addon = AddonInfo("a", "fixture", "Fixture", listOf("movie", "series"), listOf(
            AddonCatalog("old", "movie", "Old"), AddonCatalog("new", "series", "New", listOf("genre"),
                extra = listOf(AddonExtra("genre", options = listOf("Drama", "Comedy"), optionsLimit = 2)))))
        val source = MutableStateFlow(CoreSnapshot(addons = listOf(addon)))
        val commands = mutableListOf<CoreCommand>()
        val model = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
        var showSearch by mutableStateOf(true)
        var browseState by mutableStateOf(BrowseUiState(addons = listOf(addon), discovering = true,
            selectedCatalog = CatalogSelection("a", "movie", "old", emptyMap())))
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            KleerTheme(false) {
                if (showSearch) holder.SaveableStateProvider("Search") {
                    SearchScreen(browseState, model, { _, _ -> })
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { showSearch = false }
        compose.waitForIdle()
        compose.runOnIdle {
            browseState = browseState.copy(selectedCatalog = CatalogSelection("a", "series", "new", emptyMap(),
                mapOf("genre" to listOf("Drama"))))
            showSearch = true
        }
        compose.onNodeWithText("Clear catalog filters").performScrollTo().performClick()
        compose.runOnIdle {
            val request = commands.single() as CoreCommand.LoadCatalog
            assertEquals("new", request.catalogId)
            assertEquals("series", request.type)
            assertTrue(request.extras.isEmpty())
            assertTrue(request.extraSelections.isEmpty())
        }
        // The catalog page keeps the full catalog chooser behind its "All catalogs" disclosure.
        compose.onNodeWithText("All catalogs").performClick()
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("New Series"))
        compose.onNode(hasText("New Series") and hasClickAction()).assertIsSelected()
    }

    @Test fun exhaustedCatalogShowsCompletionAndHidesPagination() {
        val model = model()
        val media = MediaItem("film", "movie", "A movie", payload = buildJsonObject {})
        val selection = CatalogSelection("a", "movie", "finite", emptyMap())
        val row = CatalogRow("finite", "a", "movie", "finite", "Finite", listOf(media), false)
        compose.setContent { KleerTheme(false) {
            SearchScreen(BrowseUiState(discovering = true, selectedCatalog = selection,
                catalogRows = listOf(row), catalogHasNextPage = false), model, { _, _ -> })
        } }
        compose.onNode(hasScrollToNodeAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToNode(hasText("End of catalog."))
        compose.onNodeWithText("End of catalog.").assertExists()
        compose.onNodeWithText("Load more").assertDoesNotExist()
    }

    @Test fun missingSearchProviderOffersAddonRecovery() {
        val model = model()
        var addons = false
        compose.setContent { KleerTheme(false) {
            SearchScreen(BrowseUiState(query = "film"), model, { _, _ -> }, onAddons = { addons = true })
        } }
        compose.onNodeWithText("Manage addons").performScrollTo().performClick()
        assertTrue(addons)
    }

    @Test fun unavailableProviderIsCollapsedUntilRequestedAndHealthySourceStaysVisible() {
        val model = model()
        val notice = StreamDescriptor("notice", buildJsonObject { put("name", "Configuration notice") })
        val direct = StreamDescriptor("video", buildJsonObject { put("name", "Working video"); put("url", "https://example.test/video") })
        compose.setContent { KleerTheme(false) {
            StreamPickerScreen(BrowseUiState(videoId = "film", streams = listOf(
                StreamGroup("notice", "film", "movie", listOf(notice), false),
                StreamGroup("video", "film", "movie", listOf(direct), false))), model, {}, {})
        } }
        compose.onNodeWithText("Configuration notice").assertDoesNotExist()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Select Working video"))
        compose.onNodeWithText("Select Working video").assertExists()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Show unavailable sources"))
        compose.onNodeWithText("Show unavailable sources").performClick()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Configuration notice"))
        compose.onNodeWithText("Configuration notice").assertExists()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
    @Test fun televisionReturnsFocusToEveryDetailLaunchAction() {
        val model = model()
        val media = MediaItem("film", "series", "The Film", videos = listOf(VideoInfo("episode", "Finale", null, null, null)), payload = buildJsonObject {})
        val entry = LibraryEntry("film", "series", "The Film", null, true, false, "episode", 60_000, 120_000)
        var pane by mutableStateOf("details")
        compose.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            val holder = rememberSaveableStateHolder()
            KleerTheme(true) {
                if (pane == "details") holder.SaveableStateProvider("details") {
                    DetailScreen(BrowseUiState(metaId = "film", details = media, library = listOf(entry)), model, {},
                        onQuickPlay = { _, _, _ -> pane = "sources" }, onStreams = { _, _ -> pane = "sources" })
                } else holder.SaveableStateProvider("sources") {
                    StreamPickerScreen(BrowseUiState(details = media, videoId = "film"), model, { pane = "details" }, {})
                }
            }
        }
        for (label in listOf("Resume The Film", "Start The Film over", "Choose source for The Film", "Play The Film, Finale")) {
            // Start over and Choose source are rows of the TV's More sheet (issue #34).
            val inMore = label.startsWith("Start ") || label.startsWith("Choose source")
            if (inMore) {
                compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription("More actions for The Film"))
                compose.onNodeWithContentDescription("More actions for The Film").performSemanticsAction(SemanticsActions.RequestFocus)
                compose.onNodeWithContentDescription("More actions for The Film").assertIsFocused()
                    .performKeyInput { pressKey(Key.DirectionCenter) }
                compose.onNodeWithContentDescription(label).performClick()
            } else {
                compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(label))
                compose.onNodeWithContentDescription(label).performSemanticsAction(SemanticsActions.RequestFocus)
                compose.onNodeWithContentDescription(label).performKeyInput { pressKey(Key.DirectionCenter) }
            }
            compose.runOnIdle { assertEquals("sources", pane) }
            compose.onNodeWithText("Back to details").performSemanticsAction(SemanticsActions.RequestFocus)
            compose.onNodeWithText("Back to details").assertIsFocused()
            compose.onNodeWithText("Back to details").performKeyInput { pressKey(Key.DirectionCenter) }
            compose.runOnIdle { assertEquals("details", pane) }
            // A row of the More sheet hands its return to the More button.
            val returnsTo = if (inMore) "More actions for The Film" else label
            try {
                compose.onNodeWithContentDescription(returnsTo).assertIsDisplayed().assertIsFocused()
            } catch (failure: AssertionError) {
                throw AssertionError("Return focus failed for $label\n${compose.onRoot().printToString()}", failure)
            }
        }
    }

}
