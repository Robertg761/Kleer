package app.kleer

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kleer.ui.*

/** Which part of starting up failed. Opening Kleer needs no internet, so none of these blames the connection. */
internal enum class StartupProblem { LowStorage, Library, Settings, Other }

/** Below this much free space on the app's own storage, a failed start is put down to a full device. */
internal const val LOW_STORAGE_BYTES = 64L * 1024 * 1024

/** [stage] is the step that threw; a nearly full device explains any of them best, so it wins. */
internal fun startupProblem(stage: StartupProblem, freeBytes: Long): StartupProblem =
    if (freeBytes in 0 until LOW_STORAGE_BYTES) StartupProblem.LowStorage else stage

/** The recovery message for [problem], in the viewer's words. */
internal fun startupMessage(problem: StartupProblem, television: Boolean): String {
    val device = if (television) "TV" else "phone"
    return when (problem) {
        StartupProblem.LowStorage -> "This $device is almost out of storage. Free up some space, then try again."
        StartupProblem.Library -> "Kleer couldn't open your library on this $device. Try again, and restart the $device if it keeps happening."
        StartupProblem.Settings -> "Kleer couldn't load your playback settings. Try again."
        StartupProblem.Other -> "Something went wrong while Kleer was starting. Try again."
    }
}

/** Startup chrome shown until the core opens: brand moment while loading, a calm recovery state on failure. */
@Composable
internal fun StartupScreen(failure: StartupProblem?, television: Boolean, onRetry: () -> Unit) {
    val motion = LocalMotion.current
    Box(Modifier.fillMaxSize().background(CinemaColors.Ink).drawBehind {
        drawRect(Brush.radialGradient(listOf(CinemaColors.AccentContainer.copy(alpha = .55f), Color.Transparent),
            center = Offset(size.width / 2f, size.height * .42f), radius = size.minDimension * .85f))
    }.padding(horizontal = if (television) 48.dp else 24.dp, vertical = if (television) 27.dp else 24.dp), contentAlignment = Alignment.Center) {
        Crossfade(failure, animationSpec = motion.tween(Motion.Long), label = "startup") { problem ->
            if (problem != null) StartupFailure(startupMessage(problem, television), onRetry) else StartupLoading(television)
        }
    }
}

@Composable
private fun StartupLoading(television: Boolean) {
    val motion = LocalMotion.current
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val reveal by animateFloatAsState(if (shown) 1f else 0f, motion.tween(Motion.XLong, easing = Motion.Decelerate), label = "wordmark reveal")
    Column(Modifier.graphicsLayer { alpha = reveal; val s = .94f + .06f * reveal; scaleX = s; scaleY = s },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(28.dp)) {
        KleerMark(if (television) 72.dp else 56.dp)
        Text("KLEER", Modifier.semantics { heading() }, color = CinemaColors.Accent,
            style = WordmarkStyle.copy(fontSize = if (television) 60.sp else 44.sp, lineHeight = if (television) 68.sp else 52.sp,
                letterSpacing = if (television) 12.sp else 9.sp))
        StartupProgress()
        CinemaText("Opening your media library…", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
    }
}

/** A hairline track with a soft highlight sweeping across it. Reduced motion draws a still segment instead. */
@Composable
private fun StartupProgress() {
    val reduced = LocalMotion.current.reduced
    val phase = if (reduced) null else rememberInfiniteTransition(label = "startup progress")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart), label = "sweep")
    Box(Modifier.width(176.dp).height(3.dp).clip(CinemaShapes.Pill).background(CinemaColors.Surface3).drawBehind {
        val segment = size.width * .42f
        val start = if (phase == null) (size.width - segment) / 2f else (phase.value * (size.width + segment)) - segment
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, CinemaColors.Accent, Color.Transparent), startX = start, endX = start + segment),
            Offset(start, 0f), Size(segment, size.height))
    })
}

@Composable
private fun StartupFailure(message: String, onRetry: () -> Unit) {
    EmptyState("Kleer couldn't start", message, icon = Icons.Default.Warning) {
        CinemaButton("Try again", onRetry, rememberFocusOnAppear(true), variant = ButtonVariant.Primary, icon = Icons.Default.Refresh)
    }
}
