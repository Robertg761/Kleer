@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.kleer.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kleer.core.SafeDiagnostics

enum class ButtonVariant { Primary, Secondary, Glass, Ghost, Danger }
enum class ButtonSize { Compact, Regular, Large }

private class ButtonColors(val container: Color, val content: Color, val border: Color?)

private fun buttonColors(variant: ButtonVariant, selected: Boolean, focusedTv: Boolean, pressed: Boolean, enabled: Boolean): ButtonColors {
    // Switched off while it holds a remote's focus (see cinemaControl): still the focused control, drawn dimmed.
    if (!enabled && focusedTv) return ButtonColors(CinemaColors.FocusFill.copy(alpha = .45f), CinemaColors.OnLight.copy(alpha = .7f), null)
    if (!enabled) return when (variant) {
        ButtonVariant.Ghost -> ButtonColors(Color.Transparent, CinemaColors.TextDisabled, null)
        else -> ButtonColors(CinemaColors.Surface2.copy(alpha = .7f), CinemaColors.TextDisabled, null)
    }
    // A focused button is the bright one on screen. One that deletes or signs out stays red under focus, so OK on it
    // never looks like OK on the safe button beside it.
    if (focusedTv) return ButtonColors(when { variant == ButtonVariant.Danger -> CinemaColors.Error; pressed -> CinemaColors.TextSecondary
        else -> CinemaColors.FocusFill }, CinemaColors.OnLight, null)
    if (selected) return ButtonColors(CinemaColors.AccentContainer, CinemaColors.Accent, CinemaColors.Accent.copy(alpha = .55f))
    return when (variant) {
        ButtonVariant.Primary -> ButtonColors(if (pressed) CinemaColors.AccentBright else CinemaColors.Accent, CinemaColors.OnAccent, null)
        ButtonVariant.Secondary -> ButtonColors(if (pressed) CinemaColors.Surface4 else CinemaColors.Surface3, CinemaColors.TextPrimary, null)
        ButtonVariant.Glass -> ButtonColors(if (pressed) CinemaColors.GlassStrong else CinemaColors.Glass, Color.White, null)
        ButtonVariant.Ghost -> ButtonColors(if (pressed) CinemaColors.Surface3 else Color.Transparent, CinemaColors.TextSecondary, null)
        ButtonVariant.Danger -> ButtonColors(CinemaColors.ErrorContainer, CinemaColors.Error, null)
    }
}

private fun ButtonSize.height(tv: Boolean): Dp = when (this) {
    ButtonSize.Compact -> if (tv) 40.dp else 40.dp
    ButtonSize.Regular -> if (tv) 46.dp else 48.dp
    ButtonSize.Large -> if (tv) 54.dp else 52.dp
}
private fun ButtonSize.padding(tv: Boolean): Dp = when (this) {
    ButtonSize.Compact -> if (tv) 16.dp else 14.dp
    ButtonSize.Regular -> if (tv) 22.dp else 20.dp
    ButtonSize.Large -> if (tv) 28.dp else 24.dp
}
private fun ButtonSize.icon(tv: Boolean): Dp = when (this) {
    ButtonSize.Compact -> 18.dp
    ButtonSize.Regular -> if (tv) 22.dp else 20.dp
    ButtonSize.Large -> if (tv) 26.dp else 24.dp
}

/** Focus and press state for a control, hoisted so colors can be resolved before the modifier chain. */
@Stable class ControlState {
    var focused by mutableStateOf(false)
    /** Drawn as focused without holding focus: a stand-in copy of a screen laid over the real one while it fades. */
    var looksFocused = false
    internal val shownFocused: Boolean get() = focused || looksFocused
    val interaction = MutableInteractionSource()
}

@Composable fun rememberControlState(): ControlState = remember { ControlState() }

/**
 * Shared interaction shell for buttons, chips and rows: one focusable clickable node, TV focus inverts the
 * fill to near-white and lifts with a spring; phone keyboard focus draws an accent ring; press darkens.
 */
@Composable fun Modifier.cinemaControl(state: ControlState, shape: Shape, container: Color, border: Color?,
    enabled: Boolean, role: Role, selected: Boolean?, onClick: () -> Unit, focusScale: Float = 1.05f,
    glow: Boolean = true, onLongClick: (() -> Unit)? = null, onLongClickLabel: String? = null,
    busy: Boolean = false): Modifier {
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    // Phones draw the accent ring only for keyboard/D-pad navigation, never after a programmatic touch-mode focus.
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val pressed by state.interaction.collectIsPressedAsState()
    // TV focus swaps the fill (dark to near-white) and the caller's content color (light to dark) together. A faded
    // fill under an instantly swapped label left the text unreadable for several frames on every D-pad move, which
    // read as flicker; the spring lift below carries the motion instead.
    val fill by animateColorAsState(container, if (tv) snap() else motion.tween(Motion.Short), label = "control fill")
    val scale by animateFloatAsState(if (state.shownFocused && tv) (if (pressed) focusScale - .03f else focusScale) else 1f,
        motion.spring(if (state.focused) Motion.FocusIn else Motion.FocusOut), label = "control scale")
    // A television control that is switched off while it holds focus (a button gone busy, an arrow at the end of its
    // list) keeps the focus and ignores OK until focus moves on. A disabled clickable cannot hold focus: it used to
    // drop it, the window handed focus to the first control on screen (usually Back), and an impatient second OK
    // left the screen.
    val keepsFocus = tv && !enabled && state.focused
    val live = enabled || keepsFocus
    val indication = if (tv || (busy && LocalDesktopHover.current)) null else LocalIndication.current
    val click = if (enabled) onClick else NoPress
    val longClick = if (enabled) onLongClick else onLongClick?.let { NoPress }
    return this
        .focusTrail()
        .onFocusChanged { state.focused = it.isFocused }
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .then(if (state.shownFocused && tv && glow) Modifier.shadow(12.dp, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black) else Modifier)
        .then(if (state.focused && !tv && keyboard) Modifier.border(2.dp, CinemaColors.Accent, shape) else Modifier)
        .clip(shape)
        .drawBehind { drawRect(fill) }
        .controlHover(state.interaction, container, enabled && !busy, pressed)
        .then(border?.let { Modifier.border(1.dp, it, shape) } ?: Modifier)
        .semantics { if (selected != null) this.selected = selected; if (keepsFocus) disabled() }
        .okPressBeganHere()
        .then(if (longClick == null) Modifier.clickable(interactionSource = state.interaction,
            indication = indication, enabled = live, role = role, onClick = click)
        else Modifier.holdToAct(enabled, click, longClick).combinedClickable(interactionSource = state.interaction,
            indication = indication, enabled = live, role = role,
            onLongClickLabel = onLongClickLabel, onLongClick = longClick, onClick = click))
}

private val NoPress: () -> Unit = {}

/**
 * OK acts only for a press that began on this control. A key that went down somewhere else can move focus here before it
 * comes up: OK on a TV player paused long enough to have let its player go starts the video again, and the loading
 * screen's Cancel takes focus at once. Compose's click on key-up would then press Cancel with the same press and leave
 * for the source list. The release (and any repeats) of such a press is taken here and does nothing.
 */
@Composable private fun Modifier.okPressBeganHere(): Modifier {
    val down = remember { mutableSetOf<Key>() }
    return onFocusChanged { if (!it.isFocused) down.clear() }.onPreviewKeyEvent { event ->
        if (event.key !in OK_KEYS) false
        else when (event.type) {
            KeyEventType.KeyDown -> if (event.nativeKeyEvent.repeatCount == 0) { down += event.key; false } else event.key !in down
            KeyEventType.KeyUp -> !down.remove(event.key)
            else -> false
        }
    }
}
private val OK_KEYS = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

/**
 * A remote's OK held down is the long press. The key is taken whole so that letting go after a hold is not also a
 * press: a short press acts when the key comes up, a hold acts once when the key first repeats. Touch is unaffected.
 */
@Composable internal fun Modifier.holdToAct(enabled: Boolean, onClick: () -> Unit, onLongClick: () -> Unit): Modifier {
    val held = remember { booleanArrayOf(false, false) } // [down seen, long press done]
    val click by rememberUpdatedState(onClick)
    val longClick by rememberUpdatedState(onLongClick)
    return onPreviewKeyEvent { event ->
        if (!enabled || event.key !in setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)) false
        else {
            when (event.type) {
                KeyEventType.KeyDown -> {
                    if (event.nativeKeyEvent.repeatCount == 0) { held[0] = true; held[1] = false }
                    else if (held[0] && !held[1]) { held[1] = true; longClick() }
                }
                KeyEventType.KeyUp -> {
                    if (held[0] && !held[1]) click()
                    held[0] = false; held[1] = false
                }
            }
            true
        }
    }
}

@Composable fun CinemaButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    variant: ButtonVariant = ButtonVariant.Secondary, size: ButtonSize = ButtonSize.Regular,
    icon: ImageVector? = null, trailingIcon: ImageVector? = null, enabled: Boolean = true,
    selected: Boolean? = null, role: Role = Role.Button, looksFocused: Boolean = false) {
    val tv = LocalTelevision.current
    val state = rememberControlState()
    state.looksFocused = looksFocused
    val pressed by state.interaction.collectIsPressedAsState()
    val colors = buttonColors(variant, selected == true, state.shownFocused && tv, pressed, enabled)
    val large = LocalDensity.current.fontScale >= 1.5f
    val shape = if (large) CinemaShapes.L else CinemaShapes.Pill
    Row(modifier.touchTarget().heightIn(min = size.height(tv))
        .cinemaControl(state, shape, colors.container, colors.border, enabled, role, selected, onClick)
        .padding(horizontal = size.padding(tv), vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        val glyph = if (selected == true) Icons.Default.Check else icon
        glyph?.let { Icon(it, null, Modifier.size(size.icon(tv)), tint = colors.content) }
        CinemaText(label, style = if (size == ButtonSize.Compact) CinemaStyle.LabelM else CinemaStyle.LabelL,
            color = colors.content, maxLines = if (large) 2 else 1)
        trailingIcon?.let { Icon(it, null, Modifier.size(size.icon(tv)), tint = colors.content) }
    }
}

/** Icon-only circular button. Always provide [contentDescription]; tests and TalkBack rely on it. */
@Composable fun CinemaIconButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, variant: ButtonVariant = ButtonVariant.Glass, size: ButtonSize = ButtonSize.Regular,
    enabled: Boolean = true, iconScale: Float = 1f) {
    val tv = LocalTelevision.current
    val state = rememberControlState()
    val pressed by state.interaction.collectIsPressedAsState()
    val colors = buttonColors(variant, false, state.focused && tv, pressed, enabled)
    Box(modifier.touchTarget().size(size.height(tv))
        .cinemaControl(state, CinemaShapes.Circle, colors.container, colors.border, enabled, Role.Button, null, onClick, focusScale = 1.1f)
        .semantics { this.contentDescription = SafeDiagnostics.displayText(contentDescription) },
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(size.icon(tv) * iconScale), tint = colors.content)
    }
}

/** Filter pill. Selected state: accent container, check glyph, `selected` semantics. */
@Composable fun CinemaChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
    icon: ImageVector? = null, enabled: Boolean = true, role: Role = Role.Button) {
    val tv = LocalTelevision.current
    val state = rememberControlState()
    val pressed by state.interaction.collectIsPressedAsState()
    val c = when {
        !enabled -> ButtonColors(Color.Transparent, CinemaColors.TextDisabled, CinemaColors.Outline)
        state.focused && tv -> ButtonColors(CinemaColors.FocusFill, CinemaColors.OnLight, null)
        selected -> ButtonColors(CinemaColors.AccentContainer, CinemaColors.Accent, CinemaColors.Accent.copy(alpha = .5f))
        else -> ButtonColors(if (pressed) CinemaColors.Surface3 else CinemaColors.Surface1, CinemaColors.TextSecondary, CinemaColors.Outline)
    }
    Row(modifier.touchTarget().heightIn(min = if (tv) 40.dp else 36.dp)
        .cinemaControl(state, CinemaShapes.Pill, c.container, c.border, enabled, role, selected, onClick, focusScale = 1.06f)
        .padding(horizontal = if (tv) 16.dp else 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        val glyph = if (selected) Icons.Default.Check else icon
        glyph?.let { Icon(it, null, Modifier.size(16.dp), tint = c.content) }
        CinemaText(label, style = CinemaStyle.LabelM, color = c.content, maxLines = 1,
            weight = if (selected) FontWeight.SemiBold else null)
    }
}

/** Small uppercase badge for qualities, certification, states. */
enum class BadgeTone { Neutral, Accent, Outline, Warning, Scrim }

@Composable fun CinemaBadge(text: String, modifier: Modifier = Modifier, tone: BadgeTone = BadgeTone.Outline) {
    val (fill, fg, line) = when (tone) {
        BadgeTone.Neutral -> Triple(CinemaColors.Surface4, CinemaColors.TextPrimary, null)
        BadgeTone.Accent -> Triple(CinemaColors.AccentContainer, CinemaColors.Accent, null)
        BadgeTone.Outline -> Triple(Color.Transparent, CinemaColors.TextSecondary, CinemaColors.OutlineStrong)
        BadgeTone.Warning -> Triple(CinemaColors.WarningContainer, CinemaColors.Warning, null)
        BadgeTone.Scrim -> Triple(Color.Black.copy(alpha = .62f), Color.White, null)
    }
    Box(modifier.clip(RoundedCornerShape(5.dp)).background(fill)
        .then(line?.let { Modifier.border(1.dp, it, RoundedCornerShape(5.dp)) } ?: Modifier)
        .padding(horizontal = 6.dp, vertical = 2.dp)) {
        CinemaText(text.uppercase(), style = CinemaStyle.LabelS, color = fg, maxLines = 1)
    }
}
