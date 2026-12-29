package app.kleer.desktop

import android.content.Context
import androidx.activity.compose.BackDispatcher
import androidx.compose.runtime.*
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.kleer.StartupScreen
import app.kleer.addons.AddonRuntime
import app.kleer.core.CoreFacade
import app.kleer.desktop.input.KeyRepeat
import app.kleer.imports.ImportInput
import app.kleer.player.PlaybackSettingsRuntime
import app.kleer.player.PlayerPresence
import app.kleer.playback.PlaybackRuntime
import app.kleer.update.AppUpdater
import app.kleer.ui.KleerTheme
import app.kleer.ui.LocalDesktopHover
import app.kleer.ui.PhoneShell
import app.kleer.ui.TvShell
import java.awt.AWTEvent
import java.awt.Color
import java.awt.Container
import java.awt.Toolkit
import java.awt.event.MouseEvent
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skiko.SkiaLayer

/**
 * Kleer for desktop. The television layout (remote-style focus, big-screen artwork) is the default and is
 * driven by the keyboard (arrows, Enter, Escape) or the mouse; KLEER_LAYOUT=phone selects the phone layout.
 *
 * Arguments: a stremio:// or https:// addon manifest link, a magnet: link, or a .torrent file path.
 */
fun main(args: Array<String>) {
    System.setProperty("kleer.version", System.getProperty("kleer.version") ?: "0.1.0")
    DesktopNative.prepareTorrent() // Before anything touches AWT (see there).
    // Open the same retryable core KleerApp awaits, in parallel with window and font setup.
    AddonRuntime.core(Context.application)
    if (Platform.linux) runCatching { // X11 window class "kleer" instead of the main class name.
        val toolkit = Toolkit.getDefaultToolkit()
        toolkit.javaClass.getDeclaredField("awtAppClassName").apply { isAccessible = true }.set(toolkit, "kleer")
    }
    val television = System.getenv("KLEER_LAYOUT") != "phone"
    val incoming = args.firstOrNull()?.let(::classifyArgument)
    // The mouse's Back button is Android's Back.
    Toolkit.getDefaultToolkit().addAWTEventListener({ event ->
        if (event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED && event.button == 4) BackDispatcher.dispatch()
    }, AWTEvent.MOUSE_EVENT_MASK)

    application(exitProcessOnExit = true) {
        val closing = rememberCoroutineScope()
        var closeRequested by remember { mutableStateOf(false) }
        val windowState = rememberWindowState(placement = WindowPlacement.Maximized, size = DpSize(1440.dp, 900.dp))
        DesktopWindow.apply = { on ->
            // On macOS, maximizing a fullscreen window leaves it in its fullscreen Space.
            windowState.placement = when {
                on -> WindowPlacement.Fullscreen
                Platform.mac -> WindowPlacement.Floating
                else -> WindowPlacement.Maximized
            }
        }
        LaunchedEffect(windowState.placement) { DesktopWindow.reportFullscreen(windowState.placement == WindowPlacement.Fullscreen) }
        Window(onCloseRequest = {
                if (!closeRequested) { closeRequested = true; closing.launch { saveAndStop(); exitApplication() } }
            }, state = windowState, title = "Kleer",
            icon = androidx.compose.ui.res.painterResource("kleer.svg"),
            onPreviewKeyEvent = { event ->
                val down = event.type == KeyEventType.KeyDown
                when {
                    down && event.key == Key.F11 -> { DesktopWindow.setFullscreen(!DesktopWindow.fullscreen.value); true }
                    down && (event.key == Key.Escape || event.key == Key.Back || (event.key == Key.DirectionLeft && event.isAltPressed)) ->
                        BackDispatcher.dispatch()
                    else -> false
                }
            }) {
            val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(focused) { if (!focused) KeyRepeat.reset() }
            window.minimumSize = java.awt.Dimension(960, 600)
            DisposableEffect(window) {
                window.configureVideoBackground()
                onDispose { }
            }
            if (Platform.mac) LaunchedEffect(Unit) {
                // Sparkle and Command-Q request an application quit. Use the same save path as the close button.
                val desktop = java.awt.Desktop.getDesktop()
                if (desktop.isSupported(java.awt.Desktop.Action.APP_QUIT_STRATEGY)) {
                    desktop.setQuitStrategy(java.awt.desktop.QuitStrategy.CLOSE_ALL_WINDOWS)
                }
                val updater = AppUpdater.get(Context.application)
                PlayerPresence.shown.collect { updater.playerVisible(it) }
            }
            ScaledForLayout(television) { KleerApp(television, incoming) }
        }
    }
}

// Swing briefly exposes the window and Skia backing panel when it adds or removes
// the video Canvas. Their default Aqua gray flashes through even with a black content pane.
internal fun ComposeWindow.configureVideoBackground() {
    contentPane.background = Color.BLACK
    if (!Platform.mac) return
    background = Color.BLACK
    fun darkenSurface(container: Container) {
        if (container is SkiaLayer) container.background = Color.BLACK
        else container.components.filterIsInstance<Container>().forEach(::darkenSurface)
    }
    darkenSurface(contentPane)
}

/** What a command-line argument asks for. */
private sealed interface Incoming {
    class AddonLink(val url: String) : Incoming
    class Import(val input: ImportInput) : Incoming
}

private fun classifyArgument(value: String): Incoming? = when {
    value.startsWith("magnet:?", ignoreCase = true) -> Incoming.Import(ImportInput.Magnet(value))
    value.startsWith("stremio://", true) || value.startsWith("https://", true) || value.startsWith("http://", true) -> Incoming.AddonLink(value)
    value.endsWith(".torrent", true) && File(value).isFile -> Incoming.Import(ImportInput.Document(File(value).absoluteFile.toURI().toString()))
    value.startsWith("file://", true) && value.endsWith(".torrent", true) -> Incoming.Import(ImportInput.Document(value))
    else -> null
}

/** Swing interop converts pixels to window coordinates using the display scale, independent of UI zoom. */
internal val LocalWindowDensity = compositionLocalOf<Density?> { null }

/**
 * The layouts were drawn for a 960×540 dp television (or a phone). Here the window shows at least 1280×720 dp of that
 * design, scaled to fill it; KLEER_UI_SCALE multiplies the result (1.25 = larger, 0.8 = smaller).
 */
@Composable private fun ScaledForLayout(television: Boolean, content: @Composable () -> Unit) {
    val system = LocalDensity.current
    val factor = System.getenv("KLEER_UI_SCALE")?.toFloatOrNull()?.takeIf { it in 0.5f..3f } ?: 1f
    androidx.compose.foundation.layout.BoxWithConstraints {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        val fit = if (television) minOf(widthPx / 1280f, heightPx / 720f) else system.density
        val density = (maxOf(fit, system.density) * factor).coerceAtLeast(0.5f)
        CompositionLocalProvider(LocalWindowDensity provides system, LocalDensity provides Density(density, system.fontScale),
            LocalDesktopHover provides true) {
            content()
        }
    }
}

@Composable private fun KleerApp(television: Boolean, incoming: Incoming?) {
    var core by remember { mutableStateOf<CoreFacade?>(null) }
    var failure by remember { mutableStateOf<app.kleer.StartupProblem?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var addonLink by remember { mutableStateOf((incoming as? Incoming.AddonLink)?.url) }
    var imported by remember { mutableStateOf((incoming as? Incoming.Import)?.input) }
    LaunchedEffect(attempt) {
        failure = null
        try {
            val context = Context.application
            val opened = AddonRuntime.core(context, retryFailed = attempt > 0).await()
            val settings = PlaybackSettingsRuntime.coordinator(context, opened).initialize()
            // Profile storage and device hostname lookup can both block.
            withContext(Dispatchers.IO) { app.kleer.account.AccountRuntime.sync(opened) }
            settings.await()
            core = opened
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { System.err.println("Kleer: startup failed: ${error.javaClass.simpleName}"); failure = app.kleer.StartupProblem.Other }
    }
    KleerTheme(television) {
        val ready = core
        if (ready != null) {
            if (television) TvShell(ready, addonLink, { addonLink = null }, imported, { imported = null })
            else PhoneShell(ready, addonLink, { addonLink = null }, imported, { imported = null })
        } else StartupScreen(failure, television) { attempt++ }
    }
}

/** Stops playback so its last position is saved (the controller works on this UI dispatcher), within a few seconds. */
private suspend fun saveAndStop() {
    val controller = PlaybackRuntime.existing() ?: return
    controller.stop()
    withTimeoutOrNull(3_000) { runCatching { controller.awaitStopped() } }
}
