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
import app.kleer.core.CoreFacade
import app.kleer.ui.*
import kotlinx.coroutines.CancellationException

class MainActivity : ComponentActivity() {
    private var pendingLink by mutableStateOf<String?>(null)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingLink = AddonIntentInput.read(intent)
        clearIntentCredentials()
        val television = getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        setContent {
            var core by remember { mutableStateOf<CoreFacade?>(null) }
            var failed by remember { mutableStateOf(false) }
            var attempt by remember { mutableIntStateOf(0) }
            val retryFocus = remember { FocusRequester() }
            LaunchedEffect(attempt) {
                failed = false
                try { core = AddonRuntime.core(applicationContext, retryFailed = attempt > 0).await() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed = true }
            }
            KleerTheme(television) {
                val ready = core
                if (ready != null) {
                    if (television) TvShell(ready, pendingLink) { pendingLink = null }
                    else PhoneShell(ready, pendingLink) { pendingLink = null }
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
        pendingLink = AddonIntentInput.read(intent)
        clearIntentCredentials()
    }
    private fun clearIntentCredentials() {
        // Consumed credentials must not survive in Activity intents across recreation.
        intent?.data = null
        intent?.removeExtra(Intent.EXTRA_TEXT)
        intent?.clipData = null
    }
}
