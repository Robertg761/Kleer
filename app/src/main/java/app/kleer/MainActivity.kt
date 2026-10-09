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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.kleer.addons.*
import app.kleer.core.CoreFacade

/** Native foundation shell. Browse/navigation replaces this shell in the next milestone. */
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
            var addons by remember { mutableStateOf(pendingLink != null) }
            LaunchedEffect(Unit) {
                try { core = AddonRuntime.core(applicationContext).await() }
                catch (_: Exception) { failed = true }
            }
            LaunchedEffect(pendingLink) { if (pendingLink != null) addons = true }
            KleerAddonTheme(television) {
                val ready = core
                if (ready != null && addons) {
                    val controller = remember(ready) { AddonController(ready) }
                    AddonScreen(ready, controller, television, pendingLink, { pendingLink = null }, { addons = false })
                } else {
                    Column(Modifier.fillMaxSize().background(Color(0xFF0C1015)).padding(if (television) 48.dp else 24.dp),
                        verticalArrangement = Arrangement.Center) {
                        if (television) {
                            androidx.tv.material3.Text("Kleer", color = Color(0xFF77E2BB), style = androidx.tv.material3.MaterialTheme.typography.displayMedium)
                            androidx.tv.material3.Text(if (failed) "Media library could not start" else if (ready == null) "Starting media library…" else "Media library ready", color = Color.White)
                        } else {
                            androidx.compose.material3.Text("Kleer", color = Color(0xFF77E2BB), style = androidx.compose.material3.MaterialTheme.typography.displayMedium)
                            androidx.compose.material3.Text(if (failed) "Media library could not start" else if (ready == null) "Starting media library…" else "Media library ready", color = Color.White)
                        }
                        Spacer(Modifier.height(20.dp))
                        AddonAction("Addons", television, ready != null) { addons = true }
                        Spacer(Modifier.height(12.dp))
                        if (television) androidx.tv.material3.Text("Foundation build · Browsing and playback are coming next.", color = Color.LightGray)
                        else androidx.compose.material3.Text("Foundation build · Browsing and playback are coming next.", color = Color.LightGray)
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
        // Android retains Activity intents across recreation. Clear consumed credentials immediately.
        intent?.data = null
        intent?.removeExtra(Intent.EXTRA_TEXT)
        intent?.clipData = null
    }
}
