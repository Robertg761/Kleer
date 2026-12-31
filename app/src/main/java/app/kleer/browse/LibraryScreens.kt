@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package app.kleer.browse

import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed as rowItemsIndexed
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.kleer.core.LibraryEntry
import app.kleer.ui.*

private val LibraryFilters = listOf("All", "Movies", "Series", "In progress")
private val LibrarySorts = listOf("Recently added", "A–Z", "In progress first")

/** Client-side filter chip and sort control. The list arrives most recently changed first; ties keep that order. */
internal fun libraryView(saved: List<LibraryEntry>, filter: String, sort: String): List<LibraryEntry> {
    val filtered = saved.filter { when (filter) {
        "Movies" -> it.type == "movie"
        "Series" -> it.type == "series"
        "In progress" -> it.canResume
        else -> true
    } }
    return when (sort) {
        "A–Z" -> filtered.sortedBy { it.name.trim().lowercase() }
        "In progress first" -> filtered.sortedByDescending { it.canResume }
        else -> filtered.sortedByDescending { it.addedAt }
    }
}

private fun LibraryEntry.progress(): Float? = progressFraction(this)

internal fun libraryPosterKey(type: String, id: String) = "open:${typedIdKey(type, id)}"

internal fun LibraryEntry.caption(): String = when {
    // A series waiting at the start of its next episode has no place to continue from.
    canResume && !begun -> episodeCaption(this)?.let { "Next: $it" } ?: "Ready to play"
    canResume -> remainingLabel(this) ?: resumeFromLabel(positionMs)
    watched -> "Watched"
    else -> mediaTypeSingular(type)
}

/**
 * Saved titles as a poster grid. Selecting a poster resumes or opens the title; the overflow button under each
 * poster (or the remote's Menu key) opens the full action list for that title.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable fun LibraryScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit,
    onResume: ((LibraryEntry) -> Unit)? = null, onClearProgress: ((LibraryEntry) -> Unit)? = null,
    onBrowseHome: (() -> Unit)? = null) {
    val tv = LocalTelevision.current
    var focus by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("All") }
    var sort by rememberSaveable { mutableStateOf(LibrarySorts.first()) }
    val unwatched = app.kleer.features.rememberLibraryUnwatched()
    var actionsFor by rememberSaveable { mutableStateOf<String?>(null) }
    // The card whose actions were opened last ("cw:…" or "open:…"): if it is removed, its neighbour takes focus.
    var opener by remember { mutableStateOf("") }
    var sortOpen by rememberSaveable { mutableStateOf(false) }
    val gridState = rememberLazyGridState()
    val saved = remember(state.library) { state.library.filter { it.inLibrary }.distinctBy { it.type to it.id } }
    val visible = remember(saved, filter, sort, unwatched.on) {
        app.kleer.features.libraryUnwatchedView(libraryView(saved, filter, sort), unwatched.on)
    }
    val continuing = remember(visible, filter) { if (filter == "All") visible.filter { it.canResume } else emptyList() }
    fun primary(entry: LibraryEntry) {
        if (entry.canResume && onResume != null) onResume(entry) else onOpen(entry.type, entry.id)
    }
    val actionEntry = actionsFor?.let { key -> saved.firstOrNull { it.titleKey == key } }
    // The entry can disappear (removed) while its menu is open; close with it.
    LaunchedEffect(actionEntry == null) { if (actionEntry == null) actionsFor = null }

    // With a remote, a title removed through its actions hands focus to the one that takes its place (or the last one).
    // Left alone, focus jumped to the first poster on screen, a row or more away from where the viewer was.
    val posterKeys = remember(visible) { visible.map { libraryPosterKey(it.type, it.id) } }
    val resumeKeys = remember(continuing) { continuing.map { "cw:${it.titleKey}" } }
    val view = "$filter|$sort|${unwatched.on}"
    val seenKeys = remember { object { var posters = posterKeys; var resumes = resumeKeys; var view = view } }
    if (tv) LaunchedEffect(view, posterKeys, resumeKeys) {
        val posters = seenKeys.posters; val resumes = seenKeys.resumes
        seenKeys.posters = posterKeys; seenKeys.resumes = resumeKeys
        // A chip or the sort changed the view: not a title leaving it.
        val sameView = view == seenKeys.view; seenKeys.view = view
        if (!sameView) return@LaunchedEffect
        val gone = opener
        when {
            // Gone from the view: taken out of the Library, or marked watched while "Unwatched" is on.
            gone.startsWith("open:") && gone in posters && gone !in posterKeys ->
                (posterKeys.getOrNull(posters.indexOf(gone)) ?: posterKeys.lastOrNull())?.let { focus = it }
            gone.startsWith("cw:") && gone in resumes && gone !in resumeKeys ->
                (resumeKeys.getOrNull(resumes.indexOf(gone)) ?: resumeKeys.lastOrNull() ?: posterKeys.firstOrNull())?.let { focus = it }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val spec = posterGridSpec(maxWidth)
        val rowGapPx = with(LocalDensity.current) { spec.rowGap.toPx() }
        val steerScope = rememberCoroutineScope()
        // TV: Up and Down keep the column. By geometry they drifted along the row, because the grid brings back the
        // poster nearest in its own order first when the next row is not laid out yet. (Search steers the same way.)
        fun steer(index: Int, up: Boolean): Boolean {
            val columns = spec.columns
            val target = when {
                up -> if (index >= columns) index - columns else return false
                index + columns < visible.size -> index + columns
                // A shorter last row: its last poster, rather than nothing.
                index / columns < (visible.size - 1) / columns -> visible.size - 1
                else -> return false
            }
            val shown = gridState.layoutInfo.visibleItemsInfo
            val here = shown.firstOrNull { it.key == posterKeys[index] } ?: return false
            val key = posterKeys[target]
            if (shown.any { it.key == key }) focus = key
            else steerScope.launch {
                gridState.scrollBy((if (up) -1 else 1) * (here.size.height + rowGapPx))
                withFrameNanos { }
                focus = key
            }
            return true
        }
        val chipFocus = remember { LibraryFilters.associateWith { FocusRequester() } }
        LazyVerticalGrid(GridCells.Fixed(spec.columns), Modifier.fillMaxSize(), state = gridState,
            contentPadding = PaddingValues(start = spec.padding, end = spec.padding, top = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(spec.rowGap), horizontalArrangement = Arrangement.spacedBy(spec.columnGap)) {
            fun full(key: Any, content: @Composable LazyGridItemScope.() -> Unit) =
                item(key = key, span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = spec.bleed)) { content() }
                }
            full("header") {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
                        CinemaText("Your library", style = CinemaStyle.Headline, semanticHeading = true)
                        if (saved.isNotEmpty()) CinemaText(
                            (if (visible.size != saved.size) "${visible.size} of ${saved.size}" else if (saved.size == 1) "1 title" else "${saved.size} titles") +
                                if (tv) "  ·  hold OK for more" else "",
                            Modifier.padding(bottom = 3.dp), style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, tabular = true)
                    }
                    // Files stay available without any saved titles. On TV with titles, keep All first
                    // and put Real-Debrid at the end of the same line as the other Library actions.
                    val realDebrid = app.kleer.features.rememberRealDebridButtonShown()
                    if (!tv || (saved.isEmpty() && realDebrid)) app.kleer.features.LibraryChipsRow(tv, Modifier) {
                        app.kleer.features.DownloadsLibraryButton()
                        if (realDebrid) app.kleer.features.RealDebridLibraryButton(if (tv)
                            restorationFocus("real-debrid", { focus }) { focus = it } else Modifier)
                    }
                    if (saved.isNotEmpty() && !tv) {
                        var filtersOpen by rememberSaveable { mutableStateOf(false) }
                        app.kleer.features.LibraryChipsRow(false, Modifier) {
                            LibraryFilters.take(3).forEach { label ->
                                CinemaChip(label, filter == label, { filter = label })
                            }
                            val count = listOf(filter == "In progress", unwatched.on, sort != LibrarySorts.first()).count { it }
                            CinemaButton("Filter & sort" + if (count > 0) " ($count)" else "", { filtersOpen = !filtersOpen },
                                variant = ButtonVariant.Ghost, size = ButtonSize.Compact, icon = KleerIcons.Tune)
                        }
                        if (filtersOpen) app.kleer.features.LibraryChipsRow(false, Modifier) {
                            CinemaChip("In progress", filter == "In progress", { filter = if (filter == "In progress") "All" else "In progress" })
                            app.kleer.features.LibraryUnwatchedChip(unwatched, Modifier)
                            CinemaButton("Sort: $sort", { sortOpen = true }, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                            app.kleer.features.SurpriseMeButton(saved, filter, onOpen)
                        }
                    }
                    // Up from the posters returns to the selected filter. Right stops at the last action.
                    if (saved.isNotEmpty() && tv) app.kleer.features.LibraryChipsRow(tv,
                        Modifier.focusProperties { enter = { chipFocus[filter] ?: FocusRequester.Default } }.focusGroup()) {
                        val links = remember { LibraryFilters.map { chipFocus.getValue(it) } + List(4) { FocusRequester() } }
                        val chain = app.kleer.features.FocusChain(if (realDebrid) links else links.dropLast(1))
                        fun link(index: Int) = chain.link(index)
                        LibraryFilters.forEachIndexed { index, label -> CinemaChip(label, filter == label, { filter = label }, link(index)) }
                        app.kleer.features.LibraryUnwatchedChip(unwatched, link(LibraryFilters.size))
                        CinemaButton("Sort: $sort", { sortOpen = true }, link(LibraryFilters.size + 1),
                            variant = ButtonVariant.Ghost, size = ButtonSize.Compact, icon = KleerIcons.Tune)
                        app.kleer.features.SurpriseMeButton(saved, filter, onOpen, restorationFocus("surprise", { focus }) { focus = it }
                            .then(link(LibraryFilters.size + 2)))
                        if (realDebrid) app.kleer.features.RealDebridLibraryButton(restorationFocus("real-debrid", { focus }) { focus = it }
                            .then(link(LibraryFilters.size + 3)))
                    }
                }
            }
            if (continuing.isNotEmpty()) item(key = "continue", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionHeader("Continue watching", Modifier.padding(horizontal = spec.bleed))
                    // Full width, out over the grid's side padding, so the row runs to the screen's edges as Home's do;
                    // its padding puts the first card in line with the posters below.
                    CompositionLocalProvider(LocalBringIntoViewSpec provides rememberRowScroll(spec.padding, spec.padding)) {
                    LazyRow(Modifier.bleedOver(spec.padding), contentPadding = PaddingValues(horizontal = spec.padding),
                        horizontalArrangement = Arrangement.spacedBy(if (tv) 0.dp else 12.dp)) {
                        rowItemsIndexed(continuing, key = { index, _ -> resumeKeys[index] }) { index, entry ->
                            val name = entry.name.trim().ifEmpty { "Untitled" }
                            val menuKey = entry.titleKey
                            val cardKey = resumeKeys[index]
                            Box {
                                BackdropCard(name, entry.poster, { primary(entry) },
                                    // Menu or a held OK opens the title's actions here too, as on the posters below.
                                    if (tv) restorationFocus(cardKey, { focus }) { focus = it }.holdForActions { opener = cardKey; actionsFor = menuKey } else Modifier,
                                    supporting = mediaTypeSingular(entry.type), remaining = remainingLabel(entry),
                                    progress = entry.progress(), playGlyph = true, description = "Resume $name",
                                    artAlignment = BiasAlignment(0f, -.35f))
                                // Touch: a long press opens the title's actions (details among them), as on the posters, and
                                // a visible button does the same for those who don't know to hold.
                                if (!tv) {
                                    Box(Modifier.matchParentSize().clearAndSetSemantics { }
                                        .actionCursor()
                                        .combinedClickable(onClick = { primary(entry) }, onLongClick = { actionsFor = menuKey }))
                                    CinemaIconButton(Icons.Default.MoreVert, "More actions for $name", { actionsFor = menuKey },
                                        Modifier.align(Alignment.TopEnd).padding(6.dp), variant = ButtonVariant.Glass, size = ButtonSize.Compact)
                                }
                            }
                        }
                    }
                    }
                }
            }
            if (visible.isEmpty()) full("empty") {
                if (saved.isEmpty()) EmptyState("No saved titles yet",
                    "Save a title from its details and come back whenever you’re ready.", icon = KleerIcons.VideoLibrary) {
                    if (onBrowseHome != null) CinemaButton("Browse Home", onBrowseHome, variant = ButtonVariant.Primary)
                } else EmptyState("No titles in this view.", "Choose another filter to see your saved titles.", icon = KleerIcons.VideoLibrary) {
                    CinemaButton("Show all titles", { filter = "All"; unwatched.set(false) }, variant = ButtonVariant.Secondary)
                }
            }
            itemsIndexed(visible, key = { index, _ -> posterKeys[index] }) { index, entry ->
                val name = entry.name.trim().ifEmpty { "Untitled" }
                val menuKey = entry.titleKey
                val cardKey = posterKeys[index]
                Column(Modifier.width(spec.posterWidth + spec.bleed * 2).holdForActions { opener = cardKey; actionsFor = menuKey }) {
                    Box {
                        PosterCard(name, entry.poster, { primary(entry) },
                            if (tv) restorationFocus(cardKey, { focus }) { focus = it }
                                .then(gridRowEnd(index, visible.size, spec.columns))
                                .onPreviewKeyEvent { event ->
                                    val up = event.key == Key.DirectionUp
                                    if (event.type == KeyEventType.KeyDown && (up || event.key == Key.DirectionDown)) steer(index, up) else false
                                } else Modifier,
                            width = spec.posterWidth, progress = entry.progress(), watched = entry.watched && !entry.canResume,
                            showTitle = false, externalTitle = true)
                        // Touch: a transparent layer over the art adds long-press to open the actions without
                        // double-firing the card's own tap. The card underneath stays the accessible control.
                        if (!tv) Box(Modifier.matchParentSize().clip(CinemaShapes.Card).clearAndSetSemantics { }
                            .actionCursor()
                            .combinedClickable(onClick = { primary(entry) }, onLongClick = { actionsFor = menuKey }))
                    }
                    Column(Modifier.fillMaxWidth().padding(start = spec.bleed + 2.dp, end = spec.bleed + 2.dp, top = 4.dp)) {
                        CinemaText(name, style = CinemaStyle.TitleS, maxLines = 2)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CinemaText(entry.caption(), Modifier.weight(1f), style = CinemaStyle.Caption,
                                color = CinemaColors.TextTertiary, maxLines = 1)
                            // A remote opens the actions with a held OK (or Menu) on the poster. As a second stop under
                            // every poster the button doubled the presses it took to go down the grid, so on a
                            // television it is only a mark.
                            if (tv) androidx.compose.material3.Icon(Icons.Default.MoreVert, null,
                                Modifier.padding(end = 6.dp).size(18.dp), tint = CinemaColors.TextTertiary)
                            else CinemaIconButton(Icons.Default.MoreVert, "More actions for $name", { actionsFor = menuKey },
                                variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                        }
                    }
                }
            }
        }
    }

    if (sortOpen) ChoiceSheet("Sort by", LibrarySorts.map { it to it }, sort, { sort = it }, onDismiss = { sortOpen = false })

    actionEntry?.let { entry ->
        LibraryActions(entry, onDismiss = { actionsFor = null }, onPrimary = { primary(entry) },
            onDetails = { onOpen(entry.type, entry.id) },
            onToggleWatched = { model.setWatched(entry.type, entry.id, !entry.watched) },
            onClearProgress = { if (onClearProgress != null) onClearProgress(entry) else model.clearProgress(entry) },
            onRemove = { model.setLibrary(entry.type, entry.id, false) })
    }
}

private class LibraryAction(val title: String, val description: String, val icon: ImageVector, val run: () -> Unit,
    val danger: Boolean = false)

/** Every per-title action, one row each: a bottom sheet on phones, a centred card on TV. */
@Composable internal fun LibraryActions(entry: LibraryEntry, onDismiss: () -> Unit, onPrimary: () -> Unit, onDetails: () -> Unit,
    onToggleWatched: () -> Unit, onClearProgress: () -> Unit, onRemove: () -> Unit, onChooseEpisode: (() -> Unit)? = null) {
    val name = entry.name.trim().ifEmpty { "Untitled" }
    val actions = buildList {
        if (entry.canResume) {
            add(LibraryAction("Continue watching", "Continue watching $name", Icons.Default.PlayArrow, onPrimary))
            if (onChooseEpisode != null) add(LibraryAction("Choose an episode", "Choose an episode of $name", KleerIcons.Episodes, onChooseEpisode))
            add(LibraryAction("Details", "View details for $name", Icons.Default.Info, onDetails))
        } else add(LibraryAction("View title", "View $name", Icons.Default.Info, onPrimary))
        add(LibraryAction(if (entry.watched) "Mark unwatched" else "Mark watched",
            if (entry.watched) "Mark $name unwatched" else "Mark $name watched",
            if (entry.watched) Icons.Default.Refresh else Icons.Default.CheckCircle, onToggleWatched))
        if (entry.canResume) add(LibraryAction("Remove from Continue Watching", "Remove $name from Continue Watching",
            Icons.Default.Close, onClearProgress, danger = true))
        if (entry.inLibrary) add(LibraryAction("Remove from library", "Remove $name from library", Icons.Default.Delete, onRemove, danger = true))
    }
    val first = remember { FocusRequester() }
    CinemaSheet(name, onDismiss, first) { dismiss ->
        actions.forEachIndexed { index, action ->
            SheetRow(action.title, { action.run(); dismiss() }, if (index == 0) Modifier.focusRequester(first) else Modifier,
                description = action.description, icon = action.icon, danger = action.danger)
        }
    }
}

/**
 * Menu, or OK held down, opens a title's actions. Once a hold has opened them the rest of that press (its repeats and
 * its release) is taken here, so letting go never also presses the poster; the sheet ignores it too.
 */
@Composable internal fun Modifier.holdForActions(onActions: () -> Unit): Modifier {
    val latest by rememberUpdatedState(onActions)
    val holding = remember { booleanArrayOf(false) }
    return onPreviewKeyEvent { event ->
        val select = event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter
        when {
            event.key == Key.Menu -> { if (event.type == KeyEventType.KeyDown) latest(); true }
            !select -> false
            event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0 -> { holding[0] = false; false }
            event.type == KeyEventType.KeyDown && event.nativeKeyEvent.isLongPress && !holding[0] -> { holding[0] = true; latest(); true }
            holding[0] -> { if (event.type == KeyEventType.KeyUp) holding[0] = false; true }
            else -> false
        }
    }
}

/**
 * Widens a full-span grid item by [side] on each side, over the grid's content padding, so a row inside can run to
 * the screen's edges. The grid still lays the item out at its own width.
 */
internal fun Modifier.bleedOver(side: Dp): Modifier = layout { measurable, constraints ->
    val extra = side.roundToPx()
    if (!constraints.hasBoundedWidth) return@layout measurable.measure(constraints).let { p -> layout(p.width, p.height) { p.place(0, 0) } }
    val wide = constraints.maxWidth + extra * 2
    val placeable = measurable.measure(constraints.copy(minWidth = wide, maxWidth = wide))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
}
