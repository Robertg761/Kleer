package app.kleer.ui

import androidx.activity.compose.BackDispatcher
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import app.kleer.core.CoreDriver
import app.kleer.core.CoreFacade
import app.kleer.desktop.input.KeyRepeat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Exercise the desktop layout, including its separate dialog focus root, without a Window or a network. */
@OptIn(ExperimentalTestApi::class)
class DesktopNavigationTest {
    private class Owner : LifecycleOwner, ViewModelStoreOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
        override val viewModelStore = ViewModelStore()
    }

    private class Catalog : CoreDriver {
        override fun snapshot() = """
            {"ctx":{"profile":{"addons":[{"transportUrl":"https://fixture.invalid/manifest.json",
              "manifest":{"name":"Fixture","id":"fixture","types":["movie"],
              "catalogs":[{"name":"Movies","type":"movie","id":"popular"}]}}]}},
             "board":{"catalogs":[[{"request":{"base":"https://fixture.invalid/manifest.json",
              "path":{"type":"movie","id":"popular"}},"content":{"type":"Ready","content":[
              {"id":"first","type":"movie","name":"First film"},{"id":"second","type":"movie","name":"Second film"}
            ]}}]]}}
        """.trimIndent()
        override fun revision() = 0L
        override fun dispatch(field: String, action: JsonObject) = Unit
        override fun close() = Unit
    }

    /** A series with progress in season two. Only a request for sources sets streamPath. */
    private class Watching : CoreDriver {
        @Volatile private var selected = JsonObject(emptyMap())
        override fun snapshot() = """
            {"library":{"items":{
             "film":{"_id":"film","type":"movie","name":"South","state":{"timeOffset":60000,"duration":600000}},
             "show":{"_id":"show","type":"series","name":"North",
              "state":{"video_id":"show:2:2","timeOffset":90000,"duration":600000}}}},
             "metaDetails":{"selected":$selected,"metaItems":[{"content":{"type":"Ready","content":{
              "type":"series","id":"show","name":"North","videos":[
                {"id":"show:1:1","season":1,"episode":1,"title":"One"},
                {"id":"show:2:1","season":2,"episode":1,"title":"Two"},
                {"id":"show:2:2","season":2,"episode":2,"title":"Three"}
              ]}}}]}}
        """.trimIndent()
        override fun dispatch(field: String, action: JsonObject) {
            if (field == "MetaDetails") selected = action["args"]?.jsonObject?.get("args")?.jsonObject ?: JsonObject(emptyMap())
        }
        override fun close() = Unit
    }

    private fun withShell(driver: CoreDriver, test: ComposeUiTest.(CoreFacade) -> Unit) {
        val owner = Owner()
        CoreFacade(driver).use { core ->
            runDesktopComposeUiTest(width = 1280, height = 720) {
                runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
                setContent {
                    CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides owner,
                        LocalDesktopHover provides true) {
                        KleerTheme(television = true) { TvShell(core, null, {}) }
                    }
                }
                try { test(core) } finally {
                    runOnUiThread {
                        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                        owner.viewModelStore.clear()
                        KeyRepeat.reset()
                        // As in TvShellDriver, don't let the next shell send Stop to this test's closed core.
                        val runtime = app.kleer.playback.PlaybackRuntime
                        runtime.javaClass.getDeclaredField("owner").apply { isAccessible = true }.set(runtime, null)
                    }
                }
            }
        }
    }

    @Test fun mouseAndKeyboardOpenEpisodesWhileTheCenterStillResumes() = withShell(Watching()) { core ->
        // The billboard can have a Resume button for the same title.
        val card = hasContentDescription("Resume North") and hasText("North")
        fun checkEpisodesAndGoBack() {
            mainClock.advanceTimeBy(500)
            onNodeWithText("Season 2").assertIsSelected().assertIsDisplayed()
            onNodeWithContentDescription("Play North, S2 · E1 · Two").assertIsFocused()
            assertEquals("show", core.state.value.selectedMetaId)
            assertNull(core.state.value.selectedVideoId)
            runOnUiThread { assertTrue(BackDispatcher.dispatch()) }
            mainClock.advanceTimeBy(500)
            onNode(card).assertIsFocused()
        }
        mainClock.advanceTimeBy(500)
        onNode(hasContentDescription("Resume South") and hasText("South")).assertIsDisplayed()
        onNodeWithContentDescription("Choose an episode of South").assertDoesNotExist()
        onNodeWithContentDescription("Choose an episode of North").assertIsDisplayed().performMouseInput { click() }
        checkEpisodesAndGoBack()
        onNode(card).performKeyInput { pressKey(Key.I) }
        checkEpisodesAndGoBack()
        // The shared TV menu has its own focus root. Exercise it entirely with keys.
        onNode(card).performKeyInput { pressKey(Key.Menu) }
        onNodeWithContentDescription("Continue watching North").assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("Choose an episode").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        checkEpisodesAndGoBack()
        onNode(card).performMouseInput { click(center) }
        waitForIdle()
        // Source selection runs on the core's dispatcher, independently of the Compose clock.
        val target = runBlocking { withTimeout(5_000) { core.state.first { it.selectedVideoId != null } } }
        assertEquals("show:2:2", target.selectedVideoId)
    }

    @Test fun arrowsBackSectionSwitchesAndSettingsDialog() = withShell(Catalog()) {
        fun key(key: Key) = onNode(isFocused()).performKeyInput { pressKey(key) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("More info") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        key(Key.DirectionDown)
        onNode(isFocused()).assertContentDescriptionEquals("First film")
        key(Key.DirectionRight)
        onNode(isFocused()).assertContentDescriptionEquals("Second film")
        runOnUiThread { assertTrue(BackDispatcher.dispatch()) }
        mainClock.advanceTimeBy(500)
        onNodeWithText("Home").assertIsFocused()
        onNodeWithText("Library").performClick()
        onNodeWithText("Browse Home").assertIsFocused()
        key(Key.Enter)
        onNodeWithText("More info").assertExists()
        onNodeWithText("Search").performClick()
        onNodeWithContentDescription("Search movies and series").assertIsFocused().performTextInput("ab")
        key(Key.DirectionLeft)
        onNode(isFocused()).performTextInput("x")
        onNode(isFocused()).assertTextContains("axb")
        onNodeWithText("Settings").performClick()
        onNodeWithText("Playback defaults").performClick()
        onNodeWithText("Playback speed").performClick()
        // The launching button also keeps focus in the underlying window.
        onNode(isSelected() and isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithText("1.25×").assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        onNode(isSelected() and isFocused()).assertTextEquals("1×")
    }
}
