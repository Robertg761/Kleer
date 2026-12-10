package app.kleer.features.trailers

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Makes the player behind the trailer page. Null from [TrailerEngines.current] means no trailers on this device. */
internal interface TrailerEngine {
    /** A new player that reports to [events] on the main thread, or null when none can be made (no WebView). */
    @Composable fun rememberPlayer(events: (PlayerEvent) -> Unit): TrailerPlayer?
    /** Runs [action] when the app goes to the background (the page then pauses). */
    @Composable fun OnBackground(action: () -> Unit) {}
    /** Draws [player] (never focusable: the page keeps the remote's focus). */
    @Composable fun Surface(player: TrailerPlayer, modifier: Modifier)
}

internal object TrailerEngines {
    /** Tests put a fake here; null uses the device's own (a WebView on Android, none on the desktop). */
    @Volatile var forTests: TrailerEngine? = null
    @Volatile var disabledForTests = false

    @Composable fun current(): TrailerEngine? =
        if (disabledForTests) null else forTests ?: deviceTrailerEngine()
}
