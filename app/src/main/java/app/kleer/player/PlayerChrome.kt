package app.kleer.player

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kleer.ui.*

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
    Box(modifier.size(size)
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
    primary: Boolean = false, enabled: Boolean = true, quiet: Boolean = false, size: ButtonSize = ButtonSize.Regular) {
    CinemaButton(label, onClick, modifier,
        variant = when { primary -> ButtonVariant.Primary; quiet -> ButtonVariant.Ghost; else -> ButtonVariant.Glass },
        size = size, icon = icon, enabled = enabled)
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

/** Rewind, play/pause and forward. The seek step is printed inside the arrows. */
@Composable internal fun PlayerTransport(playing: Boolean, seekSeconds: Long, canSeek: Boolean, onToggle: () -> Unit,
    onRewind: () -> Unit, onForward: () -> Unit, playModifier: Modifier = Modifier, modifier: Modifier = Modifier,
    loading: Boolean = false) {
    val tv = LocalTelevision.current
    val main = if (tv) 76.dp else 64.dp
    val side = if (tv) 58.dp else 52.dp
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(if (tv) 20.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
        // The seek rings are centred in their 24-unit box, so the step sits on the ring's centre with no offset.
        PlayerIconButton(KleerIcons.SeekBack, "Rewind $seekSeconds seconds", onRewind, size = side, iconSize = side * .8f,
            enabled = canSeek && !loading, overlay = "$seekSeconds")
        PlayerIconButton(if (playing) KleerIcons.Pause else Icons.Default.PlayArrow, if (playing) "Pause" else "Play",
            onToggle, playModifier, size = main, iconSize = main * .5f, primary = !loading, enabled = !loading)
        PlayerIconButton(KleerIcons.SeekAhead, "Forward $seekSeconds seconds", onForward, size = side, iconSize = side * .8f,
            enabled = canSeek && !loading, overlay = "$seekSeconds")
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
        .padding(start = if (side) 24.dp else 16.dp, end = if (side) 24.dp + (if (tv) 24.dp else 0.dp) else 16.dp,
            top = if (side) (if (tv) 27.dp else 20.dp) else 10.dp, bottom = if (tv) 27.dp else 16.dp)) {
        if (!side) Box(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 10.dp).size(width = 40.dp, height = 4.dp)
            .clip(CinemaShapes.Pill).background(CinemaColors.OutlineStrong))
        content()
    }
}

/** One menu page: fixed title and closing action, scrolling body (so the last item is never clipped). */
@Composable internal fun PlayerPanelPage(title: String, footerLabel: String, onFooter: () -> Unit, fill: Boolean,
    modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier) {
        CinemaText(title, Modifier.padding(horizontal = 8.dp, vertical = 6.dp), heading = true, maxLines = 2)
        Column(Modifier.weight(1f, fill = fill).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        PlayerPill(footerLabel, null, onFooter, Modifier.fillMaxWidth().padding(top = 8.dp))
    }
}

@Composable internal fun PanelSection(text: String, modifier: Modifier = Modifier) {
    CinemaText(text, modifier.padding(start = 8.dp, top = 12.dp, bottom = 4.dp), style = CinemaStyle.LabelM,
        color = CinemaColors.TextTertiary, semanticHeading = true)
}

/** A menu row. A non-null [selected] makes it a radio choice with a trailing check. */
@Composable internal fun PanelRow(title: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null,
    selected: Boolean? = null, enabled: Boolean = true, supporting: String? = null, trailing: (@Composable () -> Unit)? = null,
    role: Role = if (selected != null) Role.RadioButton else Role.Button) {
    CinemaListRow(title, modifier, supporting = supporting, icon = icon, trailing = trailing, selected = selected,
        enabled = enabled, role = role, onClick = onClick)
}
