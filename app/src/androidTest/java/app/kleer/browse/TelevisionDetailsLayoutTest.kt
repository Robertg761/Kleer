package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import app.kleer.core.*
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
class TelevisionDetailsLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private fun model() = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, scope)

    @After fun cancelScope() = scope.cancel()

    private fun film(type: String = "movie", videos: List<VideoInfo> = emptyList(), name: String = "The Film") = MediaItem(
        "film", type, name, poster = "https://example.test/poster.jpg",
        description = "A traveler returns to her hometown and discovers a different story behind every doorway.",
        videos = videos, payload = buildJsonObject {
            put("background", "https://example.test/backdrop.jpg")
            put("releaseInfo", "2026")
            put("runtime", "120 min")
        }
    )

    @Composable private fun TelevisionViewport(content: @Composable () -> Unit) {
        val input = LocalInputModeManager.current
        LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
        KleerTheme(true) {
            // Exercise a compact viewport as well as the physical TV's larger full-screen detail pane.
            Box(Modifier.requiredSize(724.dp, 484.dp).testTag("details-viewport")) { content() }
        }
    }

    private fun assertFullyVisible(description: String) {
        val action = compose.onNodeWithContentDescription(description).assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val viewport = compose.onNodeWithTag("details-viewport").getUnclippedBoundsInRoot()
        assertTrue("$description must fit horizontally in the TV viewport", action.left >= viewport.left && action.right <= viewport.right)
        assertTrue("$description at $action must fit vertically in $viewport", action.top >= viewport.top && action.bottom <= viewport.bottom)
    }

    @Test fun movieEntryShowsArtworkMetadataAndFocusedPrimaryActionWithoutScrolling() {
        val model = model()
        compose.setContent { TelevisionViewport {
            DetailScreen(BrowseUiState(metaId = "film", details = film()), model, {}, onStreams = { _, _ -> })
        } }

        assertFullyVisible("Play The Film")
        compose.onNodeWithContentDescription("Play The Film").assertIsFocused()
        assertFullyVisible("Choose source for The Film")
        compose.onNodeWithText("The Film").assertIsDisplayed()
        compose.onNodeWithText("Back").assertIsDisplayed()
    }

    @Test fun resumedTitleShowsResumeAndAlternativeActionsOnEntry() {
        val model = model()
        val title = "The Traveler Who Returned to the Town Beyond the Mountains"
        val entry = LibraryEntry("film", "movie", title, null, true, true, "film", 60_000, 120_000)
        compose.setContent { TelevisionViewport {
            DetailScreen(BrowseUiState(metaId = "film", details = film(name = title), library = listOf(entry)), model, {},
                onQuickPlay = { _, _, _ -> }, onStreams = { _, _ -> })
        } }

        assertFullyVisible("Resume $title")
        assertFullyVisible("More actions for $title")
        compose.onNodeWithContentDescription("Resume $title").assertIsFocused()
        compose.onNodeWithText("Back").assertIsDisplayed()
        // Start over and Choose source are under More on a TV (issue #34).
        compose.onNodeWithContentDescription("More actions for $title").performClick()
        compose.onNodeWithContentDescription("Start $title over").assertIsDisplayed()
        compose.onNodeWithContentDescription("Choose source for $title").assertIsDisplayed()
    }

    @Test fun metadataArrivalFocusesTheNewPrimaryAction() {
        val model = model()
        var state by mutableStateOf(BrowseUiState(metaId = "film", detailsLoading = true))
        compose.setContent { TelevisionViewport {
            DetailScreen(state, model, {}, onStreams = { _, _ -> })
        } }
        compose.onNodeWithText("Loading details…").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(details = film(), detailsLoading = false) }

        assertFullyVisible("Play The Film")
        compose.onNodeWithContentDescription("Play The Film").assertIsFocused()
        assertFullyVisible("Choose source for The Film")
    }

    @Test fun unstartedSeriesOffersEpisodeChoiceOnEntryAndFocusesItsFirstEpisode() {
        val model = model()
        val series = film("series", listOf(
            VideoInfo("episode-1", "First chapter", 1, 1, null),
            VideoInfo("episode-2", "Second chapter", 1, 2, null)
        ))
        var selectedVideo: String? = null
        compose.setContent { TelevisionViewport {
            DetailScreen(BrowseUiState(metaId = "film", details = series), model, {},
                onStreams = { _, video -> selectedVideo = video })
        } }

        assertFullyVisible("Choose an episode of The Film")
        compose.onNodeWithContentDescription("Choose an episode of The Film")
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithContentDescription("Play The Film, S1 · E1 · First chapter")
            .assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals("episode-1", selectedVideo) }
    }

    @Test fun returningFromSourcesRestoresTheAlternativeActionInsteadOfResettingToResume() {
        val model = model()
        val entry = LibraryEntry("film", "movie", "The Film", null, true, false, "film", 60_000, 120_000)
        var pane by mutableStateOf("details")
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            TelevisionViewport {
                if (pane == "details") holder.SaveableStateProvider("details") {
                    DetailScreen(BrowseUiState(metaId = "film", details = film(), library = listOf(entry)), model, {},
                        onQuickPlay = { _, _, _ -> pane = "sources" }, onStreams = { _, _ -> pane = "sources" })
                } else holder.SaveableStateProvider("sources") {
                    StreamPickerScreen(BrowseUiState(details = film(), videoId = "film"), model,
                        { pane = "details" }, {})
                }
            }
        }

        // Start over is under More on a TV (issue #34); Back from the sources returns to More, not to Resume.
        compose.onNodeWithContentDescription("More actions for The Film")
            .performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithContentDescription("More actions for The Film").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithContentDescription("Start The Film over").performClick()
        compose.runOnIdle { assertEquals("sources", pane) }
        compose.onNodeWithText("Back to details").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals("details", pane) }
        assertFullyVisible("More actions for The Film")
        compose.onNodeWithContentDescription("More actions for The Film").assertIsFocused()
    }

    @Test fun changingSeasonKeepsChosenChipAndItsEpisodesVisible() {
        val model = model()
        val series = film("series", (1..2).flatMap { season -> (1..8).map { episode ->
            VideoInfo("$season:$episode", "Chapter $episode", season, episode, null)
        } })
        compose.setContent { TelevisionViewport {
            DetailScreen(BrowseUiState(metaId = "film", details = series), model, {}, onStreams = { _, _ -> })
        } }

        compose.onNodeWithContentDescription("Choose an episode of The Film")
            .performKeyInput { pressKey(Key.DirectionCenter) }
        moveFromFirstEpisodeToSeason(2)
        val before = compose.onNodeWithText("Season 2").fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithText("Season 2").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }

        compose.onNodeWithText("Season 2").assertIsFocused().assertIsDisplayed().assertIsSelected()
        assertEquals(before, compose.onNodeWithText("Season 2").fetchSemanticsNode().boundsInRoot.top, 1f)
        compose.onNodeWithContentDescription("Play The Film, S2 · E1 · Chapter 1").assertIsDisplayed()
        compose.onNodeWithText("Season 2").performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithContentDescription("Play The Film, S2 · E1 · Chapter 1").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithText("Season 2").assertIsFocused()
    }

    @Test fun choosingSeasonContainingFocusedEpisodeKeepsSeasonChipVisible() {
        val model = model()
        val series = film("series", (1..2).flatMap { season -> (1..8).map { episode ->
            VideoInfo("$season:$episode", "Chapter $episode", season, episode, null)
        } })
        compose.setContent { TelevisionViewport {
            DetailScreen(BrowseUiState(metaId = "film", details = series), model, {}, onStreams = { _, _ -> })
        } }

        compose.onNodeWithContentDescription("Choose an episode of The Film")
            .performKeyInput { pressKey(Key.DirectionCenter) }
        moveFromFirstEpisodeToSeason(1)
        compose.onNodeWithText("Season 1").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }

        compose.onNodeWithText("Season 1").assertIsFocused().assertIsDisplayed().assertIsSelected()
        compose.onNodeWithContentDescription("Play The Film, S1 · E1 · Chapter 1").assertIsDisplayed()
    }

    private fun moveFromFirstEpisodeToSeason(season: Int) {
        // Entering the row always lands on the selected chip. Move across with the remote.
        compose.onNodeWithContentDescription("Play The Film, S1 · E1 · Chapter 1").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithText("All seasons").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        if (season == 2) compose.onNodeWithText("Season 1").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
    }

    private fun seriesWithSeasons() = film("series", (1..2).flatMap { season -> (1..8).map { episode ->
        VideoInfo("$season:$episode", "Chapter $episode", season, episode, null)
    } })

    private fun statefulSeriesModel(series: MediaItem, initialEntry: LibraryEntry? = null): Pair<BrowseViewModel, MutableStateFlow<CoreSnapshot>> {
        val source = MutableStateFlow(CoreSnapshot(details = series, selectedMetaId = "film", library = listOfNotNull(initialEntry)))
        val model = BrowseViewModel(source, { command ->
            val previous = source.value.library.firstOrNull()
                ?: LibraryEntry("film", "series", "The Film", null, false, false, null, 0, 0)
            val updated = when (command) {
                is CoreCommand.SetLibraryMembership -> previous.copy(inLibrary = command.inLibrary)
                is CoreCommand.SetWatched -> previous.copy(watched = command.watched)
                is CoreCommand.ClearProgress -> previous.copy(positionMs = 0)
                else -> null
            }
            if (updated != null) source.value = CoreSnapshot(details = series, selectedMetaId = "film", library = listOf(updated))
        }, scope, SavedStateHandle(mapOf("browse.type" to "series", "browse.meta" to "film")))
        return model to source
    }

    private fun enterSeasonThenFocusHeroAction(description: String) {
        compose.onNodeWithContentDescription("Choose an episode of The Film")
            .performKeyInput { pressKey(Key.DirectionCenter) }
        moveFromFirstEpisodeToSeason(2)
        compose.onNodeWithText("Season 2").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("Season 2").assertIsFocused().assertIsDisplayed()
        scrollDetailsTo(hasContentDescription(description))
        compose.onNodeWithContentDescription(description).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithContentDescription(description).assertIsFocused().assertIsDisplayed()
    }

    private fun scrollDetailsTo(matcher: SemanticsMatcher) {
        compose.onNode(hasScrollToNodeAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToNode(matcher)
    }

    @Test fun savingSeriesAfterSeasonNavigationKeepsLibraryActionVisibleAndFocused() {
        val (model, _) = statefulSeriesModel(seriesWithSeasons())
        compose.setContent { TelevisionViewport {
            val state by model.state.collectAsState()
            DetailScreen(state, model, {}, onStreams = { _, _ -> })
        } }
        enterSeasonThenFocusHeroAction("Save The Film to library")
        compose.onNodeWithContentDescription("Save The Film to library").performKeyInput { pressKey(Key.DirectionCenter) }

        compose.onNodeWithContentDescription("Remove The Film from library").assertIsFocused().assertIsDisplayed()
        assertFullyVisible("Remove The Film from library")
        compose.runOnIdle { assertTrue(model.state.value.library.single().inLibrary) }
    }

    @Test fun markingSeriesWatchedAfterSeasonNavigationKeepsWatchedActionVisibleAndFocused() {
        val (model, _) = statefulSeriesModel(seriesWithSeasons())
        compose.setContent { TelevisionViewport {
            val state by model.state.collectAsState()
            DetailScreen(state, model, {}, onStreams = { _, _ -> })
        } }
        enterSeasonThenFocusHeroAction("Mark The Film watched")
        compose.onNodeWithContentDescription("Mark The Film watched").performKeyInput { pressKey(Key.DirectionCenter) }

        compose.mainClock.advanceTimeBy(500)
        val undo = compose.onNodeWithContentDescription("Undo marking The Film watched").assertIsDisplayed().assertIsFocused()
        val viewport = compose.onNodeWithTag("details-viewport").getUnclippedBoundsInRoot()
        assertTrue(undo.getUnclippedBoundsInRoot().bottom < viewport.top + (viewport.bottom - viewport.top) / 2)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("Mark The Film unwatched").assertIsFocused().assertIsDisplayed()
        assertFullyVisible("Mark The Film unwatched")
        compose.runOnIdle { assertTrue(model.state.value.library.single().watched) }
    }

    @Test fun progressArrivalAfterSeasonNavigationKeepsFocusedLibraryActionVisible() {
        val series = seriesWithSeasons()
        val (model, source) = statefulSeriesModel(series)
        compose.setContent { TelevisionViewport {
            val state by model.state.collectAsState()
            DetailScreen(state, model, {}, onStreams = { _, _ -> })
        } }
        enterSeasonThenFocusHeroAction("Save The Film to library")
        compose.runOnIdle {
            source.value = CoreSnapshot(details = series, selectedMetaId = "film", library = listOf(
                LibraryEntry("film", "series", "The Film", null, false, false, "2:1", 60_000, 120_000)))
        }

        compose.onNodeWithContentDescription("Save The Film to library").assertIsFocused().assertIsDisplayed()
        assertFullyVisible("Save The Film to library")
        compose.onNodeWithContentDescription("Resume The Film").assertIsDisplayed()
    }

    @Test fun progressSyncReplacesTheFocusedChooseSourceButtonWithResume() {
        val model = model()
        val title = film()
        var library by mutableStateOf(emptyList<LibraryEntry>())
        compose.setContent { TelevisionViewport {
            DetailScreen(BrowseUiState(metaId = "film", details = title, library = library), model, {}, onStreams = { _, _ -> })
        } }
        compose.onNodeWithContentDescription("Play The Film").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithContentDescription("Choose source for The Film").assertIsFocused()
        compose.runOnIdle {
            library = listOf(LibraryEntry("film", "movie", "The Film", null, true, false, "film", 60_000, 120_000))
        }
        compose.onNodeWithContentDescription("Resume The Film").assertIsFocused().assertIsDisplayed()
    }

    @Test fun clearingAndRestoringProgressAfterSeasonNavigationKeepsFocusOnAPrimaryAction() {
        val series = seriesWithSeasons()
        val entry = LibraryEntry("film", "series", "The Film", null, false, false, "2:1", 60_000, 120_000)
        val (model, _) = statefulSeriesModel(series, entry)
        compose.setContent { TelevisionViewport {
            val state by model.state.collectAsState()
            DetailScreen(state, model, {}, onStreams = { _, _ -> })
        } }
        scrollDetailsTo(hasText("Season 2"))
        compose.onNodeWithText("Season 2").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Season 2").performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText("Season 2").assertIsFocused().assertIsDisplayed()
        // Remove from Continue Watching is under More on a TV (issue #34).
        scrollDetailsTo(hasContentDescription("More actions for The Film"))
        compose.onNodeWithContentDescription("More actions for The Film").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithContentDescription("More actions for The Film").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithContentDescription("Remove The Film from Continue Watching").performClick()

        compose.onNodeWithContentDescription("Choose an episode of The Film").assertIsFocused().assertIsDisplayed()
        assertFullyVisible("Choose an episode of The Film")
        compose.onNodeWithContentDescription("Resume The Film").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0L, model.state.value.library.single().positionMs) }
        compose.runOnIdle { model.undoClearProgress() }
        compose.onNodeWithContentDescription("Resume The Film").assertIsFocused().assertIsDisplayed()
        assertFullyVisible("Resume The Film")
        compose.runOnIdle { assertEquals(entry.positionMs, model.state.value.library.single().positionMs) }
    }
}
