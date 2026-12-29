package app.kleer.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.geometry.CornerRadius
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------------------------
// Pane and section hosts
// ---------------------------------------------------------------------------------------------

/** Returning to the previous destination reverses the push, including nested feature routes. */
private fun AnimatedContentTransitionScope<String>.paneTransition(tv: Boolean, reduced: Boolean, back: Boolean, travel: Int): ContentTransform {
    val forward = !back
    val transform = when {
        reduced -> fadeIn(tween(75)) togetherWith fadeOut(tween(1, delayMillis = 75))
        tv && back -> fadeIn(tween(1)) togetherWith (fadeOut(tween(155)) +
            scaleOut(tween(185, easing = Motion.Decelerate), targetScale = 1.012f))
        tv -> (fadeIn(tween(180, easing = Motion.Decelerate)) +
            scaleIn(tween(210, easing = Motion.Decelerate), initialScale = .985f)) togetherWith
            fadeOut(tween(1, delayMillis = 180))
        forward -> (fadeIn(tween(175, easing = Motion.Decelerate)) +
            slideInHorizontally(tween(215, easing = Motion.Decelerate)) { minOf(it / 20, travel) }) togetherWith
            fadeOut(tween(1, delayMillis = 215))
        else -> fadeIn(tween(1)) togetherWith (fadeOut(tween(150)) +
            slideOutHorizontally(tween(175, easing = Motion.Standard)) { minOf(it / 20, travel) })
    }
    // The deeper screen is above; on Back the leaving one stays above while it fades.
    return transform.using(null).apply { targetContentZIndex = if (forward) 1f else 0f }
}

/**
 * Pane level host. Playback never lives in here: video owns its composition outside every animated layer.
 * The leaving copy is inert from its first exiting frame, so focus, touch and accessibility only ever see
 * the incoming screen.
 */
@Composable internal fun PaneHost(pane: String, modifier: Modifier = Modifier, content: @Composable AnimatedContentScope.(String) -> Unit) {
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    val travel = with(androidx.compose.ui.platform.LocalDensity.current) { 20.dp.roundToPx() }
    val history = remember { mutableListOf<String>() }
    val back = remember(pane) {
        val returning = pane == "root" || pane in history
        if (pane == "root") history.clear()
        else if (returning) history.subList(history.lastIndexOf(pane), history.size).clear()
        history.add(pane)
        if (history.size > 24) history.removeAt(0)
        returning
    }
    AnimatedContent(pane, modifier.fillMaxSize(), label = "pane", transitionSpec = { paneTransition(tv, motion.reduced, back, travel) }) { destination ->
        val exiting = isExiting()
        Box(Modifier.fillMaxSize().inert(exiting)) {
            CompositionLocalProvider(LocalPaneExiting provides exiting) { content(destination) }
        }
    }
}

/**
 * Section level host. A fade-through that never dips: the incoming section fades in over the outgoing one, which
 * stays fully drawn (and inert) until the new one is opaque, so a tab switch never flashes the backdrop or a
 * loading state. Rail and top bar stay put.
 */
@Composable internal fun SectionHost(section: String, modifier: Modifier = Modifier, content: @Composable AnimatedContentScope.(String) -> Unit) {
    val motion = LocalMotion.current
    val rise = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.roundToPx() }
    AnimatedContent(section, modifier.fillMaxSize(), label = "section", transitionSpec = {
        val transform: ContentTransform = if (motion.reduced) fadeIn(tween(100)) togetherWith fadeOut(tween(1, delayMillis = 100))
        else (fadeIn(tween(200, easing = Motion.Decelerate)) +
            slideInVertically(tween(200, easing = Motion.Decelerate)) { minOf(it / 40, rise) }) togetherWith
            fadeOut(tween(1, delayMillis = 200))
        transform.apply { targetContentZIndex = 1f }
    }) { destination -> Box(Modifier.fillMaxSize().inert(isExiting())) { content(destination) } }
}

/**
 * The leaving copy of an [AnimatedContent] re-runs its lambda with the newest outer state. Anything that
 * selects identity (what to render, which saved-state key) must stay what it was when the copy was created.
 */
@Composable internal fun <T> AnimatedVisibilityScope.frozenWhileExiting(value: T): T {
    val exiting = isExiting()
    val held = remember { arrayOf<Any?>(value) }
    if (!exiting) held[0] = value
    @Suppress("UNCHECKED_CAST") return held[0] as T
}

// ---------------------------------------------------------------------------------------------
// TV rail
// ---------------------------------------------------------------------------------------------

/** Width the collapsed rail reserves; non-Home sections are padded by it, Home draws its art underneath. */
internal val TvRailCollapsed = 88.dp
internal val TvRailExpanded = 252.dp

/** Left inset a full-bleed screen must keep clear of the collapsed rail. Zero outside the TV shell. */
internal val LocalRailInset = compositionLocalOf { 0.dp }

/** The rail item of the section on screen, for a control whose Left must reach the rail. Null outside the TV shell. */
internal val LocalSectionRail = staticCompositionLocalOf<FocusRequester?> { null }

@Immutable internal class RailItem(val name: String, val icon: ImageVector)

/** The profile this device is watching as, shown on the TV rail and the phone top bar to switch from. */
@Immutable internal data class RailProfile(val name: String, val color: Int, /** The account has other profiles to switch to. */ val several: Boolean = true)

internal val RailItems = listOf(
    RailItem("Home", Icons.Default.Home), RailItem("Search", Icons.Default.Search),
    RailItem("Library", KleerIcons.VideoLibrary), RailItem("Addons", KleerIcons.Extension),
    RailItem("Settings", Icons.Default.Settings))

/**
 * Slim icon rail that grows to show labels while focus or the pointer is inside it. It overlays the content rather than
 * shoving it. The current section is marked by an accent bar and tinted pill; focus is the white fill, so the
 * two can never be confused. Labels stay composed (clipped and transparent when collapsed).
 */
@Composable internal fun TvRail(selected: String, requesters: Map<String, FocusRequester>, onSelect: (String) -> Unit,
    onPreviewKey: (String, KeyEvent) -> Boolean, onFocusWithin: (Boolean) -> Unit, contentFocus: FocusRequester? = null,
    onItemFocused: (String) -> Unit = {}, profile: RailProfile? = null, onProfile: () -> Unit = {},
    profileFocus: FocusRequester? = null, modifier: Modifier = Modifier) {
    val motion = LocalMotion.current
    var within by remember { mutableStateOf(false) }
    // Track the whole rail so moving through the spaces between items keeps the labels open.
    val hover = if (LocalDesktopHover.current) remember { MutableInteractionSource() } else null
    val over = hover?.collectIsHoveredAsState()?.value == true
    val progress = animateFloatAsState(if (within || over) 1f else 0f, motion.tween(Motion.Medium), label = "rail expansion")
    Box(modifier.fillMaxHeight()
        .then(if (hover != null) Modifier.hoverable(hover) else Modifier)
        .layout { measurable, constraints ->
            val width = lerp(TvRailCollapsed, TvRailExpanded, progress.value).roundToPx()
            val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
            layout(width, placeable.height) { placeable.place(0, 0) }
        }
        .drawBehind {
            // The collapsed column is an opaque plate with a soft edge, so icons never sit on posters. Expanded, the
            // labels sit on a long eased fade instead of a wider plate: a hard edge across the hero sliced its words.
            val collapsed = TvRailCollapsed.toPx()
            val edge = 16.dp.toPx()
            drawRect(CinemaColors.Canvas, size = Size(collapsed - edge, size.height))
            drawRect(Brush.horizontalGradient(listOf(CinemaColors.Canvas, Color.Transparent), startX = collapsed - edge, endX = collapsed),
                topLeft = Offset(collapsed - edge, 0f), size = Size(edge, size.height))
            val p = progress.value
            if (p > .01f) {
                val end = size.width + 420.dp.toPx() * p
                val c = CinemaColors.Canvas
                drawRect(Brush.horizontalGradient(0f to c.copy(alpha = p), size.width / end to c.copy(alpha = .97f * p),
                    (size.width + 160.dp.toPx() * p) / end to c.copy(alpha = .72f * p), 1f to Color.Transparent,
                    startX = 0f, endX = end), size = Size(end, size.height))
            }
        }) {
        Column(Modifier.fillMaxSize().onFocusChanged { within = it.hasFocus; onFocusWithin(it.hasFocus) }
            .focusGroup().verticalScroll(rememberScrollState()).padding(vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RailBrand(progress)
            Spacer(Modifier.height(20.dp))
            if (profile != null) {
                RailProfileEntry(profile, progress, (if (profileFocus != null) Modifier.focusRequester(profileFocus) else Modifier)
                    .then(if (contentFocus != null) Modifier.focusProperties { right = contentFocus } else Modifier)
                    .onFocusChanged { if (it.isFocused) onItemFocused("Profile") }, onProfile)
                Spacer(Modifier.height(4.dp))
            }
            RailItems.forEach { item ->
                RailEntry(item, selected == item.name, progress,
                    Modifier.focusRequester(requesters.getValue(item.name))
                        // The rail overlays the content, so geometry alone cannot find the way in: go to the content group,
                        // which restores its last focus or its first item.
                        .then(if (contentFocus != null) Modifier.focusProperties { right = contentFocus } else Modifier)
                        .onFocusChanged { if (it.isFocused) onItemFocused(item.name) }
                        .onPreviewKeyEvent { onPreviewKey(item.name, it) }) { onSelect(item.name) }
            }
        }
    }
}

@Composable private fun RailBrand(progress: State<Float>) {
    Row(Modifier.padding(start = 32.dp).clearAndSetSemantics { }, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { KleerMark(27.dp) }
        Text("KLEER", Modifier.padding(start = 14.dp).requiredWidth(120.dp).graphicsLayer { alpha = progress.value },
            style = WordmarkStyle, color = CinemaColors.Accent, maxLines = 1)
    }
}

/** Who's watching, at the top of the rail like the big apps: OK opens "Who's watching?". */
@Composable private fun RailProfileEntry(profile: RailProfile, progress: State<Float>, modifier: Modifier, onClick: () -> Unit) {
    val state = rememberControlState()
    val focused = state.focused
    // With nobody to switch to, the entry is still the way to add someone.
    val hint = if (profile.several) "Switch profile" else "Add a profile"
    Box(Modifier.fillMaxWidth().height(52.dp)) {
        Row(Modifier.padding(start = 24.dp, end = 12.dp).fillMaxWidth().height(52.dp).then(modifier)
            .semantics { contentDescription = "Profile: ${profile.name}. $hint" }
            .cinemaControl(state, CinemaShapes.Pill, if (focused) CinemaColors.FocusFill else Color.Transparent, null, true, Role.Button,
                null, onClick, focusScale = 1.03f, glow = false)
            .padding(start = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            app.kleer.account.ProfileAvatar(profile.name, profile.color, 34.dp)
            Column(Modifier.padding(start = 12.dp).requiredWidth(150.dp).graphicsLayer { alpha = progress.value }) {
                CinemaText(profile.name, style = CinemaStyle.LabelL, color = if (focused) CinemaColors.OnLight else CinemaColors.TextPrimary, maxLines = 1)
                CinemaText(hint, style = CinemaStyle.Caption,
                    color = if (focused) CinemaColors.OnLight.copy(alpha = .7f) else CinemaColors.TextTertiary, maxLines = 1)
            }
        }
    }
}

@Composable private fun RailEntry(item: RailItem, current: Boolean, progress: State<Float>, modifier: Modifier, onClick: () -> Unit) {
    val motion = LocalMotion.current
    val state = rememberControlState()
    val focused = state.focused
    val container = when { focused -> CinemaColors.FocusFill; current -> CinemaColors.AccentContainer; else -> Color.Transparent }
    val content = when { focused -> CinemaColors.OnLight; current -> CinemaColors.Accent; else -> CinemaColors.TextSecondary }
    val bar by animateFloatAsState(if (current) 1f else 0f, motion.tween(Motion.Medium, easing = Motion.Decelerate), label = "current bar")
    Box(Modifier.fillMaxWidth().height(52.dp)) {
        Box(Modifier.align(Alignment.CenterStart).padding(start = 12.dp).size(4.dp, 26.dp)
            .graphicsLayer { alpha = bar; scaleY = bar }.clip(CinemaShapes.Pill).background(CinemaColors.Accent))
        Row(Modifier.padding(start = 24.dp, end = 12.dp).fillMaxWidth().height(52.dp).then(modifier)
            .cinemaControl(state, CinemaShapes.Pill, container, null, true, Role.Tab, current, onClick, focusScale = 1.03f, glow = false)
            .padding(start = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(item.icon, null, Modifier.size(26.dp), tint = content)
            CinemaText(item.name, Modifier.padding(start = 16.dp).requiredWidth(150.dp).graphicsLayer { alpha = progress.value },
                style = CinemaStyle.LabelL, color = content, maxLines = 1)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Phone top bar
// ---------------------------------------------------------------------------------------------

/** Height of the bar content, excluding the status bar inset it also covers. */
internal val PhoneTopBarContent = 52.dp

/**
 * Transparent over the hero with a soft top scrim; once content scrolls under it the scrim gives way to a solid
 * background and hairline. It pads for the status bar itself so heroes can bleed under it.
 */
@Composable internal fun CinemaTopBar(scrolled: Boolean, onAddons: () -> Unit, modifier: Modifier = Modifier,
    profile: RailProfile? = null, onProfile: () -> Unit = {}) {
    val motion = LocalMotion.current
    val solid = animateFloatAsState(if (scrolled) 1f else 0f, motion.tween(Motion.Medium), label = "top bar")
    Row(modifier.fillMaxWidth()
        .drawBehind {
            val s = solid.value
            if (s < .99f) drawRect(CinemaScrims.topBar, alpha = 1f - s)
            if (s > .01f) {
                drawRect(CinemaColors.Canvas, alpha = s)
                drawRect(CinemaColors.Outline.copy(alpha = s), topLeft = Offset(0f, size.height - 1.dp.toPx()), size = Size(size.width, 1.dp.toPx()))
            }
        }
        .windowInsetsPadding(WindowInsets.statusBars)
        .height(PhoneTopBarContent).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.clearAndSetSemantics { contentDescription = "Kleer" }, verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            KleerMark(20.dp)
            Text("KLEER", style = WordmarkStyle, color = CinemaColors.Accent, maxLines = 1)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CinemaButton("Addons", onAddons, variant = if (scrolled) ButtonVariant.Ghost else ButtonVariant.Glass,
                size = ButtonSize.Compact, icon = KleerIcons.Extension)
            // A 32dp avatar in a 48dp touch target: nudged so the avatar, not its target, keeps the bar's 20dp margin.
            if (profile != null) Box(Modifier.offset(x = 8.dp).size(48.dp).clip(CinemaShapes.Circle)
                .actionCursor()
                .clickable(role = Role.Button, onClickLabel = "Switch profile", onClick = onProfile)
                .semantics { contentDescription = "Profile: ${profile.name}" }, contentAlignment = Alignment.Center) {
                app.kleer.account.ProfileAvatar(profile.name, profile.color, 32.dp)
            }
        }
    }
}
