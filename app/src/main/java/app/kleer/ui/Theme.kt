package app.kleer.ui

import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.ui.focus.*
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import app.kleer.core.SafeDiagnostics

val LocalTelevision = staticCompositionLocalOf { false }

/** Both libraries have independent content-color locals; provide both deliberately. */
@Composable fun KleerTheme(television: Boolean, content: @Composable () -> Unit) {
    val type = if (television) TvTypography else PhoneTypography
    val m3Type = androidx.compose.material3.Typography(
        displayLarge = type.display, displayMedium = type.display, displaySmall = type.headline,
        headlineLarge = type.headline, headlineMedium = type.headline, headlineSmall = type.titleL,
        titleLarge = type.titleL, titleMedium = type.titleM, titleSmall = type.titleS,
        bodyLarge = type.bodyL, bodyMedium = type.bodyM, bodySmall = type.bodyS,
        labelLarge = type.labelL, labelMedium = type.labelM, labelSmall = type.labelS)
    val colors = androidx.compose.material3.darkColorScheme(
        primary = CinemaColors.Accent, onPrimary = CinemaColors.OnAccent,
        primaryContainer = CinemaColors.AccentContainer, onPrimaryContainer = CinemaColors.Accent,
        secondary = CinemaColors.Accent, onSecondary = CinemaColors.OnAccent,
        secondaryContainer = CinemaColors.AccentContainer, onSecondaryContainer = CinemaColors.TextPrimary,
        background = CinemaColors.Canvas, onBackground = CinemaColors.TextPrimary,
        surface = CinemaColors.Surface2, onSurface = CinemaColors.TextPrimary,
        surfaceVariant = CinemaColors.Surface2, onSurfaceVariant = CinemaColors.TextSecondary,
        surfaceContainerLowest = CinemaColors.Ink, surfaceContainerLow = CinemaColors.Surface1,
        surfaceContainer = CinemaColors.Surface2, surfaceContainerHigh = CinemaColors.Surface3,
        surfaceContainerHighest = CinemaColors.Surface4,
        outline = CinemaColors.OutlineStrong, outlineVariant = CinemaColors.Outline,
        error = CinemaColors.Error, errorContainer = CinemaColors.ErrorContainer, onError = CinemaColors.OnLight,
        scrim = Color.Black)
    val motion = rememberMotionSpec()
    androidx.compose.material3.MaterialTheme(colorScheme = colors, typography = m3Type) {
        androidx.tv.material3.MaterialTheme(colorScheme = androidx.tv.material3.darkColorScheme(
            primary = CinemaColors.Accent, onPrimary = CinemaColors.OnAccent, background = CinemaColors.Canvas,
            onBackground = CinemaColors.TextPrimary, surface = CinemaColors.Surface2, onSurface = CinemaColors.TextPrimary)) {
            CompositionLocalProvider(LocalTelevision provides television, LocalCinemaType provides type, LocalMotion provides motion,
                LocalFocusTrail provides if (television) remember { FocusTrail() } else null,
                androidx.compose.material3.LocalContentColor provides CinemaColors.TextPrimary,
                androidx.tv.material3.LocalContentColor provides CinemaColors.TextPrimary,
                androidx.compose.material3.LocalTextStyle provides type.bodyL) { ProvideShimmerClock(content) }
        }
    }
}

/**
 * The one text primitive. [heading] keeps its historical meaning (a section heading with heading semantics,
 * TitleL) and [muted] selects secondary color; [style] and [color] override both for the full type ramp.
 */
@Composable fun CinemaText(text: String, modifier: Modifier = Modifier, heading: Boolean = false,
    muted: Boolean = false, maxLines: Int = Int.MAX_VALUE, minLines: Int = 1,
    style: CinemaStyle? = null, color: Color? = null, textAlign: TextAlign? = null,
    weight: FontWeight? = null, tabular: Boolean = false, semanticHeading: Boolean = heading) {
    val safe = SafeDiagnostics.displayText(text)
    val type = LocalCinemaType.current
    var resolved = type.of(style ?: if (heading) CinemaStyle.TitleL else CinemaStyle.BodyL)
    if (weight != null) resolved = resolved.copy(fontWeight = weight)
    if (tabular) resolved = resolved.copy(fontFeatureSettings = "tnum")
    // Centred text that can be cut short is laid out across the full width it is given: sized to its own longest line,
    // the last line's "…" was drawn past the text's edge and lost a dot.
    val sized = if (textAlign == TextAlign.Center && maxLines != Int.MAX_VALUE) modifier.fillMaxWidth() else modifier
    val treatment = if (semanticHeading) sized.semantics { heading() } else sized
    androidx.compose.material3.Text(safe, treatment, color = color ?: if (muted) CinemaColors.TextSecondary else CinemaColors.TextPrimary,
        style = resolved, textAlign = textAlign, minLines = minLines, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

/** Source-compatible action: a pill [CinemaButton]. */
@Composable fun CinemaAction(label: String, modifier: Modifier = Modifier, enabled: Boolean = true,
    primary: Boolean = false, selected: Boolean? = null, onClick: () -> Unit) =
    CinemaButton(label, onClick, modifier, if (primary) ButtonVariant.Primary else ButtonVariant.Secondary,
        enabled = enabled, selected = selected)

/** Screen-local remembered key is saved with scroll state by the navigation holder. */
/**
 * Remembers the last focused restorable control inside a content area, so a focus group can re-enter there.
 * Replaces Compose 1.7's focusRestorer(), whose lazy-item pinning can release twice and crash on TV.
 */
class ContentFocusMemory {
    var last: FocusRequester? = null
        set(value) { field = value; usable = null }
    /** Whether [last] can take focus now. Null when whoever set it has no way to tell (then it is tried). */
    var usable: (() -> Boolean)? = null
    /** Where to enter the content area: the remembered control, unless it is on its way out. */
    fun entry(): FocusRequester? = last?.takeIf { usable?.invoke() != false }
}

/**
 * The controls a remote visited last, newest first. A toast that borrows focus for its "Undo" hands it back to the
 * newest one still on screen. Only a television has one.
 */
class FocusTrail {
    private val recent = ArrayDeque<FocusRequester>()
    fun note(requester: FocusRequester) { recent.remove(requester); recent.addFirst(requester); while (recent.size > 8) recent.removeLast() }
    fun forget(requester: FocusRequester) { recent.remove(requester) }
    /** Focuses the newest control that is still attached. False when none is left. */
    fun restore(): Boolean = recent.toList().any { runCatching { it.requestFocus() }.isSuccess }
}
val LocalFocusTrail = staticCompositionLocalOf<FocusTrail?> { null }

/**
 * Puts a focusable control on the [FocusTrail]. Goes before the modifier that makes it focusable.
 *
 * Inside a page it is also what the page's [ContentFocusMemory] remembers, so every button, chip and row is a place
 * Right from the rail returns to. Only posters and a few named controls were; from a Settings row, Left to the rail
 * and Right again started the page over at its first row.
 */
@Composable fun Modifier.focusTrail(): Modifier {
    val trail = LocalFocusTrail.current ?: return this
    val memory = LocalContentFocusMemory.current
    val requester = remember { FocusRequester() }
    val live = remember { TrailLive() }
    return focusRequester(requester).onFocusChanged {
        if (it.isFocused) { trail.note(requester); memory?.let { m -> m.last = requester; m.usable = live::usable } }
    }.then(TrailForget(trail, requester, memory, live))
}
/** The node behind a control on the trail, for asking whether it can still take focus. */
private class TrailLive {
    var node: TrailForgetNode? = null
    fun usable(): Boolean = node?.let { it.isAttached && it.findNearestAncestor(InertKey) == null } == true
}
private data class TrailForget(val trail: FocusTrail, val requester: FocusRequester, val memory: ContentFocusMemory?,
    val live: TrailLive) : ModifierNodeElement<TrailForgetNode>() {
    override fun create() = TrailForgetNode(trail, requester, memory, live)
    override fun update(node: TrailForgetNode) { node.trail = trail; node.requester = requester; node.memory = memory; node.live = live }
}
private class TrailForgetNode(var trail: FocusTrail, var requester: FocusRequester, var memory: ContentFocusMemory?,
    var live: TrailLive) : Modifier.Node(), androidx.compose.ui.node.TraversableNode {
    override val traverseKey: Any = TrailForgetNode::class
    override fun onAttach() { live.node = this }
    // As the node leaves, not in an effect: see [forgetOnDetach].
    override fun onDetach() {
        trail.forget(requester)
        if (memory?.last === requester) memory?.last = null
        if (live.node === this) live.node = null
    }
}
val LocalContentFocusMemory = staticCompositionLocalOf<ContentFocusMemory?> { null }

@Composable fun restorationFocus(key: String, selected: String, onFocused: (String) -> Unit): Modifier {
    val current by rememberUpdatedState(selected)
    return restorationFocus(key, { current }, onFocused)
}

/**
 * [selected] is read only inside an effect, never during composition, so moving focus between restorable items
 * does not recompose every item (and the screen around them) on each D-pad press. Pass `{ focus }`, not `focus`.
 */
@Composable fun restorationFocus(key: String, selected: () -> String, onFocused: (String) -> Unit): Modifier {
    val requester = remember { FocusRequester() }
    val memory = LocalContentFocusMemory.current
    DisposableEffect(requester, memory) { onDispose { if (memory?.last === requester) memory.last = null } }
    // Lazy items are composed before they are placed; requesting focus earlier throws. Wait for placement.
    var placed by remember { mutableStateOf(false) }
    val read by rememberUpdatedState(selected)
    // A page that is leaving keeps its choice for Back to return to, but never takes focus from the page arriving.
    val leaving by rememberUpdatedState(LocalPaneExiting.current)
    LaunchedEffect(placed) {
        if (placed) snapshotFlow { read() == key }.distinctUntilChanged().collect { if (it && !leaving) runCatching { requester.requestFocus() } }
    }
    val latest by rememberUpdatedState(onFocused)
    return remember(key, requester, memory) {
        Modifier.focusRequester(requester).forgetOnDetach(memory, requester).onPlaced { if (!placed) placed = true }
            .onFocusChanged { if (it.isFocused) { latest(key); memory?.last = requester } }
    }
}

/**
 * Forgets a remembered control the moment its node leaves the tree. An effect's onDispose is too late for this: when
 * the focused card is removed (a title taken out of the Library, a section replaced), Android asks Compose to take
 * focus again at the end of the same frame's changes, before effects are disposed, and a focus group's `enter` that
 * still handed out the removed control's requester crashed with "FocusRequester is not initialized".
 */
/** See [ForgetOnDetach]. */
fun Modifier.forgetOnDetach(memory: ContentFocusMemory?, requester: FocusRequester): Modifier =
    if (memory == null) this else this.then(ForgetOnDetach(memory, requester))

private data class ForgetOnDetach(val memory: ContentFocusMemory?, val requester: FocusRequester) : ModifierNodeElement<ForgetOnDetachNode>() {
    override fun create() = ForgetOnDetachNode(memory, requester)
    override fun update(node: ForgetOnDetachNode) { node.memory = memory; node.requester = requester }
}
private class ForgetOnDetachNode(var memory: ContentFocusMemory?, var requester: FocusRequester) : Modifier.Node() {
    override fun onDetach() { if (memory?.last === requester) memory?.last = null }
}

/** True for the leaving copy of a pane while it animates out; its back handlers and effects must stand down. */
val LocalPaneExiting = staticCompositionLocalOf { false }

/**
 * On a television, a control that takes focus in a scrolling page comes to rest clear of the screen's top and bottom
 * edges. The default scroll moves the least it can, which leaves a focused button flush against the edge of the
 * glass, where its focus ring is cut and overscan can hide it.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun TvEdgeMargins(top: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp(24f), bottom: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp(40f), content: @Composable () -> Unit) {
    if (!LocalTelevision.current) content()
    else androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides app.kleer.browse.rememberRowScroll(top, bottom), content = content)
}
