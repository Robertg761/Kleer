package androidx.compose.ui.platform

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf

/** Desktop: always the application context (there is no Activity). */
val LocalContext = staticCompositionLocalOf { Context.application }
