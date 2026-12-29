@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Screen integration: async core snapshots deliberately outlive pane navigation.
 * Real JNI tests separately establish native storage failure/retry/ack semantics. */
class PersistenceSurfaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun dismissingLibraryActionFailureKeepsPersistentStorageWarning() {
        compose.setContent { KleerTheme(false) {
            PersistenceWarnings(listOf(
                CoreError(CoreOperation.LIBRARY, "command", CoreErrorCategory.UNAVAILABLE),
                CoreError(CoreOperation.STORAGE, "runtime-library", CoreErrorCategory.STORAGE)),
                app.kleer.playback.PlaybackState(), {}, {}, {})
        } }
        compose.onNodeWithText("Library change failed.", substring = true).assertExists()
        compose.onNodeWithText("Dismiss library error").performClick()
        compose.onNodeWithText("Library change failed.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Library and playback history could not be saved.").assertIsDisplayed()
    }
    @Test fun errorsAndRecoveryRemainVisibleAcrossAddonsLibraryDetailsAndSourcePicker() {
        val driver = Driver()
        val core = CoreFacade(driver)
        try {
            compose.setContent { KleerTheme(false) { BrowseShell(core, false, null, {}) } }
            compose.onNodeWithText("Addons", useUnmergedTree = true).performClick()
            driver.errors = """[{"operation":"STORAGE","category":"STORAGE","key":"profile"}]"""
            compose.waitUntil(5_000) { core.state.value.errors.any { it.requestKey == "runtime-profile" } }
            compose.onNodeWithText("Addon changes could not be saved.").assertIsDisplayed()
            compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)).assertExists()
            compose.onNodeWithText("Retry saving addons").performClick()
            compose.waitUntil(5_000) { driver.actions.any { it.contains("RetryProfilePersistence") } }
            // Accepted retry cannot erase a failure. Only a later matching core acknowledgement can.
            compose.onNodeWithText("Addon changes could not be saved.").assertIsDisplayed()
            driver.errors = "[]"
            compose.waitUntil(5_000) { core.state.value.errors.isEmpty() }
            awaitWarningGone("Addon changes could not be saved.")
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Back"))
            compose.onNodeWithText("Back").performClick()
            compose.onNodeWithText("Library", useUnmergedTree = true).performClick()
            driver.errors = """[{"operation":"STORAGE","category":"STORAGE","key":"library"}]"""
            compose.waitUntil(5_000) { core.state.value.errors.any { it.requestKey == "runtime-library" } }
            compose.onNodeWithText("Library and playback history could not be saved.").assertIsDisplayed()
            compose.onNodeWithText("Home", useUnmergedTree = true).performClick()
            compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("More info"))
            compose.onNodeWithText("More info").performClick()
            compose.onNodeWithText("Library and playback history could not be saved.").assertIsDisplayed()
            compose.onNodeWithText("Choose a source").performScrollTo().performClick()
            compose.onNodeWithText("Choose your source").assertExists()
            driver.errors = "[]"
            compose.waitUntil(5_000) { core.state.value.errors.isEmpty() }
            awaitWarningGone("Library and playback history could not be saved.")
            // Models a final-progress callback arriving after returning from Player to sources.
            driver.errors = """[{"operation":"STORAGE","category":"STORAGE","key":"library"}]"""
            compose.waitUntil(5_000) { core.state.value.errors.any { it.requestKey == "runtime-library" } }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Library and playback history could not be saved.").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Library and playback history could not be saved.").assertIsDisplayed()
            compose.onNodeWithText("Retry saving library").performClick()
            compose.waitUntil(5_000) { driver.actions.any { it.contains("RetryLibraryPersistence") } }
            compose.onNodeWithText("Library and playback history could not be saved.").assertIsDisplayed()
            driver.errors = "[]"
            compose.waitUntil(5_000) { core.state.value.errors.isEmpty() }
            awaitWarningGone("Library and playback history could not be saved.")
        } finally { core.close() }
    }
    private fun awaitWarningGone(message: String) {
        // The native snapshot reaches the main-thread ViewModel/Compose collector asynchronously.
        compose.waitUntil(5_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(message).assertDoesNotExist()
    }
    private class Driver : CoreDriver {
        @Volatile var errors = "[]"
        val revision = AtomicLong()
        val actions = CopyOnWriteArrayList<String>()
        override fun dispatch(field: String, action: JsonObject) { actions += action.toString(); revision.incrementAndGet() }
        override fun close() {}
        override fun snapshot() = """{
          "revision":${revision.get()},"runtimeErrors":$errors,
          "ctx":{"profile":{"addons":[{"transportUrl":"https://fixture.invalid/manifest.json","manifest":{"id":"fixture","name":"Fixture","types":["movie"],"catalogs":[{"id":"featured","type":"movie","name":"Featured"}]}}]}},
          "board":{"catalogs":[[{"request":{"base":"https://fixture.invalid/manifest.json","path":{"resource":"catalog","type":"movie","id":"featured","extra":[]}},"content":{"type":"Ready","content":[{"id":"opaque","type":"movie","name":"Unsaved title"}]}}]]},
          "metaDetails":{"selected":{"metaPath":{"id":"opaque","type":"movie"},"streamPath":{"id":"opaque","type":"movie"}},
            "metaItems":[{"content":{"type":"Ready","content":{"id":"opaque","type":"movie","name":"Unsaved title"}}}],
            "streams":[{"request":{"base":"https://fixture.invalid/manifest.json","path":{"resource":"stream","type":"movie","id":"opaque","extra":[]}},"content":{"type":"Ready","content":[{"name":"Fetched","url":"https://fixture.invalid/video"}]}}]}
        }"""
    }
}
