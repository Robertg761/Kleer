package app.kleer.playback

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.kleer.core.CoreFacade
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Application-owned controller survives Activity rotation; the service owns the system media session. */
@androidx.annotation.OptIn(UnstableApi::class)
object PlaybackRuntime {
    const val ACTION_OPEN_PLAYER = "app.kleer.playback.OPEN_PLAYER"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var owner: PlaybackController? = null
    private var engineGeneration = 0L
    internal var service: PlaybackService? = null
    internal var player: Player? = null
    fun controller(context: Context, core: CoreFacade): PlaybackController {
        owner?.let { return it }
        val application = context.applicationContext
        // Once per process: reclaim torrent data a killed process left behind.
        scope.launch(Dispatchers.IO) {
            runCatching { app.kleer.playback.torrent.TorrentSessionCoordinator.shared.cleanAbandoned(application.cacheDir) }
        }
        return PlaybackController(scope, {
            val token = ++engineGeneration
            lateinit var created: Media3Engine
            created = Media3Engine(application) { next ->
                // A release from a replaced engine cannot detach the new player/session.
                if (token == engineGeneration) {
                    val controls = if (next != null) created.sessionPlayer else null
                    player = controls
                    service?.replaceSession(controls)
                    if (controls != null) startService(application)
                }
            }
            created
        }, core::dispatchWithResult, CoreSubtitleResolver(core), onStopped = {
            ++engineGeneration
            player = null
            // Clear registry before framework destruction; old onDestroy cannot stop a new playback.
            val previous = service
            service = null
            previous?.replaceSession(null)
            application.stopService(Intent(application, PlaybackService::class.java))
        }, runtimeErrors = core.state.map { it.errors }, healing = HealingPolicy(),
            connectivity = DeviceConnectivity(application, scope),
            // Counts while the device sleeps: a pause through a locked phone or a TV in standby is a long pause.
            clock = { android.os.SystemClock.elapsedRealtime() }).also { created ->
            owner = created
            if (BuildConfig.FAULT_INJECTION) {
                PlaybackFaults.register(application)
                // What the viewer would see, as one log line per change, with nothing from the source's address.
                scope.launch {
                    created.state.map { state -> "phase=${state.phase} failure=${state.failure} recovery=${state.recovery} " +
                        "reconnecting=${state.reconnecting} waiting=${state.waitingForConnection} switches=${state.sourceSwitches} " +
                        "parked=${state.parked} play=${state.playWhenReady} generation=${state.sourceGeneration} " +
                        "warnings=${state.warnings.map { it.kind }} at=${state.positionMs / 5_000 * 5}s/${state.durationMs / 1_000}s"
                    }.distinctUntilChanged().collect { PlaybackFaults.log(it) }
                }
            }
        }
    }
    /**
     * Starts the media session's service. Android refuses (IllegalStateException; on 12+ a subclass of it) a service
     * start from an app in the background, and a refusal thrown here would end the app. That happens when Kleer
     * starts a source again by itself while nobody is looking: audio playing on with a phone's screen off, through a
     * network drop, stops the old player (and with it the service) and starts the new one a moment later. Playback
     * goes on; the notification comes back with the next start while Kleer is in front ([ensureService]).
     */
    private fun startService(context: Context) {
        try { context.startService(Intent(context, PlaybackService::class.java)) } catch (_: IllegalStateException) {}
    }
    /** Kleer came to the front: a player that could not get its service while in the background gets it now. */
    fun ensureService(context: Context) {
        if (player != null && service == null) startService(context.applicationContext)
    }
    /** Android stops an idle background service: keep the video's place (parked) instead of ending it. */
    internal fun serviceDestroyed(previous: PlaybackService) {
        if (service === previous) { service = null; owner?.park() }
    }
    internal fun stop() { owner?.stop() }
}

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    override fun onCreate() {
        super.onCreate()
        val active = PlaybackRuntime.player
        if (active == null) { stopSelf(); return }
        PlaybackRuntime.service = this
        replaceSession(active)
    }
    internal fun replaceSession(player: Player?) {
        session?.let { removeSession(it); it.release() }; session = null
        if (player != null) {
            val launch = packageManager.getLaunchIntentForPackage(packageName)
                ?: packageManager.getLeanbackLaunchIntentForPackage(packageName)
            // Lock screen, notification, Android 13+ media carousel and Google TV panel: seek buttons.
            val builder = MediaSession.Builder(this, player).setMediaButtonPreferences(listOf(
                CommandButton.Builder(CommandButton.ICON_SKIP_BACK).setPlayerCommand(Player.COMMAND_SEEK_BACK)
                    .setSlots(CommandButton.SLOT_BACK).setDisplayName("Back").build(),
                CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD).setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
                    .setSlots(CommandButton.SLOT_FORWARD).setDisplayName("Forward").build()))
            launch?.let { intent ->
                intent.action = PlaybackRuntime.ACTION_OPEN_PLAYER
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                builder.setSessionActivity(PendingIntent.getActivity(this, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
            session = builder.build().also(::addSession)
        }
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session
    override fun onDestroy() {
        replaceSession(null)
        PlaybackRuntime.serviceDestroyed(this)
        super.onDestroy()
    }
    override fun onTaskRemoved(rootIntent: Intent?) {
        PlaybackRuntime.stop()
        stopSelf()
    }
}
