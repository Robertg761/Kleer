package app.kleer.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kleer.ui.*
import kotlinx.coroutines.launch

/** Safe-area-aware horizontal gutter: TV overscan is roughly 48 dp, phones 20 dp. */
@Composable internal fun playerGutter(): Dp = if (LocalTelevision.current) 48.dp else 20.dp

/**
 * Circular icon control with a visible-to-accessibility text label. The label is exposed as the node's
 * text (not just a description) so the control reads and is found the way a labelled button is.
 */
@Composable internal fun PlayerIconButton(icon: ImageVector, label: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, size: Dp = 48.dp, iconSize: Dp = 24.dp, primary: Boolean = false,
    enabled: Boolean = true, overlay: String? = null) {
    val tv = LocalTelevision.current
    val state = rememberControlState()
    val pressed by state.interaction.collectIsPressedAsState()
    val focusedTv = state.focused && tv
    val container: Color; val content: Color
    when {
        !enabled -> { container = CinemaColors.Surface2.copy(alpha = .7f); content = CinemaColors.TextDisabled }
        focusedTv -> { container = if (pressed) CinemaColors.TextSecondary else CinemaColors.FocusFill; content = CinemaColors.OnLight }
        primary -> { container = if (pressed) CinemaColors.AccentBright else CinemaColors.Accent; content = CinemaColors.OnAccent }
        else -> { container = if (pressed) CinemaColors.GlassStrong else CinemaColors.Glass; content = Color.White }
    }
    Box(modifier.touchTarget().size(size)
        .cinemaControl(state, CinemaShapes.Circle, container, null, enabled, Role.Button, null, onClick, focusScale = 1.1f)
        .semantics { text = AnnotatedString(label) },
        contentAlignment = Alignment.Center) {
        Crossfade(icon, animationSpec = LocalMotion.current.tween(Motion.Short), label = "player icon") {
            Icon(it, null, Modifier.size(iconSize), tint = content)
        }
        // The digits are decoration; the button already announces "Rewind 10 seconds".
        if (overlay != null) CinemaText(overlay, Modifier.clearAndSetSemantics { }, style = CinemaStyle.LabelS, color = content,
            weight = FontWeight.Bold, tabular = true)
    }
}

/** Text pill with a leading glyph, for the secondary actions. */
@Composable internal fun PlayerPill(label: String, icon: ImageVector?, onClick: () -> Unit, modifier: Modifier = Modifier,
    primary: Boolean = false, enabled: Boolean = true, quiet: Boolean = false, size: ButtonSize = ButtonSize.Regular,
    looksFocused: Boolean = false) {
    CinemaButton(label, onClick, modifier,
        variant = when { primary -> ButtonVariant.Primary; quiet -> ButtonVariant.Ghost; else -> ButtonVariant.Glass },
        size = size, icon = icon, enabled = enabled, looksFocused = looksFocused)
}

/** Material "screen rotation" glyph, which material-icons-core does not ship. */
private val RotateIcon: ImageVector by lazy {
    ImageVector.Builder("ScreenRotation", 24.dp, 24.dp, 24f, 24f).addPath(PathParser().parsePathString(
        "M16.48,2.52c3.27,1.55 5.61,4.72 5.97,8.48h1.5C23.44,4.84 18.29,0 12,0l-0.66,0.03 3.81,3.81 1.33,-1.32zM10.23,1.75c-0.59,-0.59 -1.54,-0.59 -2.12,0L1.75,8.11c-0.59,0.59 -0.59,1.54 0,2.12l12.02,12.02c0.59,0.59 1.54,0.59 2.12,0l6.36,-6.36c0.59,-0.59 0.59,-1.54 0,-2.12L10.23,1.75zM14.83,21.19L2.81,9.17l6.36,-6.36 12.02,12.02 -6.36,6.36zM7.52,21.48C4.25,19.94 1.91,16.76 1.55,13L0.05,13C0.56,19.16 5.71,24 12,24l0.66,-0.03 -3.81,-3.81 -1.33,1.32z"
    ).toNodes(), fill = SolidColor(Color.Black)).build()
}

/**
 * Title row. The back arrow is the one way out (leave playback); "Hide controls" only tucks the overlay away and so
 * wears a chevron rather than an X. [showTitle] is false while the preparing layer already shows the title large.
 */
@Composable internal fun PlayerTopBar(title: String, episode: String?, sleepLabel: String?, onBack: () -> Unit,
    onPictureInPicture: (() -> Unit)?, onHide: () -> Unit, modifier: Modifier = Modifier,
    showTitle: Boolean = true, rotateLabel: String? = null, onRotate: (() -> Unit)? = null) {
    val tv = LocalTelevision.current
    val gutter = playerGutter()
    Row(modifier.fillMaxWidth().background(CinemaScrims.playerTop)
        .padding(start = gutter, end = gutter, top = if (tv) 27.dp else 12.dp, bottom = 28.dp),
        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        PlayerIconButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", onBack, size = 44.dp, iconSize = 22.dp)
        Column(Modifier.weight(1f).padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (showTitle) {
                CinemaText(title.ifBlank { "Now playing" }, style = CinemaStyle.TitleM, maxLines = 1)
                if (!episode.isNullOrBlank()) CinemaText(episode, style = CinemaStyle.BodyS, color = CinemaColors.TextSecondary, maxLines = 1)
            }
        }
        if (sleepLabel != null) Row(Modifier.height(44.dp).clip(CinemaShapes.Pill).background(CinemaColors.Glass)
            .padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(KleerIcons.Bedtime, null, Modifier.size(18.dp), tint = CinemaColors.Accent)
            CinemaText(sleepLabel, style = CinemaStyle.LabelM, maxLines = 1, tabular = true)
        }
        if (onRotate != null && rotateLabel != null) PlayerIconButton(RotateIcon, rotateLabel, onRotate, size = 44.dp, iconSize = 22.dp)
        onPictureInPicture?.let {
            PlayerIconButton(KleerIcons.PictureInPicture, "Picture in picture", it, size = 44.dp, iconSize = 22.dp)
        }
        PlayerIconButton(Icons.Default.KeyboardArrowDown, "Hide controls", onHide, size = 44.dp, iconSize = 24.dp)
    }
}

/**
 * The television overlay: one strip along the bottom edge and nothing else on the picture. The title shares its line
 * with a few small round actions, and the timeline below holds focus, so OK pauses and Left/Right seek at once
 * without first finding a button. [quiet] (a seek that began with the overlay hidden) leaves only the timeline.
 * [actions] wraps each control in the modifier it is handed to show that control's name beside the row while focused.
 */
@Composable internal fun TvPlayerBar(title: String, episode: String?, quiet: Boolean, paused: Boolean, elapsed: () -> String,
    trailing: () -> String, previewing: Boolean, modifier: Modifier = Modifier, notes: @Composable ColumnScope.() -> Unit = {},
    actions: @Composable RowScope.(named: (String) -> Modifier) -> Unit, timeline: @Composable (Modifier) -> Unit) {
    val motion = LocalMotion.current
    var hint by remember { mutableStateOf<String?>(null) }
    val named: (String) -> Modifier = { name ->
        Modifier.onFocusChanged { focus -> if (focus.isFocused) hint = name else if (hint == name) hint = null }
    }
    Box(modifier.fillMaxWidth()) {
        // Cached: focus springs and the timeline redraw this strip, and a gradient costs a TV's GPU a full blended pass
        // on every one of those frames.
        Box(Modifier.matchParentSize().cachedLayer().background(CinemaScrims.playerBar))
        Column(Modifier.fillMaxWidth().padding(start = playerGutter(), end = playerGutter(), top = 40.dp, bottom = 27.dp)) {
            AnimatedVisibility(!quiet, enter = fadeIn(motion.tween(Motion.Short)) + expandVertically(motion.tween(Motion.Short)),
                exit = fadeOut(motion.tween(Motion.Micro)) + shrinkVertically(motion.tween(Motion.Short))) {
                Column(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    notes()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(Modifier.weight(1f)) {
                            if (title.isNotBlank()) CinemaText(title, style = CinemaStyle.TitleM, maxLines = 1)
                            if (!episode.isNullOrBlank()) CinemaText(episode, style = CinemaStyle.BodyS,
                                color = CinemaColors.TextSecondary, maxLines = 1)
                        }
                        // The focused action's name. It takes its own slot, so nothing shifts as focus moves.
                        Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            hint?.let { CinemaText(it, Modifier.padding(end = 4.dp).clearAndSetSemantics { }, style = CinemaStyle.LabelM,
                                color = CinemaColors.TextSecondary, maxLines = 1) }
                            actions(named)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                // What OK will do, as on a button: pause while playing, play while paused. Shown the other way round
                // (the current state) it read as "paused" during playback.
                Icon(if (paused) Icons.Default.PlayArrow else KleerIcons.Pause, null, Modifier.size(18.dp),
                    tint = if (paused) CinemaColors.TextPrimary else CinemaColors.TextSecondary)
                Clock(elapsed, if (previewing) CinemaColors.Accent else CinemaColors.TextPrimary, Modifier.padding(start = 8.dp))
                timeline(Modifier.weight(1f))
                Clock(trailing, CinemaColors.TextSecondary)
            }
        }
    }
}

/** A time that ticks. It reads [text] itself, so each tick recomposes these few characters and nothing around them. */
@Composable private fun Clock(text: () -> String, color: Color, modifier: Modifier = Modifier) {
    val now = text()
    if (now.isNotEmpty()) CinemaText(now, modifier, style = CinemaStyle.LabelM, tabular = true, maxLines = 1, color = color)
}

/**
 * The touch transport, in the middle of the picture where a thumb expects it: rewind, play/pause and forward on dark
 * glass discs that read over any frame. The play glyph turns into the pause glyph (and back) in place, a soft ring
 * leaves the button each time [pulse] changes (a play or pause asked for by touch), and the seek arrows give a small
 * turn in their direction when pressed. The seek step is printed inside the arrows.
 */
@Composable internal fun PlayerCenterTransport(playing: Boolean, seekSeconds: Long, canSeek: Boolean, pulse: Int,
    onToggle: () -> Unit, onRewind: () -> Unit, onForward: () -> Unit, modifier: Modifier = Modifier,
    playModifier: Modifier = Modifier, main: Dp = 72.dp, side: Dp = 52.dp, gap: Dp = 36.dp) {
    val motion = LocalMotion.current
    val ring = remember { Animatable(1f) }
    LaunchedEffect(pulse) {
        if (pulse > 0 && !motion.reduced) {
            ring.snapTo(0f)
            ring.animateTo(1f, tween(215, easing = Motion.Decelerate))
        }
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
        CenterSeekDisc(false, seekSeconds, canSeek, onRewind, side)
        CenterDisc(if (playing) "Pause" else "Play", onToggle, main, playModifier.drawBehind {
            val progress = ring.value
            if (progress < 1f) drawCircle(Color.White.copy(alpha = .30f * (1f - progress)), size.minDimension / 2f * (1f + .5f * progress))
        }) { tint ->
            AnimatedContent(playing, transitionSpec = {
                (fadeIn(motion.tween(Motion.Short, easing = Motion.Decelerate)) +
                    scaleIn(motion.tween(150, easing = Motion.Decelerate), initialScale = if (motion.reduced) 1f else .85f)) togetherWith
                    (fadeOut(motion.tween(Motion.Micro, easing = Motion.Linear)) +
                        scaleOut(motion.tween(Motion.Short, easing = Motion.Accelerate), targetScale = if (motion.reduced) 1f else .85f)) using SizeTransform(clip = false)
            }, contentAlignment = Alignment.Center, label = "play pause") { isPlaying ->
                Icon(if (isPlaying) KleerIcons.Pause else Icons.Default.PlayArrow, null, Modifier.size(main * .5f), tint = tint)
            }
        }
        CenterSeekDisc(true, seekSeconds, canSeek, onForward, side)
    }
}

/** One disc of the touch transport: dark glass with a hairline edge, and a slight give under the finger. */
@Composable private fun CenterDisc(label: String, onClick: () -> Unit, size: Dp, modifier: Modifier = Modifier,
    enabled: Boolean = true, content: @Composable BoxScope.(tint: Color) -> Unit) {
    val motion = LocalMotion.current
    val state = rememberControlState()
    val pressed by state.interaction.collectIsPressedAsState()
    val give by animateFloatAsState(if (pressed && enabled) .9f else 1f, motion.spring(Motion.Press), label = "disc press")
    Box(modifier.size(size).graphicsLayer { scaleX = give; scaleY = give }
        .cinemaControl(state, CinemaShapes.Circle, Color.Black.copy(alpha = if (pressed) .62f else .46f),
            Color.White.copy(alpha = if (enabled) .16f else .08f), enabled, Role.Button, null, onClick, focusScale = 1.08f)
        .semantics { text = AnnotatedString(label) },
        contentAlignment = Alignment.Center) { content(if (enabled) Color.White else CinemaColors.TextDisabled) }
}

@Composable private fun CenterSeekDisc(forward: Boolean, seconds: Long, enabled: Boolean, onSeek: () -> Unit, size: Dp) {
    val motion = LocalMotion.current
    val scope = rememberCoroutineScope()
    val turn = remember { Animatable(0f) }
    CenterDisc(if (forward) "Forward $seconds seconds" else "Rewind $seconds seconds", {
        onSeek()
        if (!motion.reduced) scope.launch {
            turn.snapTo(if (forward) 32f else -32f)
            turn.animateTo(0f, spring(dampingRatio = .5f, stiffness = 420f))
        }
    }, size, enabled = enabled) { tint ->
        // The seek rings are centred in their 24-unit box, so the step sits on the ring's centre with no offset.
        Icon(if (forward) KleerIcons.SeekAhead else KleerIcons.SeekBack, null,
            Modifier.size(size * .76f).graphicsLayer { rotationZ = turn.value }, tint = tint)
        // The digits are decoration; the button already announces "Rewind 10 seconds".
        CinemaText("$seconds", Modifier.clearAndSetSemantics { }, style = CinemaStyle.LabelS, color = tint,
            weight = FontWeight.Bold, tabular = true)
    }
}

/** Elapsed on the left, the mode-dependent counterpart on the right, tabular so digits never jitter. */
@Composable internal fun SeekTimes(left: String, right: String, previewing: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        CinemaText(left, style = CinemaStyle.BodyS, tabular = true, maxLines = 1, weight = FontWeight.Medium,
            color = if (previewing) CinemaColors.Accent else CinemaColors.TextPrimary)
        CinemaText(right, style = CinemaStyle.BodyS, tabular = true, maxLines = 1, color = CinemaColors.TextSecondary)
    }
}

/** Centered progress pill for resolving, buffering and torrent-peer states. It never takes layout space. */
@Composable internal fun PlayerBusyChip(text: String, modifier: Modifier = Modifier) {
    Row(modifier.clip(CinemaShapes.Pill).background(Color.Black.copy(alpha = .62f))
        .border(1.dp, CinemaColors.Outline, CinemaShapes.Pill).padding(start = 16.dp, end = 22.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(22.dp), color = CinemaColors.Accent, strokeWidth = 2.5.dp,
            trackColor = CinemaColors.ProgressTrack)
        Crossfade(text, animationSpec = LocalMotion.current.tween(Motion.Short), label = "busy text") {
            CinemaText(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.LabelL, maxLines = 2)
        }
    }
}

/** Failure, stopped and ended states: a calm card in the middle of the picture. */
@Composable internal fun PlayerCenterCard(modifier: Modifier = Modifier, compact: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.widthIn(max = 520.dp).clip(CinemaShapes.Xl).background(CinemaColors.Surface3.copy(alpha = .94f))
        .border(1.dp, CinemaColors.Outline, CinemaShapes.Xl).verticalScroll(rememberScrollState())
        .padding(horizontal = if (compact) 20.dp else 28.dp, vertical = if (compact) 16.dp else 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 16.dp),
        content = content)
}

/** Panel for the next episode when playback ends. Compact drops the card chrome so short landscape screens fit. */
@Composable internal fun UpNextCard(label: String, modifier: Modifier = Modifier, compact: Boolean = false) {
    Column(modifier.fillMaxWidth().clip(CinemaShapes.L).background(CinemaColors.Surface2)
        .padding(horizontal = 18.dp, vertical = if (compact) 8.dp else 14.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        CinemaText("Up next", style = CinemaStyle.LabelM, color = CinemaColors.Accent)
        CinemaText(label, style = if (compact) CinemaStyle.TitleS else CinemaStyle.TitleM, maxLines = if (compact) 1 else 2,
            textAlign = TextAlign.Center)
    }
}

/**
 * Menu chrome. On TV (or any wide landscape) a full-height side panel; on a phone a bottom sheet. The surface stays
 * put while pages slide inside it.
 */
@Composable internal fun PlayerPanelSurface(side: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val tv = LocalTelevision.current
    val shape = if (side) RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp) else RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    Column(modifier.clip(shape).background(CinemaColors.Surface3).border(1.dp, CinemaColors.Outline, shape)
        .padding(start = if (tv) 12.dp else if (side) 24.dp else 16.dp, end = if (tv) 36.dp else if (side) 24.dp else 16.dp,
            top = if (side) (if (tv) 24.dp else 20.dp) else 10.dp, bottom = if (tv) 24.dp else 16.dp)) {
        if (!side) Box(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 10.dp).size(width = 40.dp, height = 4.dp)
            .clip(CinemaShapes.Pill).background(CinemaColors.OutlineStrong))
        content()
    }
}

/**
 * One menu page: fixed title and closing action, scrolling body (so the last item is never clipped). A television has
 * no closing button: the remote's Back does that, and a button would be one more stop at the end of every list.
 */
@Composable internal fun PlayerPanelPage(title: String, footerLabel: String, onFooter: () -> Unit, fill: Boolean,
    modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val tv = LocalTelevision.current
    Column(modifier) {
        if (tv) CinemaText(title, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = CinemaStyle.TitleM,
            semanticHeading = true, maxLines = 2)
        // Phone: the way out sits in the header (an X, or a back arrow on a sub-page), like the Episodes panel. A Close
        // bar at the bottom took the room of two rows, and landscape showed 4 of 11 (issue #56).
        else Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val closes = footerLabel == "Close"
            if (!closes) PlayerIconButton(Icons.AutoMirrored.Filled.ArrowBack, footerLabel, onFooter, size = 40.dp, iconSize = 20.dp)
            CinemaText(title, Modifier.weight(1f).padding(horizontal = if (closes) 8.dp else 0.dp, vertical = 6.dp), heading = true, maxLines = 2)
            if (closes) PlayerIconButton(Icons.Default.Close, footerLabel, onFooter, size = 40.dp, iconSize = 20.dp)
        }
        Column(Modifier.weight(1f, fill = fill).verticalScroll(rememberScrollState()).padding(vertical = if (tv) 0.dp else 4.dp),
            verticalArrangement = Arrangement.spacedBy(if (tv) 2.dp else 0.dp), content = content)
    }
}

@Composable internal fun PanelSection(text: String, modifier: Modifier = Modifier) {
    CinemaText(text, modifier.padding(start = if (LocalTelevision.current) 12.dp else 8.dp, top = 12.dp, bottom = 4.dp), style = CinemaStyle.LabelM,
        color = CinemaColors.TextTertiary, semanticHeading = true)
}

/** A menu row. A non-null [selected] makes it a radio choice with a trailing check. */
/** An on/off setting in the player's menus: the same switch for every toggle (issue #24). */
@Composable internal fun PanelSwitchRow(title: String, checked: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier,
    icon: ImageVector? = null, supporting: String? = null) {
    PanelRow(title, onToggle, modifier.semantics { toggleableState = if (checked) ToggleableState.On else ToggleableState.Off },
        icon = icon, role = Role.Switch, supporting = supporting,
        trailing = { Switch(checked = checked, onCheckedChange = null, colors = SwitchDefaults.colors(
            checkedThumbColor = CinemaColors.OnAccent, checkedTrackColor = CinemaColors.Accent,
            checkedBorderColor = CinemaColors.Accent, uncheckedThumbColor = CinemaColors.TextSecondary,
            uncheckedTrackColor = CinemaColors.Surface2, uncheckedBorderColor = CinemaColors.OutlineStrong)) })
}

@Composable internal fun PanelRow(title: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null,
    selected: Boolean? = null, enabled: Boolean = true, supporting: String? = null, trailing: (@Composable () -> Unit)? = null,
    role: Role = if (selected != null) Role.RadioButton else Role.Button,
    /** False for a row that acts at once (Stop, Lock controls): a chevron promises another page. */
    opens: Boolean = true) {
    // Dense everywhere: over video every row covers picture. On a phone a row keeps a 48dp touch target.
    val tv = LocalTelevision.current
    CinemaListRow(title, if (tv) modifier else modifier.heightIn(min = 48.dp), supporting = supporting, icon = icon, trailing = trailing,
        selected = selected, enabled = enabled, role = role, chevron = opens && selected == null, dense = true, onClick = onClick)
}
