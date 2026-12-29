package app.kleer.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import app.kleer.core.CoreCommandResult
import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import app.kleer.desktop.Platform
import app.kleer.playback.PlaybackController
import app.kleer.player.PlayerScreen
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** A headless scene cannot host Swing. Loading and failure must work before a Mac video surface exists. */
@OptIn(ExperimentalTestApi::class)
class MacPlayerScreenTest {
    @Test fun loadingAndFailureStayInteractiveWithoutACanvas() {
        if (!Platform.mac) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = PlaybackController(scope, { error("Unexpected playback") }, { CoreCommandResult.Success })
        var cancelled = 0
        var choose = 0
        try {
            runDesktopComposeUiTest(width = 1280, height = 720) {
                setContent {
                    KleerTheme(television = true) {
                        PlayerScreen(controller, { choose++ }, television = true, title = "Test film",
                            onStopPlayback = { cancelled++ })
                    }
                }
                onNodeWithText("Test film").assertIsDisplayed()
                onNodeWithText("Cancel").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                onNodeWithText("Cancel").performMouseInput { click() }
                runOnUiThread {
                    assertEquals(2, cancelled)
                    controller.play(SelectedStream("movie", "tt1", StreamDescriptor("invalid", JsonObject(emptyMap())), 0))
                }
                onNodeWithText("Cancel").assertDoesNotExist()
                onNodeWithText("Choose another source").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                onNodeWithText("Back").performMouseInput { click() }
                runOnUiThread {
                    assertEquals(1, choose)
                    assertEquals(3, cancelled)
                    controller.stop()
                }
            }
        } finally { scope.cancel() }
    }
}
