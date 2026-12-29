package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.kleer.core.CatalogRow
import app.kleer.core.CoreSnapshot
import app.kleer.core.MediaItem
import app.kleer.ui.CinemaBackground
import app.kleer.ui.KleerTheme
import app.kleer.ui.TvMetrics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.roundToInt

/** Reproduces the mixed-height card navigation seen on the Google TV Streamer. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
class TvCatalogNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun media(id: String, name: String, type: String = "movie") =
        MediaItem(id, type, name, payload = buildJsonObject {})

    @Composable private fun KeyboardInput(content: @Composable () -> Unit) {
        val input = LocalInputModeManager.current
        LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
        KleerTheme(true, content)
    }

    @Test fun downFromShortTitleReachesNextShelfInsteadOfLongTitleBesideIt() {
        val movies = CatalogRow("movies", "fixture", "movie", "popular", "Popular", listOf(
            media("short", "Unabomber"), media("long", "The Love Hypothesis")), false)
        val series = CatalogRow("series", "fixture", "series", "popular", "Popular", listOf(
            media("next", "Next shelf", "series")), false)
        compose.setContent {
            KeyboardInput {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    item { CatalogShelf(movies, "Fixture", "", {}, { _, _ -> }, null, {}) }
                    item { CatalogShelf(series, "Fixture", "", {}, { _, _ -> }, null, {}) }
                }
            }
        }
        val first = compose.onNodeWithContentDescription("Unabomber")
        first.performSemanticsAction(SemanticsActions.RequestFocus)
        first.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithContentDescription("The Love Hypothesis").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionLeft) }
        first.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithContentDescription("Next shelf").assertIsFocused().assertIsDisplayed()
    }

    @Test fun verticalKeysFromExploreCatalogLeaveTheShelf() {
        val firstRow = CatalogRow("first", "fixture", "movie", "first", "First", listOf(media("first", "First poster")), false)
        val secondRow = CatalogRow("second", "fixture", "series", "second", "Second", listOf(media("second", "Second poster", "series")), false)
        compose.setContent {
            KeyboardInput {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    item { CatalogShelf(firstRow, "Fixture", "", {}, { _, _ -> }, {}, {}) }
                    item { CatalogShelf(secondRow, "Fixture", "", {}, { _, _ -> }, {}, {}) }
                }
            }
        }
        val first = compose.onNodeWithContentDescription("Explore First Movies from Fixture")
        val second = compose.onNodeWithContentDescription("Explore Second Series from Fixture")
        first.performSemanticsAction(SemanticsActions.RequestFocus)
        first.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        second.assertIsFocused().assertIsDisplayed().performKeyInput { pressKey(Key.DirectionUp) }
        first.assertIsFocused().assertIsDisplayed()
    }

    @Test fun focusedFirstPosterKeepsItsLeftOutlineInsideTheShelf() {
        val row = CatalogRow("movies", "fixture", "movie", "popular", "Popular", listOf(
            media("first", "First title"), media("second", "Second title")), false)
        compose.setContent {
            KeyboardInput {
                LazyColumn(Modifier.fillMaxSize().background(CinemaBackground),
                    contentPadding = PaddingValues(24.dp)) {
                    item { CatalogShelf(row, "Fixture", "", {}, { _, _ -> }, null, {}) }
                }
            }
        }
        val first = compose.onNodeWithContentDescription("First title")
        first.performSemanticsAction(SemanticsActions.RequestFocus)
        first.assertIsFocused()
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
        val bounds = first.fetchSemanticsNode().boundsInRoot
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val y = bounds.center.y.roundToInt().coerceIn(0, pixels.height - 1)
        val left = bounds.left.roundToInt()
        // The focus target includes the space reserved for the ring. Its size is in dp, even on a 2x TV.
        val bleed = with(compose.density) { TvMetrics.focusBleed.roundToPx() }
        val visibleMintOutline = (left.coerceAtLeast(0)..(left + bleed).coerceAtMost(pixels.width - 1)).any { x ->
            val color = pixels[x, y]
            color.green > 0.75f && color.red in 0.3f..0.6f && color.blue in 0.6f..0.85f
        }
        assertTrue("The focused first poster must show its left mint outline; shelf clipping must not cut it off", visibleMintOutline)
    }

    @Test fun homePosterBottomOutlineRemainsVisibleAfterFocusScroll() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, scope)
        val movies = CatalogRow("movies", "fixture", "movie", "popular", "Popular",
            (1..8).map { media("movie-$it", "Card $it") }, false)
        val series = CatalogRow("series", "fixture", "series", "popular", "Popular",
            listOf(media("series-1", "Next shelf", "series")), false)
        try {
            compose.setContent {
                KeyboardInput {
                    Box(Modifier.requiredSize(724.dp, 484.dp).background(CinemaBackground).testTag("home-viewport")) {
                        HomeScreen(BrowseUiState(catalogRows = listOf(movies, series)), model, { _, _ -> }, onAddons = {})
                    }
                }
            }
            val hero = compose.onNodeWithText("More info")
            hero.performSemanticsAction(SemanticsActions.RequestFocus)
            hero.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
            assertFocusedPosterBottomOutlineVisible("Card 1")
            for (index in 1..3) {
                compose.onNodeWithContentDescription("Card $index").performKeyInput { pressKey(Key.DirectionRight) }
            }
            assertFocusedPosterBottomOutlineVisible("Card 4")
        } finally {
            scope.cancel()
        }
    }

    private fun assertFocusedPosterBottomOutlineVisible(name: String) {
        val card = compose.onNodeWithContentDescription(name).assertIsFocused().assertIsDisplayed()
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
        val bounds = card.fetchSemanticsNode().boundsInRoot
        val viewport = compose.onNodeWithTag("home-viewport").fetchSemanticsNode().boundsInRoot
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val x = bounds.center.x.roundToInt()
        val lowerEdge = minOf(bounds.bottom, viewport.bottom).roundToInt()
        val firstY = (lowerEdge - 24).coerceAtLeast(viewport.top.roundToInt())
        val lastY = (lowerEdge + 24).coerceAtMost(viewport.bottom.roundToInt() - 1).coerceAtMost(pixels.height - 1)
        val visibleBottomBorder = (firstY..lastY).any { y ->
            (x - 8..x + 8).all { column ->
                val color = pixels[column, y]
                color.green > 0.75f && color.red in 0.3f..0.6f && color.blue in 0.6f..0.85f
            }
        }
        assertTrue("$name's scaled bottom outline must remain visible inside the Home viewport after focus scrolling", visibleBottomBorder)
    }

    @Test fun sameNamedCatalogsIdentifyTheirMediaType() {
        compose.setContent {
            KeyboardInput {
                LazyColumn(Modifier.fillMaxSize()) {
                    item { CatalogShelf(CatalogRow("movies", "fixture", "movie", "popular", "Popular", emptyList(), false),
                        "Fixture", "", {}, { _, _ -> }, null, {}) }
                    item { CatalogShelf(CatalogRow("series", "fixture", "series", "popular", "Popular", emptyList(), false),
                        "Fixture", "", {}, { _, _ -> }, null, {}) }
                }
            }
        }
        compose.onNodeWithText("Popular Movies").assertIsDisplayed()
        compose.onNodeWithText("Popular Series").assertIsDisplayed()
    }

    @Test fun blankPosterTitleStillHasAnAccessibleName() {
        compose.setContent { KeyboardInput { MediaCard("  ", null, "Movie") {} } }
        compose.onNodeWithContentDescription("Untitled").assertExists().assertHasClickAction()
        compose.onNodeWithText("Untitled", useUnmergedTree = true).assertExists()
    }

    @Test fun requestedSearchEntryReturnsFromDeepResultsToTheQuery() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, scope)
        val rows = (0..11).map { index ->
            CatalogRow("result-$index", "fixture", "movie", "search-$index", "Results $index",
                listOf(media("result-$index", "Deep result $index")), false)
        }
        var requested by mutableStateOf(false)
        var consumed = false
        try {
            compose.setContent {
                KeyboardInput {
                    SearchScreen(BrowseUiState(query = "deep", searchRows = rows), model, { _, _ -> }, {},
                        entryFocusRequest = requested, onEntryFocusHandled = { consumed = true; requested = false })
                }
            }
            compose.onNode(hasScrollToNodeAction() and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .performScrollToNode(hasContentDescription("Deep result 11"))
            // The query is pinned above the results, so it stays on screen but must not hold focus.
            compose.onNodeWithTag("search-field").assertIsDisplayed().assertIsNotFocused()
            compose.runOnIdle { requested = true }
            compose.onNodeWithTag("search-field").assertIsDisplayed().assertIsFocused()
            compose.runOnIdle { assertTrue("Search must consume the explicit rail entry request", consumed && !requested) }
        } finally {
            scope.cancel()
        }
    }
}
