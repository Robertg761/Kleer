package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.kleer.core.*
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertTrue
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
            KleerTheme(false) {
                Box(Modifier.width(240.dp).height(600.dp)) {
                    DetailScreen(BrowseUiState(details = media), model, {}, onStreams = { _, _ -> })
                }
            }
        }
        compose.onNodeWithText("Read more").assertExists().performClick()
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
        compose.onNodeWithContentDescription("Mark The Film watched").assertExists()
        compose.onNodeWithContentDescription("More actions for The Film").performClick()
        compose.onNodeWithContentDescription("Remove The Film from library").assertExists()
    }

    @Test fun emptySourcePickerOffersProviderSetupAndRefresh() {
        val model = model()
        var setup = false
        val media = MediaItem("film", "movie", "The Film", payload = buildJsonObject {})
        compose.setContent {
            KleerTheme(false) {
                StreamPickerScreen(BrowseUiState(details = media, metaId = "film", videoId = "film",
                    streamsLoading = false), model, {}, {}, onSetupProvider = { setup = true })
            }
        }
        compose.onNodeWithText("Set up a stream provider").performClick()
        assertTrue(setup)
        compose.onNodeWithText("Refresh sources").assertExists()
    }
}
