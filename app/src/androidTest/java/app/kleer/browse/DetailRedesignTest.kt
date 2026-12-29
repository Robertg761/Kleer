package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DetailRedesignTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun model() = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    @Test fun loadingShowsSkeletonStatusWithoutRetryAndFailureOffersRetry() {
        val model = model()
        compose.setContent { KleerTheme(false) {
            DetailScreen(BrowseUiState(metaId = "film", detailsLoading = true), model, {}, onStreams = { _, _ -> })
        } }
        compose.onNodeWithText("Loading details…").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Back").assertIsDisplayed()
    }

    @Test fun explicitMetadataFailureOffersRetryImmediately() {
        val model = model()
        compose.setContent { KleerTheme(false) {
            DetailScreen(BrowseUiState(metaId = "film", detailsLoading = false,
                errors = listOf(CoreError(CoreOperation.DETAILS, "film", CoreErrorCategory.NETWORK))), model, {}, onStreams = { _, _ -> })
        } }
        compose.onNodeWithText("Loading details…").assertDoesNotExist()
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test fun settledLoadWithoutErrorHoldsSkeletonUntilGraceExpires() {
        val model = model()
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) {
            DetailScreen(BrowseUiState(metaId = "film", detailsLoading = false), model, {}, onStreams = { _, _ -> })
        } }
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Loading details…").assertExists()
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithText("Try again").assertExists()
    }

    @Test fun richMetadataFromCoreLinksRendersGenresCastAndSimilarTitles() {
        val model = model()
        val links = buildJsonArray {
            add(buildJsonObject { put("name", "8.8"); put("category", "imdb"); put("url", "https://imdb.com/title/tt1") })
            add(buildJsonObject { put("name", "Sci-Fi"); put("category", "Genres"); put("url", "stremio:///x") })
            add(buildJsonObject { put("name", "Thriller"); put("category", "Genres"); put("url", "stremio:///y") })
            add(buildJsonObject { put("name", "Leonardo DiCaprio"); put("category", "Cast"); put("url", "stremio:///z") })
            add(buildJsonObject { put("name", "Christopher Nolan"); put("category", "Directors"); put("url", "stremio:///d") })
        }
        val media = MediaItem("film", "movie", "The Film", description = "A plot.", payload = buildJsonObject {
            put("releaseInfo", "2010"); put("runtime", "148 min"); put("links", links)
        })
        fun item(id: String, genre: String) = MediaItem(id, "movie", "Other $id", payload = buildJsonObject {
            put("links", buildJsonArray { add(buildJsonObject { put("name", genre); put("category", "Genres"); put("url", "stremio:///g") }) })
        })
        val row = CatalogRow("r", "a", "movie", "top", "Top", listOf(media, item("same", "Sci-Fi"), item("different", "Western")), false)
        var opened: Pair<String, String>? = null
        compose.setContent { KleerTheme(false) {
            DetailScreen(BrowseUiState(metaId = "film", details = media, catalogRows = listOf(row)), model, {},
                onStreams = { _, _ -> }, onOpenTitle = { type, id -> opened = type to id })
        } }
        compose.onNodeWithContentDescription("Rated 8.8 out of 10", substring = true).assertExists()
        compose.onNodeWithContentDescription("Sci-Fi, Thriller", substring = true).assertExists()
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("Leonardo DiCaprio"))
        compose.onNodeWithText("Leonardo DiCaprio").assertExists()
        compose.onNodeWithText("Christopher Nolan").assertExists()
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("More like this"))
        compose.onNodeWithContentDescription("Other different").assertDoesNotExist()
        compose.onNodeWithContentDescription("Other same").performClick()
        compose.runOnIdle { assertEquals("movie" to "same", opened) }
    }

    @Test fun seriesPrimaryPlaysFirstEpisodeAndMarkWatchedOffersUndo() {
        val source = MutableStateFlow(CoreSnapshot())
        val commands = mutableListOf<CoreCommand>()
        val model = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
        val videos = listOf(VideoInfo("s1e2", "Two", 1, 2, null), VideoInfo("s1e1", "One", 1, 1, null))
        val media = MediaItem("show", "series", "The Show", videos = videos, payload = buildJsonObject {})
        var streams: Pair<String, String>? = null
        compose.setContent { KleerTheme(false) {
            DetailScreen(BrowseUiState(metaId = "show", details = media), model, {}, onStreams = { type, id -> streams = type to id })
        } }
        compose.onNodeWithText("Play S1 · E1").performClick()
        compose.runOnIdle { assertEquals("series" to "s1e1", streams) }
        compose.onNodeWithContentDescription("More actions for The Show").performClick()
        compose.onNodeWithText("Mark watched").performClick()
        compose.onNodeWithText("Marked as watched").assertIsDisplayed()
        compose.onNodeWithText("Undo").performClick()
        compose.runOnIdle {
            val watched = commands.filterIsInstance<CoreCommand.SetWatched>().map { it.watched }
            assertEquals(listOf(true, false), watched)
        }
    }

    @Test fun specialsAreLabelledAndSortedAfterRegularSeasons() {
        val model = model()
        val videos = listOf(VideoInfo("s0e1", "Inside the episode", 0, 1, null), VideoInfo("s1e1", "Pilot", 1, 1, "2019-03-02T00:00:00.000Z",
            overview = "A first day on the job goes sideways."), VideoInfo("s2e1", "Return", 2, 1, null))
        val media = MediaItem("show", "series", "The Show", videos = videos, payload = buildJsonObject { put("releaseInfo", "2019") })
        compose.setContent { KleerTheme(false) {
            DetailScreen(BrowseUiState(metaId = "show", details = media), model, {}, onStreams = { _, _ -> })
        } }
        compose.onNodeWithText("Season 0").assertDoesNotExist()
        compose.onNodeWithText("Specials").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Season 1").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Play The Show, S1 · E1 · Pilot").assertExists()
        compose.onNodeWithContentDescription("Play The Show, S0 · E1 · Inside the episode").assertDoesNotExist()
    }

    @Test fun pickerRanksOneBestMatchAndCollapsesUnavailableProviders() {
        val model = model()
        val media = MediaItem("film", "movie", "The Film", payload = buildJsonObject {})
        val slow = StreamDescriptor("a", buildJsonObject { put("name", "Slow 720p"); put("infoHash", "0123456789012345678901234567890123456789") })
        val fast = StreamDescriptor("b", buildJsonObject { put("name", "[RD+] Fast\n2160p HDR"); put("url", "https://example.test/fast") })
        val notice = StreamDescriptor("c", buildJsonObject { put("name", "Configuration notice") })
        compose.setContent { KleerTheme(false) {
            StreamPickerScreen(BrowseUiState(details = media, videoId = "film", streams = listOf(
                StreamGroup("a", "film", "movie", listOf(slow), false), StreamGroup("b", "film", "movie", listOf(fast), false),
                StreamGroup("c", "film", "movie", listOf(notice), false))), model, {}, {})
        } }
        compose.onNodeWithText("Choose your source").assertIsDisplayed()
        compose.onNodeWithText("Play best match").assertIsDisplayed()
        compose.onNodeWithText("1 addon unavailable").assertExists()
        compose.onNodeWithText("Configuration notice").assertDoesNotExist()
        compose.onNodeWithText("Refresh sources").assertExists()
    }
}
