package androidx.tv.material3

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier

/** The TV Material tree only re-provides colors the app already sets through Material 3; on desktop it is a pass-through. */
class ColorScheme internal constructor()

fun darkColorScheme(primary: Color = Color.Unspecified, onPrimary: Color = Color.Unspecified, background: Color = Color.Unspecified,
    onBackground: Color = Color.Unspecified, surface: Color = Color.Unspecified, onSurface: Color = Color.Unspecified) = ColorScheme()

@Composable fun MaterialTheme(colorScheme: ColorScheme = ColorScheme(), content: @Composable () -> Unit) = content()

val LocalContentColor = androidx.compose.material3.LocalContentColor

@Composable fun Text(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified) =
    androidx.compose.material3.Text(text, modifier, color = color)
