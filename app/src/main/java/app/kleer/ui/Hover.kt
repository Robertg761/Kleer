package app.kleer.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon

/** The desktop window can use either layout. Hover never moves focus or changes the current selection. */
internal val LocalDesktopHover = staticCompositionLocalOf { false }

@Composable internal fun Modifier.actionCursor(): Modifier =
    if (LocalDesktopHover.current) pointerHoverIcon(PointerIcon.Hand) else this

/** Clickable and combinedClickable already emit hover interactions over their entire hit target. */
@Composable internal fun InteractionSource.hoverAmount(): State<Float> {
    val over by collectIsHoveredAsState()
    val motion = LocalMotion.current
    return animateFloatAsState(if (over) 1f else 0f,
        if (motion.reduced) snap() else motion.tween(Motion.Micro), label = "hover")
}

/** Draw over the clipped fill, under the label. Keep selected, destructive and keyboard-focused colors distinct. */
@Composable internal fun Modifier.controlHover(interaction: InteractionSource, container: Color, enabled: Boolean,
    pressed: Boolean): Modifier {
    if (!LocalDesktopHover.current) return this
    // The optional phone layout already has Material's hover and press indication.
    if (!LocalTelevision.current) return if (enabled) actionCursor() else this
    // Keep observing while a focusable row is busy. It can finish with the pointer still over it.
    val amount by interaction.hoverAmount()
    if (!enabled) return this
    val tint = when (container) {
        CinemaColors.FocusFill -> CinemaColors.OnLight.copy(alpha = .08f)
        CinemaColors.Accent -> Color.White.copy(alpha = .25f)
        CinemaColors.ErrorContainer -> CinemaColors.Error.copy(alpha = .14f)
        else -> Color.White.copy(alpha = .12f)
    }
    return actionCursor().drawBehind {
        if (amount > 0f && !pressed) drawRect(tint, alpha = amount)
    }
}

@Composable internal fun Modifier.fieldHover(enabled: Boolean): Modifier {
    if (!LocalDesktopHover.current || !enabled) return this
    val interaction = remember { MutableInteractionSource() }
    val amount by interaction.hoverAmount()
    return hoverable(interaction).pointerHoverIcon(PointerIcon.Text).drawBehind {
        if (amount > 0f) drawRect(Color.White, alpha = .045f * amount)
    }
}
