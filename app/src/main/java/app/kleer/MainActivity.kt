package app.kleer

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Rect
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import app.kleer.addons.*
import app.kleer.imports.PendingInputs
import app.kleer.player.PlaybackSettingsRuntime
import androidx.lifecycle.ViewModelProvider
import app.kleer.core.CoreFacade
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackRuntime
import androidx.media3.ui.PlayerView
import app.kleer.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun isTelevisionUiMode(uiMode: Int): Boolean =
    (uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION

class MainActivity : ComponentActivity() {
    private fun installShortcuts() {
        val shortcuts = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return
        runCatching {
            shortcuts.dynamicShortcuts = listOf("Continue watching" to android.R.drawable.ic_media_play,
                "Downloads" to android.R.drawable.stat_sys_download_done).map { (title, icon) ->
                android.content.pm.ShortcutInfo.Builder(this, title)
                    .setShortLabel(title)
                    .setIcon(android.graphics.drawable.Icon.createWithResource(this, icon))
                    .setIntent(Intent(this, MainActivity::class.java).setAction("$packageName.$title")).build()
            }
        }
    }
    private fun shortcut(intent: Intent) {
        if (television) return
        when (intent.action) {
            "$packageName.Continue watching" -> PhoneShortcut.value = "continue"
            "$packageName.Downloads" -> PhoneShortcut.value = "downloads"
        }
    }
    private var openPlayerRequest by mutableIntStateOf(0)
    private var pictureInPicture by mutableStateOf(false)
    private var playback: PlaybackController? = null
    private var television = false
    /** True while video is playing on a phone that supports PiP: leaving the app enters PiP instead. */
    private var autoPictureInPicture = false
    private var videoAspect: Float? = null
    private val pending by lazy { ViewModelProvider(this)[PendingInputs::class.java] }
    override fun onCreate(savedInstanceState: Bundle?) {
        drawBehindSystemBars()
        super.onCreate(savedInstanceState)
        pictureInPicture = isInPictureInPictureMode
        if (intent.action == app.kleer.playback.PlaybackRuntime.ACTION_OPEN_PLAYER) openPlayerRequest++
        if (savedInstanceState == null) pending.accept(intent)
        app.kleer.playback.DeviceVideoSupport.warmUp()
        val television = isTelevisionUiMode(resources.configuration.uiMode)
        this.television = television
        if (!television) {
            if (savedInstanceState == null) shortcut(intent)
            installShortcuts()
        }
        setContent {
            var core by remember { mutableStateOf<CoreFacade?>(null) }
            var failed by remember { mutableStateOf<StartupProblem?>(null) }
            var attempt by remember { mutableIntStateOf(0) }
            LaunchedEffect(attempt) {
                failed = null
                var stage = StartupProblem.Library
                try {
                    // Read the app's settings while the core opens, so features read true values from the first frame.
                    val settings = app.kleer.settings.AppSettingsRuntime.get(applicationContext)
                    val opened = AddonRuntime.core(applicationContext, retryFailed = attempt > 0).await()
                    kotlinx.coroutines.withTimeoutOrNull(300) { settings.awaitLoaded() }
                    stage = StartupProblem.Settings
                    PlaybackSettingsRuntime.coordinator(applicationContext, opened).initialize().await()
                    stage = StartupProblem.Other
                    playback = PlaybackRuntime.controller(applicationContext, opened)
                    app.kleer.account.AccountRuntime.sync(opened)
                    app.kleer.account.AccountRuntime.watchNetwork(applicationContext)
                    app.kleer.account.AccountRuntime.syncSoon(0)
                    core = opened
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    val free = runCatching { applicationContext.noBackupFilesDir.usableSpace }.getOrDefault(-1L)
                    failed = startupProblem(stage, free)
                }
            }
            LaunchedEffect(core) {
                val controller = playback
                if (core != null && controller != null && supportsPictureInPicture()) {
                    // Re-send PiP params when playback starts/stops and when the real video shape is known,
                    // so auto-enter and an open PiP window use the video's aspect ratio.
                    // Only while the player screen is shown: never shrink the browse UI into an empty PiP window.
                    kotlinx.coroutines.flow.combine(controller.state, app.kleer.player.PlayerPresence.shown,
                        app.kleer.settings.AppSettingsRuntime.get(applicationContext).flow(app.kleer.features.Comfort.autoPip, true)) { state, shown, enabled ->
                        (enabled && shown && state.playWhenReady && state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)) to state.videoAspect
                    }.distinctUntilChanged().collect { (playing, aspect) -> updateAutoPictureInPicture(playing, aspect) }
                }
            }
            LaunchedEffect(core) {
                val opened = core
                // Keep the TV home screen's Continue watching row in step with the library, off the UI thread.
                if (opened != null && television) {
                    val appContext = applicationContext
                    opened.state.map { app.kleer.home.WatchNext.rows(it.library) }.distinctUntilChanged().collectLatest { _ ->
                        kotlinx.coroutines.delay(2_000)
                        val library = opened.state.value.library
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { app.kleer.home.WatchNext.publish(appContext, library) }
                    }
                }
            }
            KleerTheme(television) {
                val ready = core
                if (ready != null) {
                    if (television) TvShell(ready, pending.addon, pending::consumeAddon, pending.imported, pending::consumeImport, openPlayerRequest,
                        pending.resume, pending::consumeResume)
                    else PhoneShell(ready, pending.addon, pending::consumeAddon, pending.imported, pending::consumeImport, openPlayerRequest,
                        pictureInPicture, if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) { { enterMiniPlayer() } } else null)
                } else StartupScreen(failed, television) { attempt++ }
                UpdatePrompt(app.kleer.update.AppUpdater.get(applicationContext))
            }
        }
    }
    private fun supportsPictureInPicture() = !television && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private fun updateAutoPictureInPicture(playing: Boolean, aspect: Float?) {
        autoPictureInPicture = playing
        videoAspect = aspect
        // Android 12+ animates into PiP from the Home gesture when auto-enter is set ahead of time;
        // updating params while in PiP also resizes the open window to the video's shape.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S || isInPictureInPictureMode) {
            try { setPictureInPictureParams(pictureInPictureParams(autoEnter = playing)) } catch (_: Exception) {}
        }
    }
    private fun findVideo(view: View): PlayerView? = when (view) {
        is PlayerView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findVideo(view.getChildAt(it)) }
        else -> null
    }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun pictureInPictureParams(autoEnter: Boolean? = null): PictureInPictureParams {
        val view = findVideo(window.decorView)
        val size = view?.player?.videoSize
        val ratio = videoAspect ?: size?.takeIf { it.height > 0 && it.width > 0 }?.let { it.width * it.pixelWidthHeightRatio / it.height } ?: (16f / 9f)
        val params = PictureInPictureParams.Builder().setAspectRatio(Rational((ratio.coerceIn(0.42f, 2.38f) * 1000).toInt(), 1000))
        val bounds = Rect()
        // The hint is the visible picture (letterboxed surface), not the whole player view.
        val picture = view?.videoSurfaceView ?: view
        if (picture != null && picture.getGlobalVisibleRect(bounds)) params.setSourceRectHint(bounds)
        if (autoEnter != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setAutoEnterEnabled(autoEnter).setSeamlessResizeEnabled(true)
        }
        return params.build()
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Before Android 12, enter PiP manually when the user leaves during playback.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && autoPictureInPicture && !isInPictureInPictureMode) enterMiniPlayer(quiet = true)
    }
    /** [quiet]: the automatic Home path must not toast when the user turned PiP off for Kleer. */
    private fun enterMiniPlayer(quiet: Boolean = false) {
        if (playback?.state?.value?.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) return
        if (findVideo(window.decorView) == null) return
        try {
            if (!enterPictureInPictureMode(pictureInPictureParams()) && !quiet) Toast.makeText(this, "Picture in picture is unavailable. Check this app’s system settings.", Toast.LENGTH_LONG).show()
        } catch (_: IllegalStateException) {
            if (!quiet) Toast.makeText(this, "Picture in picture is unavailable right now.", Toast.LENGTH_LONG).show()
        }
    }
    override fun onPictureInPictureModeChanged(inPictureInPicture: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPicture, newConfig)
        pictureInPicture = inPictureInPicture
    }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /**
     * A TV freezes an app some seconds after it leaves the screen (Home, or the TV going to sleep). A frozen app that
     * still holds a video decoder is then killed: the decoder keeps calling into it, and Android ends a frozen process
     * that was called. Coming back meant a cold start on the title's page instead of the paused video. Letting the
     * player go first (the place, the source and the screen are kept) leaves a process nothing calls, which survives.
     */
    private val parkWhenHidden = Runnable {
        val controller = playback ?: return@Runnable
        if (controller.state.value.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) controller.park()
    }
    override fun onStop() {
        // Video must not keep playing unseen: pause when PiP is dismissed, on Home/TV Home and on screen off.
        // The media notification can still resume audio deliberately.
        if (!isChangingConfigurations) {
            playback?.setForeground(false)
            playback?.pauseForBackground()
            // Short enough to beat the freezer, long enough that a slip onto Home and straight back keeps the live player.
            if (television) main.postDelayed(parkWhenHidden, HIDDEN_PARK_MS)
        }
        super.onStop()
    }
    override fun onStart() {
        super.onStart()
        main.removeCallbacks(parkWhenHidden)
        playback?.setForeground(true)
        app.kleer.playback.PlaybackRuntime.ensureService(this)
        app.kleer.update.AppUpdater.get(applicationContext).foreground()
        app.kleer.account.AccountRuntime.syncSoon()
    }
    override fun onDestroy() {
        main.removeCallbacks(parkWhenHidden)
        super.onDestroy()
    }
    private companion object { const val HIDDEN_PARK_MS = 5_000L }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        shortcut(intent)
        if (intent.action == app.kleer.playback.PlaybackRuntime.ACTION_OPEN_PLAYER) openPlayerRequest++
        pending.accept(intent)
    }
}
