package app.kleer

import android.app.UiModeManager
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
import app.kleer.ui.*
import kotlinx.coroutines.CancellationException

class MainActivity : ComponentActivity() {
    private val pending by lazy { ViewModelProvider(this)[PendingInputs::class.java] }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                    core = opened
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
            }
            KleerTheme(television) {
                val ready = core
                if (ready != null) {
                    if (television) TvShell(ready, pending.addon, pending::consumeAddon, pending.imported, pending::consumeImport)
                    else PhoneShell(ready, pending.addon, pending::consumeAddon, pending.imported, pending::consumeImport)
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
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pending.accept(intent)
    }
}
