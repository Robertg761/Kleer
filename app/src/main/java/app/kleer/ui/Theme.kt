package app.kleer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kleer.core.SafeDiagnostics

val CinemaBackground = Color(0xFF090D12)
val CinemaSurface = Color(0xFF17212C)
val CinemaMint = Color(0xFF77E2BB)
val LocalTelevision = staticCompositionLocalOf { false }

@Composable fun KleerTheme(television: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalTelevision provides television) {
        if (television) androidx.tv.material3.MaterialTheme(
            colorScheme = androidx.tv.material3.darkColorScheme(primary = CinemaMint, background = CinemaBackground, surface = CinemaSurface), content = content)
        else androidx.compose.material3.MaterialTheme(
            colorScheme = androidx.compose.material3.darkColorScheme(primary = CinemaMint, background = CinemaBackground, surface = CinemaSurface), content = content)
    }
}

@Composable fun CinemaText(text: String, modifier: Modifier = Modifier, heading: Boolean = false, muted: Boolean = false) {
    val safe = SafeDiagnostics.displayText(text)
    val size = if (heading) if (LocalTelevision.current) 28.sp else 25.sp else if (LocalTelevision.current) 18.sp else 16.sp
    val color = if (muted) Color(0xFFADBCCB) else Color(0xFFF1F6FA)
    if (LocalTelevision.current) androidx.tv.material3.Text(safe, modifier, color = color, fontSize = size, fontWeight = if (heading) FontWeight.SemiBold else FontWeight.Normal)
    else androidx.compose.material3.Text(safe, modifier, color = color, fontSize = size, fontWeight = if (heading) FontWeight.SemiBold else FontWeight.Normal)
}

@Composable fun CinemaAction(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val treatment = modifier.heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused }
        .border(if (focused) 3.dp else 0.dp, if (focused) CinemaMint else Color.Transparent, RoundedCornerShape(12.dp))
    if (LocalTelevision.current) androidx.tv.material3.Button(onClick, treatment, enabled = enabled) { androidx.tv.material3.Text(SafeDiagnostics.displayText(label), fontSize = 18.sp) }
    else androidx.compose.material3.Button(onClick, treatment, enabled = enabled) { androidx.compose.material3.Text(SafeDiagnostics.displayText(label)) }
}

/** Screen-local remembered key is saved with scroll state by the navigation holder. */
@Composable fun restorationFocus(key: String, selected: String, onFocused: (String) -> Unit): Modifier {
    val requester = remember { FocusRequester() }
    LaunchedEffect(selected == key) { if (selected == key) requester.requestFocus() }
    return Modifier.focusRequester(requester).onFocusChanged { if (it.isFocused) onFocused(key) }
}
