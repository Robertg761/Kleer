@file:OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
package app.kleer.browse

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.kleer.core.*
import app.kleer.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

private const val FeaturedFocusKey = "featured"
/** The second action opens Details for resumed titles and toggles Save otherwise. */
private const val FeaturedSecondaryFocusKey = "featured:secondary"
private fun onBillboard(key: String) = key == FeaturedFocusKey || key == FeaturedSecondaryFocusKey || key == "featured-save"
/**
 * Home's cards that are laid out now, by focus key. The billboard takes up the title of the card last focused, and
 * Down from it goes back to that card: by position alone it went to the first card of the row, whichever card's
 * title was showing.
 */
private val LocalHomeCards = staticCompositionLocalOf<MutableMap<String, FocusRequester>?> { null }
/** The control Home last had focus on, even while it is not to take focus back (see [HomeScreen]'s rail return). */
private val LocalHomeLastFocus = staticCompositionLocalOf<(() -> String)?> { null }
private val TvPosterWidth = 120.dp
private val TvPosterSlot = TvPosterWidth * 1.5f + 28.dp

// ---------------------------------------------------------------------------------------------
// Home
// ---------------------------------------------------------------------------------------------

/**
 * Everything the home rows need that is not layout. One holder keeps the TV and phone layouts in step. It is
 * rebuilt only when the catalog state changes: saved focus is read through [focusKey] and written through
 * [onFocusKey], and the hero follows focus through [onHeroFocus], none of which should recompose a shelf.
 */
@Stable private class HomeEnv(
    val state: BrowseUiState, val model: BrowseViewModel, val television: Boolean, val gutterStart: Dp, val gutterEnd: Dp,
    val focusKey: () -> String, val onFocusKey: (String) -> Unit, val showProvider: Boolean,
    val onOpen: (String, String) -> Unit, val onResume: ((LibraryEntry) -> Unit)?, val onChooseEpisode: (LibraryEntry) -> Unit,
    val onHeroFocus: (HeroTitle) -> Unit,
    val onAddons: () -> Unit, val spotlitKey: () -> String = { "" }, val onUserKey: () -> Unit = {},
    val onClearProgress: ((LibraryEntry) -> Unit)? = null) {
    fun withHeroFocus(onHeroFocus: (HeroTitle) -> Unit) = HomeEnv(state, model, television, gutterStart, gutterEnd, focusKey,
        onFocusKey, showProvider, onOpen, onResume, onChooseEpisode, onHeroFocus, onAddons, spotlitKey, onUserKey, onClearProgress)

    fun episodeAction(entry: LibraryEntry): (() -> Unit)? {
        if (entry.type != "series") return null
        return {
            // A mouse can click a different card from the one holding keyboard focus.
            if (television) { onUserKey(); onFocusKey(resumeFocusKey(entry)) }
            onChooseEpisode(entry)
        }
    }
}

@Composable fun HomeScreen(incoming: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit, onResume: ((LibraryEntry) -> Unit)? = null,
    resetFocus: Boolean = false, onScrolled: (Boolean) -> Unit = {},
    onChooseEpisode: (LibraryEntry) -> Unit = { onOpen(it.type, it.id) },
    /** Removes a title's place from Continue watching (the shell stops its playback first); the core's own call when absent. */
    onClearProgress: ((LibraryEntry) -> Unit)? = null, onAddons: () -> Unit) {
    // Opening a catalog (a shelf's "See all") swaps the shelves for that catalog a frame before Home goes: Home keeps
    // showing its own shelves, so the card that was pressed (and its row's place) is still there for Back to return to.
    val held = remember { arrayOfNulls<BrowseUiState>(1) }
    val snapshot = if (incoming.discovering) held[0] ?: incoming else incoming.also { held[0] = it }
    // Keep each retry attached to its provider while the core temporarily clears errors during loading.
    val lastFailures = remember { mutableMapOf<String, CatalogRow>() }
    val host = app.kleer.features.LocalFeatureHost.current
    val recent = host?.recent?.takeIf { host.recentProfile == host.env.profileId && !app.kleer.features.kids.KidsGate.kidsNow() }.orEmpty().filter { app.kleer.features.kids.KidsGate.shows(it.type, it.id) }
    val tidy = app.kleer.features.preference(app.kleer.features.Comfort.stale)
    val lastItems = remember(host?.env?.profileId, app.kleer.features.kids.KidsGate.kidsNow()) { mutableMapOf<String, CatalogRow>() }
    val state = remember(snapshot, recent, tidy, lastItems) {
        val shelves = if (recent.isEmpty()) emptyList() else listOf(CatalogRow("kleer:recent", "kleer", "", "recent", "Recently viewed", recent, false))
        val sorted = recentProgress(snapshot.library, tidy, System.currentTimeMillis())
        snapshot.copy(library = sorted + snapshot.library.filterNot { it.canResume }, catalogRows = shelves + snapshot.catalogRows.map { row ->
            val cached = lastItems[row.key]
            if (!app.kleer.features.kids.KidsGate.kidsNow() && row.loading && row.items.isEmpty() && cached != null && cached.addonKey == row.addonKey)
                return@map row.copy(items = cached.items)
            val previous = lastFailures[row.key]
            if (row.loading && row.items.isEmpty() && previous?.addonKey == row.addonKey)
                row.copy(error = previous.error) else row
        })
    }
    SideEffect {
        lastItems.clear()
        state.catalogRows.filter { it.items.isNotEmpty() }.associateByTo(lastItems) { it.key }
        lastFailures.clear()
        state.catalogRows.filter { it.error != null && it.items.isEmpty() }.associateByTo(lastFailures) { it.key }
    }
    var focus by rememberSaveable { mutableStateOf("") }
    // The card whose title the billboard took up last. Kept with the focus, so a billboard action that opened that
    // title's page comes back to the same title and not to whichever one the rotation is on.
    var spotlit by rememberSaveable { mutableStateOf("") }
    // Coming back to Home (Back from a film, from a title page) the control that held focus takes it again, but it
    // may not be the first to have it: the shell, or the window when the page's focused button goes, hands focus to
    // whatever is nearest the top left, and a card found that way used to replace the saved one, so Back from a
    // shelf card landed on another shelf. Until the saved control has focus, what else reports it is only noted.
    // It has a moment to take focus back; if it is gone (the film was finished), focus stays where it was put.
    var restoring by remember { mutableStateOf(focus.isNotEmpty()) }
    val stray = remember { arrayOfNulls<String>(1) }
    val endRestore = remember { {
        if (restoring) {
            restoring = false
            stray[0]?.let { held -> focus = held; if (!onBillboard(held)) spotlit = held }
        }
    } }
    LaunchedEffect(Unit) { if (restoring) { delay(2_000); endRestore() } }
    // The leaving copy of Home is still composed while the next screen fades in. Focus that passes through it then
    // (its focused card is removed before the next screen has taken focus) says nothing about where the viewer was.
    val leaving by rememberUpdatedState(LocalPaneExiting.current)
    val resetting by rememberUpdatedState(resetFocus)
    // An explicit return to the rail (Back to Home, or from a screen the rail opened) supersedes saved content focus,
    // including rows that are still loading and will enter composition after the rail gains focus. The saved control
    // is only parked, not forgotten: Right from the rail goes back to it (it used to go to the first card).
    var parked by remember { mutableStateOf(false) }
    LaunchedEffect(resetFocus) {
        if (resetFocus) { parked = true; restoring = false }
    }
    val television = LocalTelevision.current
    val featured = remember(state.catalogRows, state.library) {
        // Keep artless entries in Continue watching, where they do not leave a full-screen blank backdrop.
        val next = state.library.firstOrNull { it.canResume }?.toHero(state)
            ?.takeUnless { it.backdrop.isNullOrBlank() && it.poster.isNullOrBlank() }
        (listOfNotNull(next) + featuredTitles(state.catalogRows)).distinctBy { it.type to it.id }.take(5)
    }
    val showProvider = remember(state.addons) { state.addons.count { it.enabled && it.catalogs.isNotEmpty() } > 1 }
    val railInset = LocalRailInset.current
    val gutter = cinemaMetrics().gutter
    // Read through lambdas so a focus move never recomposes the screen, only the item that gained it.
    val focusKey = remember { { if (resetting || parked) "" else focus } }
    val lastFocus = remember { { focus } }
    // Opening a catalog (a shelf's "See all") swaps the shelves for that catalog a frame before the section changes:
    // the focused card goes, focus falls to another card, and that is not where the viewer was either.
    val discovering by rememberUpdatedState(state.discovering)
    val onFocusKey = remember { { key: String ->
        when {
            leaving || discovering -> Unit
            restoring && key != focus -> stray[0] = key
            else -> { focus = key; parked = false; restoring = false; if (!onBillboard(key)) spotlit = key }
        }
    } }
    val spotlitKey = remember { { spotlit } }
    val latestOpen by rememberUpdatedState(onOpen)
    val latestResume by rememberUpdatedState(onResume)
    val latestChooseEpisode by rememberUpdatedState(onChooseEpisode)
    val latestAddons by rememberUpdatedState(onAddons)
    val open = remember { { type: String, id: String -> latestOpen(type, id) } }
    val resume: ((LibraryEntry) -> Unit)? = if (onResume == null) null else remember { { entry: LibraryEntry -> latestResume?.invoke(entry); Unit } }
    val chooseEpisode = remember { { entry: LibraryEntry -> latestChooseEpisode(entry) } }
    val addons = remember { { latestAddons() } }
    val latestClear by rememberUpdatedState(onClearProgress)
    val clearProgress: (LibraryEntry) -> Unit = remember { { entry -> latestClear?.invoke(entry) ?: model.clearProgress(entry) } }
    val env = remember(state, model, television, railInset, gutter, showProvider, resume == null) {
        HomeEnv(state, model, television,
            gutterStart = if (television) railInset + 20.dp else gutter, gutterEnd = if (television) 48.dp else gutter,
            focusKey = focusKey, onFocusKey = onFocusKey, showProvider = showProvider, onOpen = open, onResume = resume,
            onChooseEpisode = chooseEpisode, onHeroFocus = {}, onAddons = addons, spotlitKey = spotlitKey, onUserKey = endRestore, onClearProgress = clearProgress)
    }
    // After a successful retry, transfer the remote to a recovered title only if it is still on Retry.
    LaunchedEffect(state.catalogRows) {
        val key = focus
        if (television && !parked && key.startsWith("retry:")) {
            val provider = key.removePrefix("retry:")
            val rows = state.catalogRows.filter { it.addonKey == provider }
            if (rows.none { it.items.isEmpty() && (it.error != null || it.loading) }) {
                rows.firstOrNull { it.items.isNotEmpty() }?.let { focus = it.cardFocusKey(it.items.first()) }
            }
        }
    }
    val cards = remember { mutableMapOf<String, FocusRequester>() }
    CompositionLocalProvider(LocalHomeCards provides cards, LocalHomeLastFocus provides lastFocus) {
        if (television) TvHome(env, featured) else PhoneHome(env, featured, onScrolled)
    }
}

private fun typeNoun(type: String): String = when (val t = type.trim().lowercase()) {
    "movie" -> "Movies"
    "series" -> "Series"
    "tv" -> "TV"
    "channel" -> "Channels"
    "anime" -> "Anime"
    "other", "" -> ""
    else -> t.replace('_', ' ').replace('-', ' ').split(' ').filter { it.isNotEmpty() }
        .joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
}

private val CatalogPrefix = Regex("""^catalogs?\b[\s·:\-]*""", RegexOption.IGNORE_CASE)
private val GenericCatalogNames = setOf("", "catalog", "catalogs", "channel", "channels", "default", "browse", "all", "videos", "movies", "series", "movie", "tv")

/** A shelf title as a person would say it, and whether the catalog name carried no meaning of its own. */
@Immutable internal class ShelfTitle(val heading: String, val generic: Boolean)

/**
 * "Popular" + movie is "Popular Movies"; raw provider names such as "Catalog Channel" or "Last videos" are
 * mapped to plain words instead of leaking their schema. The addon name is never part of the title.
 */
internal fun shelfTitle(name: String, type: String): ShelfTitle {
    val noun = typeNoun(type)
    val base = name.trim().replace(CatalogPrefix, "").trim()
    val lower = base.lowercase()
    val renamed = when (lower) {
        "last videos", "latest videos" -> if (type.trim().lowercase() == "series") "Latest episodes" else "Latest videos"
        "calendar videos" -> "Upcoming episodes"
        else -> null
    }
    if (renamed != null) return ShelfTitle(renamed, false)
    if (lower in GenericCatalogNames) return ShelfTitle(noun.ifEmpty { "Titles" }, true)
    val named = base.replaceFirstChar(Char::uppercase)
    val singular = noun.removeSuffix("s").lowercase()
    val already = noun.isEmpty() || lower.contains(noun.lowercase()) || (singular.length > 2 && lower.contains(singular))
    return ShelfTitle(if (already) named else "$named $noun", false)
}

private fun rowEyebrow(row: CatalogRow) = shelfTitle(row.name, row.type).heading

/** Up to five distinct titles from the first catalog, preferring those with real backdrops. */
private fun featuredTitles(rows: List<CatalogRow>): List<HeroTitle> {
    val row = rows.firstOrNull { it.key != "kleer:recent" && it.items.isNotEmpty() && app.kleer.features.FeatureRows.feedsHero(it) } ?: return emptyList()
    val eyebrow = rowEyebrow(row)
    val items = row.items.distinctBy { it.type to it.id }
    val withArt = items.filter { it.background != null }
    return (if (withArt.size >= 2) withArt else items).take(5).map { it.toHero(eyebrow) }
}

private val EpisodeId = Regex("""^.+:(\d+):(\d+)$""")

/**
 * The resume action's label. It names the episode and the time left, like the cards do, and an episode not really
 * begun (the core moves a finished series on to the next one at its first millisecond) reads "Play", not "Resume".
 */
internal fun resumeLabel(entry: LibraryEntry): String {
    val episode = episodeCaption(entry)
    if (entry.positionMs < 60_000) return if (episode != null) "Play $episode" else "Resume"
    val left = remainingLabel(entry) ?: return resumeFromLabel(entry.positionMs).let { label ->
        if (episode != null) label.replaceFirst("Resume", "Resume $episode") else label }
    return if (episode != null) "Resume $episode · $left" else "Resume · $left"
}

/**
 * "42m left" for a title in progress. An episode not begun has none: the length the core holds for it is still the
 * finished episode's, and with episodes of unequal length the card promised "18m left" of a ten-minute one.
 */
internal fun remainingLabel(entry: LibraryEntry): String? = remainingLabel(entry.positionMs, entry.currentDurationMs)

/** How far into its video a title is, for a progress bar; null when the video's length is not known. */
internal fun progressFraction(entry: LibraryEntry): Float? =
    if (entry.canResume && entry.currentDurationMs > 0) (entry.positionMs.toFloat() / entry.currentDurationMs).coerceIn(0f, 1f) else null

internal fun episodeCaption(entry: LibraryEntry): String? {
    if (entry.type != "series") return null
    val match = entry.videoId?.let(EpisodeId::matchEntire) ?: return null
    return "S${match.groupValues[1]} E${match.groupValues[2]}"
}

private val MetahubPoster = Regex("""^(https://images\.metahub\.space)/poster/[a-z]+/([^/]+)/img$""")

/**
 * The backdrop that goes with a Cinemeta poster. A title in progress that no shelf on Home happens to list has only
 * its poster, and the billboard then kept the previous title's picture behind this one's name.
 */
internal fun backdropForPoster(poster: String?): String? =
    poster?.let(MetahubPoster::matchEntire)?.let { "${it.groupValues[1]}/background/medium/${it.groupValues[2]}/img" }

/** The billboard's version of a Continue watching card, with what a shelf on Home knows about the title. */
private fun LibraryEntry.toHero(state: BrowseUiState): HeroTitle =
    toHero(state.catalogRows.firstNotNullOfOrNull { row -> row.items.firstOrNull { it.id == id && it.type == type } })

private fun resumeFocusKey(entry: LibraryEntry) = "resume:${entry.titleKey}"

// A title can appear in several rows, and a mixed row can contain a film and series with the same id.
private fun CatalogRow.cardPrefix() = "card:${key.length}:$key:"
internal fun CatalogRow.cardFocusKey(item: MediaItem) = cardPrefix() + item.titleKey

/** The billboard title a card proposes when it gains focus, found again from that card's focus key. */
internal fun heroForCard(key: String, state: BrowseUiState): HeroTitle? {
    if (key.isEmpty() || onBillboard(key)) return null
    if (key.startsWith("resume:")) return state.library.firstOrNull { it.canResume && resumeFocusKey(it) == key }?.toHero(state)
    for (row in state.catalogRows) if (key.startsWith(row.cardPrefix())) {
        row.items.firstOrNull { row.cardFocusKey(it) == key }?.let { return it.toHero(shelfTitle(row.name, row.type).heading) }
    }
    return null
}

private fun LibraryEntry.toHero(catalog: MediaItem?): HeroTitle {
    val base = catalog?.toHero(null)
    return HeroTitle(key = resumeFocusKey(this), id = id, type = type, name = name.trim().ifEmpty { "Untitled" },
        backdrop = base?.backdrop ?: backdropForPoster(poster), poster = poster ?: base?.poster, logo = base?.logo, synopsis = base?.synopsis,
        facts = base?.facts ?: MetaFacts(), eyebrow = listOfNotNull("Up next", episodeCaption(this), remainingLabel(this)).joinToString(" · "), resume = this)
}

@Composable private fun rememberIsResumed(): Boolean {
    val owner = LocalLifecycleOwner.current
    var resumed by remember(owner) { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, _ -> resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return resumed
}

/** True while TalkBack (or another touch-exploration service) is on: content must not change on its own then. */
@Composable private fun rememberTouchExploration(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager }
    var on by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { on = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return on
}

/**
 * Focus restoration for one item, keyed by [key]. Whether this item is the saved one is read inside a snapshot
 * flow, so saved focus changing never recomposes the item (or the shelf around it); focus is requested only
 * once the item has been placed, because lazy items attach after effects run.
 */
@Composable private fun restoreFocus(key: String, saved: () -> String, onFocused: (String) -> Unit): Modifier {
    val requester = remember { FocusRequester() }
    // On a television the content area enters at the control it remembers: Right from the rail goes back to the card
    // that was left, and coming back to Home the shell's first focus goes straight to the saved control (it is named
    // here as soon as it is placed) instead of passing through another one first.
    val memory = LocalContentFocusMemory.current
    val cards = LocalHomeCards.current
    val last = LocalHomeLastFocus.current
    DisposableEffect(requester, memory, cards, key) { onDispose {
        if (memory?.last === requester) memory.last = null
        if (cards?.get(key) === requester) cards.remove(key)
    } }
    var placed by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(onFocused)
    val read by rememberUpdatedState(saved)
    LaunchedEffect(placed) {
        if (placed) snapshotFlow { read() == key }.distinctUntilChanged().collect { if (it) runCatching { requester.requestFocus() } }
    }
    return Modifier.focusRequester(requester).forgetOnDetach(memory, requester).onPlaced {
        if (!placed) {
            placed = true
            cards?.put(key, requester)
            if (memory != null && androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { (last ?: read)() } == key) memory.last = requester
        }
    }.onFocusChanged { if (it.isFocused) { memory?.last = requester; latest(key) } }
}

/**
 * Minimal-distance scroll for a horizontal row nested inside the pivoting list, kept inside the row's own gutters.
 * A TV row runs under the rail, so "in view" has to mean clear of [lead] and [trail]: measured against the bare
 * viewport, the first card came back to rest behind the rail after a trip along the row.
 */
internal class RowScroll(private val lead: Float, private val trail: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val start = lead.coerceIn(0f, containerSize / 2)
        val end = (containerSize - trail).coerceAtLeast(start)
        val trailing = offset + size
        return when {
            offset >= start && trailing <= end -> 0f
            offset < start && trailing > end -> 0f
            kotlin.math.abs(offset - start) < kotlin.math.abs(trailing - end) -> offset - start
            else -> trailing - end
        }
    }
}

@Composable internal fun rememberRowScroll(start: Dp, end: Dp): RowScroll {
    val density = LocalDensity.current
    return remember(start, end, density) { with(density) { RowScroll(start.toPx(), end.toPx()) } }
}

/** Vertical focus pins the focused shelf's poster row at a fixed height instead of wherever it first fit. */
private class ShelfPivot(private val pivot: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        if (kotlin.math.abs(offset - pivot) < 1f) 0f else offset - pivot
}

/**
 * Soft top edge for a list that slides under the hero copy. A plain gradient painted over the edge in the canvas
 * colour: no offscreen layer, so it costs one rectangle instead of compositing the whole list every frame.
 */
private fun Modifier.topFade(height: Dp): Modifier = drawWithContent {
    drawContent()
    val h = height.toPx()
    drawRect(Brush.verticalGradient(listOf(CinemaColors.Canvas.copy(alpha = .9f), Color.Transparent), 0f, h), size = Size(size.width, h))
}

// ----- TV ------------------------------------------------------------------------------------

/** Write-only channel from the shelves to the hero: a poster gaining focus proposes its title. */
@Stable private class HeroFocus {
    var pending by mutableStateOf<HeroTitle?>(null)
}

/**
 * Hero on top, shelves below. The hero follows the focused poster after a short dwell, so every shelf has its
 * titles, artwork and synopsis up in the hero instead of under each poster. Hero state lives in [TvHero], so
 * focus moving across posters recomposes the hero and the focused card, never the shelf list.
 */
@Composable private fun TvHome(env: HomeEnv, featured: List<HeroTitle>) {
    val rows = rememberLazyListState()
    val heroFocus = remember { HeroFocus() }
    val shelfEnv = remember(env, heroFocus) { env.withHeroFocus { heroFocus.pending = it } }
    // A press of the remote ends the wait for the saved control: from then on focus is where the viewer puts it.
    BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) env.onUserKey(); false }) {
        val rowsNeeded = 12.dp + 46.dp + TvPosterSlot + 8.dp
        val infoHeight = minOf(maxHeight * .46f, maxHeight - rowsNeeded).coerceIn(190.dp, 300.dp)
        // The hero is composed ahead of the list so the primary action is the first thing focus search enters.
        TvHero(featured, heroFocus, env, infoHeight, maxHeight * .76f, rows)
        val pivotPx = with(LocalDensity.current) { 58.dp.toPx() }
        CompositionLocalProvider(LocalBringIntoViewSpec provides remember(pivotPx) { ShelfPivot(pivotPx) }) {
            // Only one shelf fits under the billboard, so the next one down was not laid out when Down was pressed:
            // focus search composed it on the spot, and its row handed focus to a card at the far edge (Down from the
            // first card of a shelf landed on the seventh of the next). The list is laid out a shelf further than the
            // screen ([lookahead]); the shelf pivot does not depend on the list's height.
            val beyond = TvPosterSlot + 64.dp
            LazyColumn(Modifier.fillMaxSize().padding(top = infoHeight).lookahead(beyond), state = rows,
                verticalArrangement = Arrangement.spacedBy(cinemaMetrics().shelfGap),
                contentPadding = PaddingValues(top = 12.dp, bottom = 27.dp + beyond)) { homeRows(shelfEnv) }
        }
    }
}

@Composable private fun BoxScope.TvHero(featured: List<HeroTitle>, heroFocus: HeroFocus, env: HomeEnv, infoHeight: Dp, heroHeight: Dp, rows: LazyListState) {
    val reduced = LocalMotion.current.reduced
    val resumed = rememberIsResumed()
    val exploring = rememberTouchExploration()
    var index by rememberSaveable { mutableIntStateOf(0) }
    var ctaFocused by remember { mutableStateOf(false) }
    // Back on Home, the billboard is on the title it was showing: that of the card last focused, as it is now.
    var spotlight by remember { mutableStateOf(heroForCard(env.spotlitKey(), env.state)) }
    // A card's title takes the billboard after a moment's rest on the card. If the remote is already back on the
    // billboard's buttons by then (Down and a quick Up), the billboard keeps the title those buttons are showing.
    val onButtons = rememberUpdatedState(ctaFocused)
    LaunchedEffect(heroFocus) {
        snapshotFlow { heroFocus.pending }.filterNotNull().distinctUntilChanged().collectLatest { delay(160); if (!onButtons.value) spotlight = it }
    }
    val rotate = featured.size > 1 && spotlight == null && !ctaFocused && !reduced && resumed && !exploring
    LaunchedEffect(rotate, featured.size) { if (rotate) while (true) { delay(9_000); index = (index + 1) % featured.size } }
    val hero = spotlight ?: featured.getOrNull(index.mod(featured.size.coerceAtLeast(1)))
    // Prefer widescreen art, then the current poster while the backdrop loads.
    val backdrop = rememberHeld(hero?.backdrop ?: hero?.poster)
    val roomy = infoHeight >= 265.dp && hero?.resume == null
    // Clipped to the hero's own height: the push-in zooms past it and must not show through the shelf gaps.
    Box(Modifier.align(Alignment.TopStart).fillMaxWidth().height(heroHeight).clipToBounds()) {
        HeroBackdrop(backdrop, Modifier.fillMaxSize(), kenBurns = true, fadeMs = if (spotlight == null) Motion.Billboard else 320)
        // One cached picture for all three: the art moves under them on every frame of its push-in.
        Box(Modifier.fillMaxSize().cachedLayer()) {
            Box(Modifier.fillMaxSize().background(CinemaScrims.heroTop))
            Box(Modifier.fillMaxSize().background(CinemaScrims.heroStart))
            Box(Modifier.fillMaxSize().background(CinemaScrims.heroBottom))
        }
    }
    Column(Modifier.align(Alignment.TopStart).zIndex(1f).fillMaxWidth().height(infoHeight).scrollHomeRows(rows)
        .padding(start = env.gutterStart, end = env.gutterEnd, top = 27.dp)) {
        Box(Modifier.weight(1f).widthIn(max = 560.dp).fillMaxWidth(), contentAlignment = Alignment.BottomStart) {
            if (hero != null) HeroCopy(hero, titleLines = 1, synopsisLines = 2, showSynopsis = roomy, logoWidth = 280.dp, logoHeight = 60.dp)
            else IntroCopy(Alignment.Start, env.state.catalogRows.any { it.error != null })
        }
        Spacer(Modifier.height(14.dp))
        if (hero != null) {
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                HeroActions(hero, env, Modifier.onFocusChanged { ctaFocused = it.hasFocus })
                Spacer(Modifier.weight(1f))
                if (featured.size > 1) BillboardDots(featured.size, featured.indexOfFirst { it.key == hero.key })
            }
        } else Spacer(Modifier.height(52.dp))
    }
}

@Composable private fun IntroCopy(horizontal: Alignment.Horizontal, failed: Boolean) {
    Column(horizontalAlignment = horizontal, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CinemaText(if (failed) "Catalogs couldn’t load" else "Your next good watch", style = CinemaStyle.Headline, heading = true)
        if (!failed) CinemaText("A home for the stories you love.", muted = true)
    }
}

/**
 * The billboard's actions. A fresh title offers More info (the details page, where the source is chosen) and a
 * Library toggle; a Continue Watching title offers Resume, Details and Save. The primary keeps one constant focus
 * key across titles so the hero never loses focus when it changes.
 */
@Composable private fun RowScope.HeroActions(hero: HeroTitle, env: HomeEnv, modifier: Modifier, size: ButtonSize = ButtonSize.Regular,
    compactSecondary: Boolean = false) {
    val resume = hero.resume
    val cards = LocalHomeCards.current
    // Read when Down is pressed, not when this is composed: the card may have come or gone since.
    val toCard = Modifier.focusProperties { down = cards?.get(env.spotlitKey()) ?: FocusRequester.Default }
    val primary = toCard.then(restoreFocus(FeaturedFocusKey, env.focusKey, env.onFocusKey))
    val secondary = toCard.then(restoreFocus(FeaturedSecondaryFocusKey, env.focusKey, env.onFocusKey))
    val saved = remember(env.state.library, hero.key) { env.state.library.any { it.type == hero.type && it.id == hero.id && it.inLibrary } }
    // Keep the primary attached as the billboard changes, so focus stays on the title instead of falling to the rail.
    CinemaButton(if (resume != null) "Resume" else "More info",
        { if (resume != null) env.onResume?.invoke(resume) ?: env.onOpen(resume.type, resume.id) else env.onOpen(hero.type, hero.id) },
        modifier.then(primary).semantics {
            contentDescription = SafeDiagnostics.displayText(if (resume != null) "Resume ${hero.name}" else "More info about ${hero.name}")
        }, variant = ButtonVariant.Primary, size = size, icon = if (resume != null) Icons.Default.PlayArrow else Icons.Default.Info)
    val listed = SafeDiagnostics.displayText(if (saved) "Remove ${hero.name} from Library" else "Save ${hero.name} to Library")
    val toggle = { env.model.setLibrary(hero.type, hero.id, !saved) }
    if (resume != null) {
        if (compactSecondary) CinemaIconButton(Icons.Default.Info, "Details", { env.onOpen(hero.type, hero.id) },
            modifier.then(secondary), size = size)
        else CinemaButton("Details", { env.onOpen(hero.type, hero.id) }, modifier.then(secondary),
            variant = ButtonVariant.Glass, size = size, icon = if (env.television) Icons.Default.Info else null)
    }
    val saveFocus = if (resume == null) secondary else toCard.then(restoreFocus("featured-save", env.focusKey, env.onFocusKey))
    if (compactSecondary) CinemaIconButton(libraryIcon(saved), listed, toggle, modifier.then(saveFocus), size = size)
    else CinemaButton(if (saved) "Saved" else "Save", toggle,
        modifier.then(saveFocus).semantics { contentDescription = listed }, variant = ButtonVariant.Glass,
        size = size, icon = libraryIcon(saved))
}

// ----- Phone ---------------------------------------------------------------------------------

@Composable private fun PhoneHome(env: HomeEnv, featured: List<HeroTitle>, onScrolled: (Boolean) -> Unit) {
    val reduced = LocalMotion.current.reduced
    val resumed = rememberIsResumed()
    val exploring = rememberTouchExploration()
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val latestScrolled by rememberUpdatedState(onScrolled)
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > with(density) { 24.dp.toPx() } }
            .distinctUntilChanged().collect { latestScrolled(it) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A landscape phone is short: the regular floor (360dp) would fill the whole screen and hide every row.
        // There the billboard takes three quarters of the height, so the first row peeks in under it.
        val short = maxHeight < 480.dp && maxWidth > maxHeight
        val heroHeight = if (short) (maxHeight * .75f).coerceAtLeast(minOf(260.dp, maxHeight)) + statusTop
            else (maxHeight * .52f).coerceIn(minOf(340.dp, maxHeight), 520.dp) + statusTop
        LazyColumn(Modifier.fillMaxSize(), state = listState, verticalArrangement = Arrangement.spacedBy(24.dp),
            contentPadding = PaddingValues(bottom = 16.dp)) {
            if (featured.isNotEmpty()) item(key = "hero") { PhoneHero(env, featured, heroHeight, statusTop, reduced || exploring, resumed, listState) }
            else item(key = "intro") {
                Box(Modifier.fillMaxWidth().padding(top = statusTop + PhoneTopBarContent + 24.dp, start = env.gutterStart, end = env.gutterEnd)) {
                    IntroCopy(Alignment.Start, env.state.catalogRows.any { it.error != null })
                }
            }
            homeRows(env)
        }
    }
}

@Composable private fun PhoneHero(env: HomeEnv, featured: List<HeroTitle>, height: Dp, statusTop: Dp, still: Boolean, resumed: Boolean, listState: LazyListState) {
    val latest by rememberUpdatedState(featured)
    val pager = rememberPagerState { latest.size }
    val settled = pager.settledPage
    val offscreen by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
    LaunchedEffect(settled, featured.size, still, resumed, offscreen) {
        // Every settle (including a user swipe) restarts the timer, so a slow reader is never rushed.
        // Reduced motion and touch exploration (TalkBack) keep the billboard still.
        if (featured.size > 1 && !still && resumed && !offscreen) {
            delay(8_000)
            pager.animateScrollToPage((settled + 1) % featured.size)
        }
    }
    val hero = featured[pager.currentPage.coerceIn(0, featured.lastIndex)]
    // The controls sit under the paging copy; their measured height keeps the two from overlapping at any font scale.
    var controlsPx by remember { mutableIntStateOf(0) }
    val controls = with(LocalDensity.current) { controlsPx.toDp() }
    Box(Modifier.fillMaxWidth().height(height)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, key = { latest.getOrNull(it)?.key ?: it }) { page ->
            val title = latest.getOrNull(page)
            // Art, scrim and copy page together, so the words travel with the picture they describe.
            Box(Modifier.fillMaxSize()) {
                CinemaArtwork(title?.backdrop ?: title?.poster, title?.name.orEmpty(), Modifier.fillMaxSize(), shape = RectangleShape,
                    alignment = BiasAlignment(.3f, 0f), showName = false)
                Box(Modifier.fillMaxSize().background(CinemaScrims.heroPhone))
                Box(Modifier.fillMaxSize().background(PhoneHeroLift))
                if (title != null) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(start = env.gutterStart, end = env.gutterEnd, bottom = controls + 28.dp)) {
                    HeroCopy(title, Modifier.fillMaxWidth(), centered = false, titleLines = 2, showSynopsis = false, logoWidth = 260.dp, logoHeight = 64.dp,
                        animate = false, synopsisChars = 96)
                }
            }
        }
        // A dark cap for the status bar and wordmark, so hero text never reads behind them.
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(statusTop + PhoneTopBarContent + 36.dp).background(PhoneHeroCap))
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = env.gutterStart).padding(bottom = 20.dp)
            .onSizeChanged { controlsPx = it.height },
            horizontalAlignment = Alignment.Start, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = maxWidth < 340.dp || LocalDensity.current.fontScale > 1.05f
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    HeroActions(hero, env, Modifier, if (compact) ButtonSize.Regular else ButtonSize.Compact,
                        compactSecondary = compact)
                }
            }
            if (featured.size > 1) BillboardDots(featured.size, pager.currentPage)
        }
    }
}

private val PhoneHeroLift = Brush.verticalGradient(0.30f to Color.Transparent, 0.62f to CinemaColors.Canvas.copy(alpha = .38f), 1f to Color.Transparent)
private val PhoneHeroCap = Brush.verticalGradient(0f to CinemaColors.Canvas.copy(alpha = .86f), .55f to CinemaColors.Canvas.copy(alpha = .46f), 1f to Color.Transparent)

// ----- Rows ----------------------------------------------------------------------------------

private fun LazyListScope.homeRows(env: HomeEnv) {
    val state = env.state
    val continuing = state.library.filter { it.canResume }
    if (continuing.isNotEmpty()) item(key = "continue") { ContinueWatching(env, continuing) }
    if (state.catalogRows.isEmpty()) item(key = "empty") {
        if (state.catalogLoading) LoadingShelves(env)
        else EmptyState("No catalogs to show yet.", "Install a catalog addon to browse. Stream addons provide sources after you choose a title.",
            Modifier.padding(horizontal = env.gutterStart), icon = KleerIcons.Extension) {
            // Remembered like a card, so Back from Addons lands on this button again rather than on the billboard.
            CinemaButton("Manage addons", env.onAddons, restoreFocus("manage-addons", env.focusKey, env.onFocusKey),
                variant = ButtonVariant.Primary)
        }
    }
    // The addon name is only worth showing when titles alone cannot tell two shelves apart.
    val failures = failedShelves(state.catalogRows)
    val rows = state.catalogRows.filterNot { it.items.isEmpty() && it.error != null }.distinctBy { it.key }
    val titles = rows.map { shelfTitle(it.name, it.type) }
    val repeated = titles.groupingBy { it.heading }.eachCount()
    items(rows.size, key = { "row:${rows[it].key}" }) { index ->
        val row = rows[index]
        val title = titles[index]
        ShelfContent(row, state.addons.firstOrNull { it.key == row.addonKey }?.displayName.orEmpty(), env.focusKey, env.onFocusKey, env.onOpen,
            onMore = if (row.key == "kleer:recent") null else if (app.kleer.features.FeatureRows.isFeatureRow(row)) app.kleer.features.FeatureRows.seeAll(row)
                else ({ env.model.openCatalog(row.addonKey, row.type, row.catalogId, emptyMap()) }),
            onRetry = { env.model.retryCatalog(row) }, gutter = env.gutterStart, gutterEnd = env.gutterEnd,
            showProvider = env.showProvider && (title.generic || (repeated[title.heading] ?: 0) > 1),
            onPosterFocus = { media -> env.onHeroFocus(media.toHero(title.heading)) },
            modifier = Modifier.animateItem())
    }
    failures.forEach { (key, failed) ->
        item(key = "provider-error:$key") {
            val provider = state.addons.firstOrNull { it.key == key }?.displayName ?: "Addon"
            val count = failed.size
            var expanded by remember { mutableStateOf(false) }
            val busy = failed.any { it.loading }
            Column(Modifier.padding(start = env.gutterStart, end = env.gutterEnd)) {
                InlineBanner(if (count == 1) "1 catalog unavailable" else "$count catalogs unavailable",
                    tone = FeedbackTone.Warning) {
                    CinemaButton(if (busy) "Retrying…" else "Retry $provider", {
                        if (!busy) failed.forEach(env.model::retryCatalog)
                    }, restoreFocus("retry:$key", env.focusKey, env.onFocusKey), size = ButtonSize.Compact, enabled = !busy)
                    CinemaIconButton(Icons.Default.Info, if (expanded) "Hide details" else "Details", { expanded = !expanded },
                        variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                }
                if (expanded) failed.forEach { row ->
                    CinemaText("${shelfTitle(row.name, row.type).heading} · ${row.error?.message.orEmpty()}", muted = true)
                }
            }
        }
    }
}

internal fun failedShelves(rows: List<CatalogRow>) =
    rows.filter { it.items.isEmpty() && it.error != null }.groupBy { it.addonKey }

@Composable private fun LoadingShelves(env: HomeEnv) {
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite; contentDescription = SafeDiagnostics.displayText("Loading catalogs…") },
        verticalArrangement = Arrangement.spacedBy(cinemaMetrics().shelfGap)) {
        if (rememberLongWait(true)) LongWaitNote("Your addons are taking longer than usual. Shelves appear as they answer.",
            Modifier.padding(start = env.gutterStart, end = env.gutterEnd))
        repeat(2) {
            Column(verticalArrangement = Arrangement.spacedBy(cinemaMetrics().headerGap)) {
                Box(Modifier.padding(start = env.gutterStart).size(160.dp, 20.dp).shimmer(CinemaShapes.Xs))
                PosterRowSkeleton(env.gutterStart, if (env.television) TvPosterWidth else cinemaMetrics().posterWidth, !env.television)
            }
        }
    }
}

@Composable private fun ContinueWatching(env: HomeEnv, entries: List<LibraryEntry>) {
    val metrics = cinemaMetrics()
    val television = env.television
    Column(verticalArrangement = Arrangement.spacedBy(metrics.headerGap)) {
        SectionHeader("Continue watching", Modifier.padding(start = env.gutterStart, end = env.gutterEnd),
            supporting = "Hold OK for options".takeIf { television && !LocalDesktopHover.current })
        val bleed = metrics.focusBleed
        val padStart = (env.gutterStart - bleed).coerceAtLeast(0.dp)
        val padEnd = (env.gutterEnd - bleed).coerceAtLeast(0.dp)
        val cards = remember(entries) { entries.distinctBy { it.type to it.id } }
        var actionsFor by rememberSaveable { mutableStateOf<String?>(null) }
        actionsFor?.let { key -> cards.firstOrNull { it.titleKey == key } }?.let { entry ->
            LibraryActions(entry, onDismiss = { actionsFor = null },
                onPrimary = { env.onResume?.invoke(entry) ?: env.onOpen(entry.type, entry.id) },
                onDetails = { env.onOpen(entry.type, entry.id) },
                onChooseEpisode = env.episodeAction(entry),
                onToggleWatched = { env.model.setWatched(entry.type, entry.id, !entry.watched) },
                onClearProgress = { env.onClearProgress?.invoke(entry) ?: env.model.clearProgress(entry) },
                onRemove = { env.model.setLibrary(entry.type, entry.id, false) })
        } ?: run { if (actionsFor != null) actionsFor = null }
        val rowState = rememberLazyListState()
        // The title just watched moves to the front of this row. The card that holds (or is owed) focus has to be
        // on screen to keep or take it, so the row follows it: on the way back from a film started from a card
        // far along the row, and when the order changes while that card is focused.
        val order = remember(cards) { cards.map(::resumeFocusKey) }
        val firstBefore = remember { arrayOf(order.firstOrNull()) }
        LaunchedEffect(order) {
            val index = order.indexOf(androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { env.focusKey() })
            if (index >= 0 && rowState.layoutInfo.visibleItemsInfo.none { it.index == index }) rowState.requestScrollToItem(index)
            // Phone: a card that comes back at the front of the row (Undo after a removal) is shown. The row holds
            // on to the card it was showing first, so the restored one sat just off its left edge.
            if (!television && order.firstOrNull() != firstBefore[0] && rowState.firstVisibleItemIndex <= 1) rowState.requestScrollToItem(0)
            firstBefore[0] = order.firstOrNull()
        }
        CompositionLocalProvider(LocalBringIntoViewSpec provides rememberRowScroll(padStart, padEnd)) {
            LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(metrics.cardGap - bleed * 2),
                contentPadding = PaddingValues(start = padStart, end = padEnd)) {
                items(cards, key = ::resumeFocusKey) { entry ->
                    val open = { env.onOpen(entry.type, entry.id) }
                    val name = entry.name.trim().ifEmpty { "Untitled" }
                    val chooseEpisode = env.episodeAction(entry)
                    // TV: Menu or a held OK opens the title's actions, as in Library (issue #73); it used to open the
                    // title page. Also offered as an accessibility action.
                    val card = (if (television) Modifier.holdForActions { actionsFor = entry.titleKey }
                        .semantics { customActions = listOf(CustomAccessibilityAction("More actions") { actionsFor = entry.titleKey; true }) }
                        else Modifier.detailsShortcut("View details", open))
                        .then(restoreFocus(resumeFocusKey(entry), env.focusKey, env.onFocusKey))
                        .onPreviewKeyEvent { event ->
                            if (chooseEpisode == null || (event.key != Key.Info && event.key != Key.I)) false
                            else { if (event.type == KeyEventType.KeyUp) chooseEpisode(); true }
                        }
                    Box(Modifier.animateItem()) {
                        BackdropCard(name, entry.poster, { env.onResume?.invoke(entry) ?: open() }, card,
                            supporting = listOfNotNull(episodeCaption(entry), app.kleer.features.playedOn(entry)).joinToString(" · ").ifBlank { null }, remaining = remainingLabel(entry),
                            progress = progressFraction(entry), playGlyph = true,
                            description = "Resume $name", artAlignment = BiasAlignment(0f, -.35f),
                            onFocus = { focused ->
                                if (focused) env.onHeroFocus(entry.toHero(env.state))
                            })
                        // Desktop uses the TV layout too. The corner is a separate touch/mouse target, with
                        // a solid fill over bright artwork. Info and held OK keep one D-pad stop per card.
                        val corner = Modifier.align(Alignment.TopEnd).padding(bleed + 6.dp)
                        if (chooseEpisode != null) CinemaIconButton(Icons.Default.Info, "Choose an episode of $name", chooseEpisode,
                            corner.focusProperties { canFocus = !television }, variant = ButtonVariant.Secondary,
                            size = if (television) ButtonSize.Compact else ButtonSize.Regular)
                        else if (!television) CinemaIconButton(Icons.Default.Info, "View details for $name", open,
                            corner, variant = ButtonVariant.Glass, size = ButtonSize.Compact)
                    }
                }
            }
        }
    }
}

/** Menu key or a long press of Select opens details from a card whose click resumes. Also exposed as an accessibility action. */
@Composable private fun Modifier.detailsShortcut(label: String, onDetails: () -> Unit): Modifier {
    val latest by rememberUpdatedState(onDetails)
    var longPressed by remember { mutableStateOf(false) }
    return this.onPreviewKeyEvent { event ->
        val select = event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter
        when {
            event.key == Key.Menu -> { if (event.type == KeyEventType.KeyUp) latest(); true }
            select && event.type == KeyEventType.KeyDown && event.nativeKeyEvent.isLongPress && !longPressed -> { longPressed = true; latest(); true }
            select && event.type == KeyEventType.KeyUp && longPressed -> { longPressed = false; true }
            else -> false
        }
    }.semantics { customActions = listOf(CustomAccessibilityAction(label) { latest(); true }) }
}

// ---------------------------------------------------------------------------------------------
// Shelves
// ---------------------------------------------------------------------------------------------

internal enum class ShelfPhase { Loading, Content, Error, Empty }

@Composable private fun PosterRowSkeleton(start: Dp, width: Dp, showTitle: Boolean, modifier: Modifier = Modifier) {
    val metrics = cinemaMetrics()
    val bleed = metrics.focusBleed
    Row(modifier.fillMaxWidth().padding(start = (start - bleed).coerceAtLeast(0.dp)).clearAndSetSemantics { },
        horizontalArrangement = Arrangement.spacedBy(metrics.cardGap - bleed * 2)) {
        repeat(8) {
            // Same structure as PosterCard, so the loaded row has exactly this height.
            Column(Modifier.width(width + bleed * 2).padding(bleed), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).shimmer())
                if (showTitle) CinemaText(" ", Modifier.alpha(0f), style = CinemaStyle.TitleS, maxLines = 1)
            }
        }
    }
}

/** TV end-of-row card. Same footprint as a poster so vertical focus travel stays aligned. */
@Composable private fun SeeAllCard(width: Dp, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val bleed = cinemaMetrics().focusBleed
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    Column(modifier.width(width + bleed * 2).focusTrail().onFocusChanged { focused = it.isFocused }
        .semantics(mergeDescendants = true) { contentDescription = SafeDiagnostics.displayText(description) }
        .actionCursor()
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
        .padding(bleed)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).artworkFocus(focused, interaction).clip(CinemaShapes.Card).background(CinemaColors.Surface2),
            contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(44.dp).clip(CinemaShapes.Circle).background(if (focused) CinemaColors.FocusFill else CinemaColors.Surface4),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(24.dp), tint = if (focused) CinemaColors.OnLight else CinemaColors.TextPrimary)
                }
                CinemaText("See all", style = CinemaStyle.LabelM, color = CinemaColors.TextSecondary)
            }
        }
    }
}

@Composable fun CatalogShelf(row: CatalogRow, addonName: String, focus: String, onFocus: (String) -> Unit,
    onOpen: (String, String) -> Unit, onMore: (() -> Unit)?, onRetry: () -> Unit, retryLabel: String = "Retry $addonName",
    gutter: Dp = 0.dp, gutterEnd: Dp = 0.dp, showProvider: Boolean = true, onPosterFocus: (MediaItem) -> Unit = {},
    modifier: Modifier = Modifier) {
    val latestFocus by rememberUpdatedState(focus)
    ShelfContent(row, addonName, remember { { latestFocus } }, onFocus, onOpen, onMore, onRetry, retryLabel, gutter, gutterEnd,
        showProvider, onPosterFocus, modifier)
}

/** One catalog shelf. Saved focus arrives as a lambda: see [restoreFocus]. */
@Composable internal fun ShelfContent(row: CatalogRow, addonName: String, focusKey: () -> String, onFocus: (String) -> Unit,
    onOpen: (String, String) -> Unit, onMore: (() -> Unit)?, onRetry: () -> Unit, retryLabel: String = "Retry $addonName",
    gutter: Dp = 0.dp, gutterEnd: Dp = 0.dp, showProvider: Boolean = true, onPosterFocus: (MediaItem) -> Unit = {},
    modifier: Modifier = Modifier) {
    val television = LocalTelevision.current
    val metrics = cinemaMetrics()
    val provider = addonName.trim().ifEmpty { "Addon" }
    val heading = shelfName(row) ?: remember(row.name, row.type) { shelfTitle(row.name, row.type).heading }
    val bleed = metrics.focusBleed
    val posterWidth = if (television) TvPosterWidth else metrics.posterWidth
    val showTitle = !television
    val minHeight = posterWidth * 1.5f + bleed * 2 + if (showTitle) 28.dp else 0.dp
    val phase = when {
        row.items.isNotEmpty() -> ShelfPhase.Content
        row.error != null -> ShelfPhase.Error
        row.loading -> ShelfPhase.Loading
        else -> ShelfPhase.Empty
    }
    val motion = LocalMotion.current
    val seeAll = onMore != null && row.items.isNotEmpty()
    val exploreDescription = "Explore $heading from $provider"
    val items = remember(row.items) { row.items.distinctBy { it.type to it.id } }
    // Retry keeps the message and its button where they are ("Retrying…") until posters arrive or it fails again.
    // The button used to be replaced by the loading row at once, so on a TV focus was thrown elsewhere.
    var retrying by remember { mutableStateOf(false) }
    val retryFocused = remember { booleanArrayOf(false) }
    val shown = if (retrying && phase == ShelfPhase.Loading) ShelfPhase.Error else phase
    // Read while composing, before the button is taken away: was the remote on Retry when the posters came?
    val landOnFirst = remember(phase) { television && phase == ShelfPhase.Content && retrying && retryFocused[0] }
    LaunchedEffect(phase) {
        if (phase != ShelfPhase.Loading) retrying = false
        if (landOnFirst) items.firstOrNull()?.let { onFocus(row.cardFocusKey(it)) }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(metrics.headerGap)) {
        SectionHeader(heading, Modifier.padding(start = gutter, end = gutterEnd), supporting = provider.takeIf { showProvider },
            actionLabel = "See all".takeIf { seeAll && !television }, actionDescription = SafeDiagnostics.displayText(exploreDescription), onAction = onMore.takeIf { !television })
        AnimatedContent(shown, Modifier.fillMaxWidth().heightIn(min = shelfMinHeight(shown, minHeight)), label = "shelf", transitionSpec = {
            fadeIn(motion.tween(Motion.Medium, Motion.Micro, Motion.Decelerate)) togetherWith fadeOut(motion.tween(Motion.Short, easing = Motion.Linear)) using
                SizeTransform(clip = false) { _, _ -> snap() }
        }) { current ->
            Box(Modifier.fillMaxWidth().inert(isExiting())) {
                when (current) {
                    ShelfPhase.Loading -> Box(contentAlignment = Alignment.CenterStart) {
                        PosterRowSkeleton(gutter, posterWidth, showTitle)
                        // A shelf still loading after a while names its addon (issue #41).
                        if (rememberLongWait(true)) LongWaitNote(if (provider == "Addon") "Still waiting on this addon…" else "Still waiting on $provider…",
                            Modifier.padding(start = gutter).clip(CinemaShapes.Pill).background(CinemaColors.Surface2).padding(horizontal = 14.dp, vertical = 8.dp))
                    }
                    ShelfPhase.Content -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val padStart = (gutter - bleed).coerceAtLeast(0.dp)
                        val padEnd = (gutterEnd - bleed).coerceAtLeast(0.dp)
                        CompositionLocalProvider(LocalBringIntoViewSpec provides rememberRowScroll(padStart, padEnd)) {
                            val list = rememberLazyListState()
                            val navigate = rememberShelfNavigation(items, television, list, onMore != null)
                            LazyRow(state = list, horizontalArrangement = Arrangement.spacedBy(metrics.cardGap - bleed * 2),
                                contentPadding = PaddingValues(start = padStart, end = padEnd)) {
                                items(items, key = { it.titleKey }) { media ->
                                    PosterCard(media.name, media.poster, { onOpen(media.type, media.id) },
                                        restoreFocus(row.cardFocusKey(media), focusKey, onFocus).then(navigate(media)),
                                        actions = PosterActions(media) { onOpen(media.type, media.id) },
                                        width = posterWidth, showTitle = showTitle, badge = app.kleer.features.HomeCardBadges.of(row.key, media.id),
                                        onFocus = { focused -> if (focused) onPosterFocus(media) })
                                }
                                if (onMore != null && television) item(key = "see-all") {
                                    // Remembered like a poster, so Back from the catalog it opened lands here again.
                                    SeeAllCard(posterWidth, exploreDescription, onMore,
                                        Modifier.animateItem().then(restoreFocus("see-all:${row.key}", focusKey, onFocus)).then(navigate(null)))
                                }
                            }
                        }
                        row.error?.let { ShelfError(heading, provider, retryLabel, onRetry, Modifier.padding(start = gutter, end = gutterEnd)) }
                    }
                    ShelfPhase.Error -> ShelfError(heading, provider, retryLabel, { retrying = true; onRetry() },
                        Modifier.padding(start = gutter, end = gutterEnd), busy = retrying && phase == ShelfPhase.Loading,
                        onRetryFocus = { retryFocused[0] = it })
                    ShelfPhase.Empty -> CinemaText("No results in this catalog.", Modifier.padding(start = gutter, end = gutterEnd), muted = true)
                }
            }
        }
    }
}

/**
 * A shelf holds a poster row's height while it loads or shows posters. An empty catalog collapses to its one line,
 * and a failed one to its message, instead of a poster-tall gap. (Retry keeps that message in place while it runs,
 * so pressing it does not jump the page.)
 */
internal fun shelfMinHeight(phase: ShelfPhase, posterRowHeight: Dp): Dp =
    if (phase == ShelfPhase.Empty || phase == ShelfPhase.Error) 0.dp else posterRowHeight

@Composable private fun ShelfError(heading: String, provider: String, retryLabel: String, onRetry: () -> Unit, modifier: Modifier = Modifier,
    busy: Boolean = false, onRetryFocus: (Boolean) -> Unit = {}) {
    InlineBanner("Couldn't load $heading from $provider.", modifier, tone = FeedbackTone.Warning) {
        CinemaButton(if (busy) "Retrying…" else retryLabel, onRetry, Modifier.onFocusChanged { onRetryFocus(it.isFocused) }
            .semantics { contentDescription = SafeDiagnostics.displayText(if (busy) "Retrying $heading from $provider" else "$retryLabel for $heading from $provider") },
            size = ButtonSize.Compact, enabled = !busy)
    }
}

/** Artwork remains in memory only: configured addon addresses can carry credentials. */
@Composable internal fun Artwork(poster: String?, name: String, modifier: Modifier = Modifier) = CinemaArtwork(poster, name, modifier)

/**
 * Compatibility entry point for grids that still pass a subtitle. It is a [PosterCard]; on TV the title shows
 * beneath the poster only when there is a real poster (a missing one already prints the title on its fallback).
 */
@Composable fun MediaCard(name: String, poster: String?, subtitle: String, modifier: Modifier = Modifier,
    progress: Float? = null, reserveProgressSpace: Boolean = false, onClick: () -> Unit) {
    val television = LocalTelevision.current
    PosterCard(name, poster, onClick, modifier, caption = subtitle.takeIf { it.isNotBlank() }, progress = progress,
        showTitle = !television || !poster.isNullOrBlank())
}
