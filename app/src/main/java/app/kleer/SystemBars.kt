package app.kleer

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

/**
 * Kleer draws behind the status and navigation bars on every Android version, not only on 15 where the system
 * enforces it: the phone shell pads for the bars itself and lets Home's art run under the status bar. The bars are
 * transparent with light icons, since the app is dark-only.
 */
internal fun ComponentActivity.drawBehindSystemBars() = enableEdgeToEdge(
    statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
)
