package app.kleer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp

/**
 * The Kleer "Window" mark (a screen as a pane of clean glass), drawn at [height]; decorative, so no content
 * description. Drawn in code rather than from res/drawable/kleer_mark.xml so the desktop build shares it.
 * Geometry matches the launcher icon: the 58x44 box at (25,32) of the 108-unit icon grid.
 */
@Composable fun KleerMark(height: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier.height(height).width(height * (58f / 44f))) {
        val unit = size.height / 44f
        withTransform({ scale(unit, unit, pivot = Offset.Zero); translate(-25f, -32f) }) {
            drawRoundRect(MarkFrame, topLeft = Offset(28f, 35f), size = Size(52f, 38f), cornerRadius = CornerRadius(7f), style = Stroke(6f))
            val pane = Path().apply { addRoundRect(RoundRect(31f, 38f, 77f, 70f, CornerRadius(4f))) }
            clipPath(pane) {
                drawPath(streak(44f, 60f, 68f, 52f), MarkGlare, alpha = .9f)
                drawPath(streak(56f, 72f, 75f, 59f), MarkGlare, alpha = .55f)
            }
        }
    }
}

private val MarkFrame = Color(0xFF77E2BB)
private val MarkGlare = Color(0xFFF2F6FA)

/** A slanted streak from the bottom edge (y 72) to the top edge (y 36) of the pane. */
private fun streak(bottomLeft: Float, topLeft: Float, topRight: Float, bottomRight: Float) = Path().apply {
    moveTo(bottomLeft, 72f); lineTo(topLeft, 36f); lineTo(topRight, 36f); lineTo(bottomRight, 72f); close()
}
