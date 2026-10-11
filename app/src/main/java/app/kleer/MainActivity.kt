package app.kleer

import android.app.UiModeManager
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Rect
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import android.content.Intent
import android.content.res.Configuration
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

class MainActivity : ComponentActivity() {
    private var openPlayerRequest by mutableIntStateOf(0)
    private var pictureInPicture by mutableStateOf(false)
    private var playback: PlaybackController? = null
    private val pending by lazy { ViewModelProvider(this)[PendingInputs::class.java] }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pictureInPicture = isInPictureInPictureMode
        if (intent.action == app.kleer.playback.PlaybackRuntime.ACTION_OPEN_PLAYER) openPlayerRequest++
        if (savedInstanceState == null) pending.accept(intent)
        val television = getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        setContent {
            var core by remember { mutableStateOf<CoreFacade?>(null) }
            var failed by remember { mutableStateOf(false) }
            var attempt by remember { mutableIntStateOf(0) }
            val retryFocus = remember { FocusRequester() }
            LaunchedEffect(attempt) {
                failed = false
                try {
                    val opened = AddonRuntime.core(applicationContext, retryFailed = attempt > 0).await()
                    PlaybackSettingsRuntime.coordinator(applicationContext, opened).initialize().await()
                    playback = PlaybackRuntime.controller(applicationContext, opened)
                    core = opened
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
            }
            KleerTheme(television) {
                val ready = core
                if (ready != null) {
                    if (television) TvShell(ready, pending.addon, pending::consumeAddon, pending.imported, pending::consumeImport, openPlayerRequest)
                    else PhoneShell(ready, pending.addon, pending::consumeAddon, pending.imported, pending::consumeImport, openPlayerRequest,
                        pictureInPicture, if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) ::enterMiniPlayer else null)
                } else Column(Modifier.fillMaxSize().background(CinemaBackground).padding(if (television) 48.dp else 24.dp), verticalArrangement = Arrangement.Center) {
                    CinemaText("KLEER", heading = true)
                    Spacer(Modifier.height(20.dp))
                    CinemaText(if (failed) "Your media library could not start." else "Opening your media library…", muted = true)
                    if (failed) {
                        Spacer(Modifier.height(16.dp))
                        CinemaAction("Try again", Modifier.focusRequester(retryFocus)) { attempt++ }
                        LaunchedEffect(Unit) { retryFocus.requestFocus() }
                    }
                }
            }
        }
    }
    private fun enterMiniPlayer() {
        if (playback?.state?.value?.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) return
        fun findVideo(view: View): PlayerView? = when (view) {
            is PlayerView -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findVideo(view.getChildAt(it)) }
            else -> null
        }
        val view = findVideo(window.decorView) ?: return
        val size = view.player?.videoSize
        val ratio = size?.takeIf { it.height > 0 }?.let { it.width * it.pixelWidthHeightRatio / it.height } ?: (16f / 9f)
        val bounds = Rect()
        val params = PictureInPictureParams.Builder().setAspectRatio(Rational((ratio.coerceIn(0.42f, 2.38f) * 1000).toInt(), 1000))
        if (view.getGlobalVisibleRect(bounds)) params.setSourceRectHint(bounds)
        try {
            if (!enterPictureInPictureMode(params.build())) Toast.makeText(this, "Picture in picture is unavailable. Check this app’s system settings.", Toast.LENGTH_LONG).show()
        } catch (_: IllegalStateException) {
            Toast.makeText(this, "Picture in picture is unavailable right now.", Toast.LENGTH_LONG).show()
        }
    }
    override fun onPictureInPictureModeChanged(inPictureInPicture: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPicture, newConfig)
        pictureInPicture = inPictureInPicture
    }
    override fun onStop() {
        if (pictureInPicture) playback?.pause()
        super.onStop()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == app.kleer.playback.PlaybackRuntime.ACTION_OPEN_PLAYER) openPlayerRequest++
        pending.accept(intent)
    }
}
