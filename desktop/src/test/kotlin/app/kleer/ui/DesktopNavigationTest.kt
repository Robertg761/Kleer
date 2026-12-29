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
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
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

    @Test fun arrowsBackSectionSwitchesAndSettingsDialog() {
        val owner = Owner()
        CoreFacade(Catalog()).use { core ->
            runDesktopComposeUiTest(width = 1280, height = 720) {
                runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
                setContent {
                    CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides owner,
                        LocalDesktopHover provides true) {
                        KleerTheme(television = true) { TvShell(core, null, {}) }
                    }
                }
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
                runOnUiThread {
                    owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                    owner.viewModelStore.clear()
                    KeyRepeat.reset()
                }
            }
        }
    }
}
