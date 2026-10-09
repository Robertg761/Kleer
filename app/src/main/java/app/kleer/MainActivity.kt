package app.kleer

import android.app.UiModeManager
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.kleer.core.NativeCoreHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A buildable native foundation; browse and playback arrive in subsequent milestones. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val television = getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        setContent {
            var status by remember { mutableStateOf("Starting media library…") }
            LaunchedEffect(Unit) {
                status = withContext(Dispatchers.IO) {
                    runCatching {
                        NativeCoreHost.start(File(noBackupFilesDir, "core")).use { it.snapshot() }
                        "Media library ready"
                    }.getOrElse { "Media library could not start" }
                }
            }
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF0C1015), contentColor = Color.White) {
                    Column(Modifier.padding(if (television) 48.dp else 24.dp), verticalArrangement = Arrangement.Center) {
                        if (television) {
                            androidx.tv.material3.Text("Kleer", style = androidx.tv.material3.MaterialTheme.typography.displayMedium, color = Color(0xFF77E2BB))
                        } else {
                            Text("Kleer", style = MaterialTheme.typography.displayMedium, color = Color(0xFF77E2BB))
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(status, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Text("Foundation build · Browsing and playback are coming next.")
                    }
                }
            }
        }
    }
}
