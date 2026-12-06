package app.kleer.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout

/**
 * On a touch screen, reserves at least [CinemaMetrics.minTarget] (48dp) around a control that draws smaller, such
 * as a 36dp chip or a 40dp icon button, and centres the control in it. Compose then accepts a tap anywhere in that
 * space as a tap on the control, so the visual size can stay compact. A remote has no fingers: TV is unchanged.
 */
@Composable fun Modifier.touchTarget(): Modifier {
    if (LocalTelevision.current) return this
    val min = cinemaMetrics().minTarget
    return layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val minPx = min.roundToPx()
        val width = maxOf(placeable.width, minPx.coerceAtMost(constraints.maxWidth))
        val height = maxOf(placeable.height, minPx.coerceAtMost(constraints.maxHeight))
        layout(width, height) { placeable.place((width - placeable.width) / 2, (height - placeable.height) / 2) }
    }
}
