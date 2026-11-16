package app.kleer.playback

import android.content.Context
import app.kleer.core.CoreFacade
import app.kleer.desktop.mpv.MpvEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Desktop counterpart of PlaybackService.kt's PlaybackRuntime: one controller per process, engines on mpv. */
object PlaybackRuntime {
    const val ACTION_OPEN_PLAYER = "app.kleer.playback.OPEN_PLAYER"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var owner: PlaybackController? = null

    fun controller(context: Context, core: CoreFacade): PlaybackController {
        owner?.let { return it }
        val application = context.applicationContext
        // Once per process: reclaim torrent data a killed process left behind.
        scope.launch(Dispatchers.IO) {
            runCatching { app.kleer.playback.torrent.TorrentSessionCoordinator.shared.cleanAbandoned(application.cacheDir) }
        }
        return PlaybackController(scope, { MpvEngine(application.cacheDir) }, core::dispatchWithResult, CoreSubtitleResolver(core),
            runtimeErrors = core.state.map { it.errors }, healing = HealingPolicy()).also { owner = it }
    }

    /** The running controller, if playback was ever opened (for shutdown). */
    fun existing(): PlaybackController? = owner
}
