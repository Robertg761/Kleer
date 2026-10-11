package app.kleer.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kleer.core.SafeDiagnostics

val CinemaBackground = Color(0xFF090D12)
val CinemaSurface = Color(0xFF17212C)
val CinemaMint = Color(0xFF77E2BB)
val CinemaForeground = Color(0xFFF1F6FA)
val CinemaMuted = Color(0xFFADBCCB)
val LocalTelevision = staticCompositionLocalOf { false }

/** Both libraries have independent content-color locals; provide both deliberately. */
@Composable fun KleerTheme(television: Boolean, content: @Composable () -> Unit) {
    androidx.compose.material3.MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme(
        primary = CinemaMint, onPrimary = CinemaBackground, background = CinemaBackground,
        onBackground = CinemaForeground, surface = CinemaSurface, onSurface = CinemaForeground,
        surfaceVariant = CinemaSurface, onSurfaceVariant = CinemaMuted)) {
        androidx.tv.material3.MaterialTheme(colorScheme = androidx.tv.material3.darkColorScheme(
            primary = CinemaMint, onPrimary = CinemaBackground, background = CinemaBackground,
            onBackground = CinemaForeground, surface = CinemaSurface, onSurface = CinemaForeground)) {
            CompositionLocalProvider(LocalTelevision provides television,
                androidx.compose.material3.LocalContentColor provides CinemaForeground,
                androidx.tv.material3.LocalContentColor provides CinemaForeground, content = content)
        }
    }
}

@Composable fun CinemaText(text: String, modifier: Modifier = Modifier, heading: Boolean = false,
    muted: Boolean = false, maxLines: Int = Int.MAX_VALUE, minLines: Int = 1) {
    val safe = SafeDiagnostics.displayText(text)
    val size = if (heading) if (LocalTelevision.current) 26.sp else 23.sp else if (LocalTelevision.current) 18.sp else 16.sp
    val treatment = if (heading) modifier.semantics { heading() } else modifier
    val color = if (muted) CinemaMuted else CinemaForeground
    androidx.compose.material3.Text(safe, treatment, color = color, fontSize = size,
        lineHeight = size * 1.35f, fontWeight = if (heading) FontWeight.SemiBold else FontWeight.Normal,
        minLines = minLines, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable fun CinemaAction(label: String, modifier: Modifier = Modifier, enabled: Boolean = true,
    primary: Boolean = false, selected: Boolean? = null, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    val treatment = modifier.heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused }
        .semantics { if (selected != null) this.selected = selected }
    val emphasized = primary || selected == true
    val container = if (emphasized) CinemaMint else CinemaSurface
    val foreground = if (emphasized) CinemaBackground else CinemaForeground
    if (LocalTelevision.current) androidx.tv.material3.Button(onClick, treatment, enabled = enabled,
        colors = androidx.tv.material3.ButtonDefaults.colors(containerColor = container, contentColor = foreground,
            focusedContainerColor = CinemaForeground, focusedContentColor = CinemaBackground,
            pressedContainerColor = CinemaForeground, pressedContentColor = CinemaBackground),
        shape = androidx.tv.material3.ButtonDefaults.shape(shape = shape),
        border = androidx.tv.material3.ButtonDefaults.border(
            focusedBorder = androidx.tv.material3.Border(BorderStroke(3.dp, CinemaForeground), shape = shape),
            focusedDisabledBorder = androidx.tv.material3.Border(BorderStroke(3.dp, CinemaForeground), shape = shape)),
        scale = androidx.tv.material3.ButtonDefaults.scale(focusedScale = 1.03f)) {
        androidx.tv.material3.Text(SafeDiagnostics.displayText(label), fontSize = 17.sp)
    } else androidx.compose.material3.Button(onClick,
        treatment.border(if (focused) 2.dp else 0.dp, if (focused) CinemaMint else Color.Transparent, shape),
        enabled = enabled, shape = shape,
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = container, contentColor = foreground),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp)) {
        androidx.compose.material3.Text(SafeDiagnostics.displayText(label), fontWeight = FontWeight.Medium)
    }
}

/** Screen-local remembered key is saved with scroll state by the navigation holder. */
@Composable fun restorationFocus(key: String, selected: String, onFocused: (String) -> Unit): Modifier {
    val requester = remember { FocusRequester() }
    LaunchedEffect(selected == key) { if (selected == key) requester.requestFocus() }
    return Modifier.focusRequester(requester).onFocusChanged { if (it.isFocused) onFocused(key) }
}
