@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package app.kleer.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import app.kleer.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class DesktopHoverTest {
    private var time = 0L

    // Run input, snapshot notifications and drawing on the same thread, as in a desktop window.
    private fun inScene(reduced: Boolean = false, television: Boolean = true, content: @Composable () -> Unit,
        test: (ImageComposeScene) -> Unit) = runBlocking(Dispatchers.Swing) {
        ImageComposeScene(480, 440) {
            KleerTheme(television) {
                CompositionLocalProvider(LocalDesktopHover provides true, LocalMotion provides MotionSpec(reduced)) {
                    Box(Modifier.fillMaxSize().background(CinemaColors.Canvas)) { content() }
                }
            }
        }.use { scene ->
            scene.settle()
            test(scene)
        }
    }

    // Advance the scene clock through recomposition and animation, without sleeping or opening a window.
    private fun ImageComposeScene.settle() {
        repeat(6) { time += 100_000_000L; render(time).close() }
    }

    private fun ImageComposeScene.move(x: Int, y: Int) {
        sendPointerEvent(PointerEventType.Move, Offset(x.toFloat(), y.toFloat()), type = PointerType.Mouse)
        settle()
    }

    private fun ImageComposeScene.pixel(x: Int, y: Int) = render(time).use { image ->
        checkNotNull(image.peekPixels()).use { it.getColor(x, y) }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun mouseHighlightsOnlyLiveControlsAndEnterStillUsesKeyboardFocus() {
        val first = FocusRequester()
        val actions = mutableListOf<String>()
        inScene(content = {
            Column {
                CinemaButton("First", { actions += "First" }, Modifier.width(200.dp).focusRequester(first))
                CinemaButton("Second", { actions += "Second" }, Modifier.width(200.dp))
                CinemaButton("Disabled", {}, Modifier.width(200.dp), enabled = false)
            }
        }) { scene ->
            first.requestFocus()
            scene.settle()
            val normal = scene.pixel(20, 70)
            val disabled = scene.pixel(20, 115)
            scene.move(100, 70)
            assertNotEquals(normal, scene.pixel(20, 70))
            assertEquals(emptyList(), actions)
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            assertEquals(listOf("First"), actions)
            scene.move(100, 115)
            assertEquals(normal, scene.pixel(20, 70))
            assertEquals(disabled, scene.pixel(20, 115))
            scene.move(100, 70)
            scene.sendPointerEvent(PointerEventType.Press, Offset(100f, 70f), type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, Offset(100f, 70f), type = PointerType.Mouse)
            assertEquals(listOf("First", "Second"), actions)
        }
    }

    @Test fun fieldAndRowRespondToThePointerOnlyWhileAvailable() {
        for (tv in listOf(true, false)) {
            val busy = mutableStateOf(true)
            inScene(television = tv, content = {
                Column {
                    TvSafeTextField("", {}, "Search", showLabel = false)
                    CinemaListRow("Refresh", busy = busy.value, onClick = {})
                }
            }) { scene ->
                val field = scene.pixel(300, 25)
                val row = scene.pixel(300, 85)
                scene.move(300, 25)
                assertNotEquals(field, scene.pixel(300, 25))
                scene.move(300, 85)
                assertEquals(field, scene.pixel(300, 25))
                assertEquals(row, scene.pixel(300, 85))
                busy.value = false
                scene.settle()
                assertNotEquals(row, scene.pixel(300, 85))
                scene.move(300, 200)
                assertEquals(row, scene.pixel(300, 85))
            }
        }
    }

    @Test fun hoveringArtworkHighlightsTheCardUnderTheMouseWithoutFocusingIt() {
        for (reduced in listOf(false, true)) {
            var focused = false
            inScene(reduced, content = {
                Row {
                    PosterCard("Poster", null, {}, width = 120.dp, onFocus = { focused = it })
                    BackdropCard("Backdrop", null, {}, onFocus = { focused = it })
                }
            }) { scene ->
                val poster = scene.pixel(40, 40)
                val backdrop = scene.pixel(180, 40)
                val outside = scene.pixel(12, 90)
                scene.move(50, 60)
                assertNotEquals(poster, scene.pixel(40, 40))
                assertEquals(reduced, outside == scene.pixel(12, 90), "Only lift the artwork when motion is enabled")
                assertFalse(focused)
                scene.move(200, 60)
                assertEquals(poster, scene.pixel(40, 40))
                assertNotEquals(backdrop, scene.pixel(180, 40))
                assertFalse(focused)
                scene.move(450, 300)
                assertEquals(backdrop, scene.pixel(180, 40))
            }
        }
    }

    @Test fun railShowsLabelsUntilTheMouseLeavesWithoutNavigating() {
        var width = 0
        val requesters = RailItems.associate { it.name to FocusRequester() }
        inScene(content = {
            TvRail("Home", requesters, { error("Hover selected $it") }, onPreviewKey = { _, _ -> false },
                onFocusWithin = { assertFalse(it) }, modifier = Modifier.onSizeChanged { width = it.width })
        }) { scene ->
            val collapsed = TvRailCollapsed.value.toInt()
            assertEquals(collapsed, width)
            scene.move(50, 120)
            assertEquals(TvRailExpanded.value.toInt(), width)
            scene.move(175, 175)
            assertEquals(TvRailExpanded.value.toInt(), width)
            scene.move(400, 175)
            assertEquals(collapsed, width)
        }
    }
}
