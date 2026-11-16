package app.kleer.playback

import androidx.media3.ui.PlayerView

/** Never instantiated on the desktop: PlaybackController's `as? Media3Engine` casts always miss. */
internal abstract class Media3Engine private constructor() : PlaybackEngine {
    abstract fun attachVideo(view: PlayerView)
    abstract fun detachVideo(view: PlayerView)
    abstract fun diagnostics(): List<Pair<String, String>>
}

/** Track-label constant from Bdav.kt (Blu-ray folders are an ExoPlayer extractor detail). */
internal const val BD_PLACEHOLDER_MIME = "application/x-kleer-bd-unsupported"

/** Android leaves the TV's refresh-rate mode here; the desktop never changes display modes. */
fun releaseDisplayMode() {}
