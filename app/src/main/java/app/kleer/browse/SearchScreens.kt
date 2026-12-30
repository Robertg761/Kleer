@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.kleer.browse

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Warning
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.kleer.core.*
import app.kleer.ui.*
import kotlinx.coroutines.flow.filter

@Composable fun SearchScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit) =
    SearchScreen(state, model, onOpen, {})

private val ResultTypes = listOf("All", "Movies", "Series")

/** "Popular Movies": the catalog name with its media type, never the manifest id or provider. */
internal fun catalogChipLabel(name: String, type: String): String {
    val base = name.trim().ifEmpty { "Catalog" }
    val word = mediaTypePlural(type)
    return if (base.contains(word, ignoreCase = true) || base.contains(type, ignoreCase = true)) base else "$base $word"
}

internal class GenreSource(val addonKey: String, val type: String, val catalogId: String, val genres: List<String>) {
    val key = "$addonKey/${typedIdKey(type, catalogId)}"
}

/** Genres come from the first enabled catalog that declares a `genre` extra with options. */
internal fun genreSource(addons: List<AddonInfo>): GenreSource? = genreSources(addons).firstOrNull()

private fun genreSources(addons: List<AddonInfo>) = addons.asSequence().filter { it.enabled }.flatMap { addon ->
    addon.catalogs.asSequence().mapNotNull { catalog ->
        val genre = catalog.extra.firstOrNull { it.name == "genre" && it.options.isNotEmpty() } ?: return@mapNotNull null
        GenreSource(addon.key, catalog.type, catalog.id, genre.options.distinct())
    }
}.distinctBy { it.key }.toList()

/** How long typing pauses before a phone runs the search. */
internal const val TypedSearchDelayMs = 350L

/**
 * The search to run for what is typed in the field, or null for none: nothing new to run (the field already shows
 * those results), or a single letter, which matches too much to be worth a request. An emptied field clears at once.
 */
internal fun typedSearch(typed: String, current: String): String? {
    val next = typed.trim()
    return when {
        next == current -> null
        next.isEmpty() -> ""
        next.length < 2 -> null
        else -> next
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable fun SearchScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit,
    onAddons: () -> Unit, entryFocusRequest: Boolean = false, onEntryFocusHandled: () -> Unit = {}, freshVisit: Int = 0,
    desktop: Boolean = false,
    /** TV: a search run from elsewhere (a cast name) whose first result takes focus when it arrives. */
    landOnResultsFor: String? = null, onLanded: () -> Unit = {}) {
    val tv = LocalTelevision.current
    val metrics = cinemaMetrics()
    var query by rememberSaveable { mutableStateOf(state.query) }
    val keyboard = LocalSoftwareKeyboardController.current
    var focus by rememberSaveable { mutableStateOf("") }
    // The full catalog chooser is a disclosure: closed by default on the search page and on the catalog page.
    var showCatalogs by rememberSaveable { mutableStateOf(false) }
    var resultType by rememberSaveable { mutableStateOf("All") }
    var dismissedWarningFor by rememberSaveable { mutableStateOf<String?>(null) }
    var picker by rememberSaveable { mutableStateOf<String?>(null) }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val queryFocus = remember { FocusRequester() }
    val firstResultFocus = remember { FocusRequester() }
    // TV: Down from the field goes to the control right under it (the first type chip, or Browse catalog filters).
    // By geometry it went to whichever poster was nearest the middle of the wide field, skipping those controls.
    val underField = remember { FocusRequester() }
    val sectionRail = LocalSectionRail.current
    // TV: after the keyboard's Search key, focus should land on the first result instead of staying in the field.
    var pendingResultFocus by remember { mutableStateOf<String?>(null) }
    fun search() {
        model.search(query)
        keyboard?.hide()
        if (tv && query.isNotBlank()) pendingResultFocus = query.trim()
    }
    val discovering = state.discovering
    // Search chosen on the rail or tab bar again: the page starts over at the top, filters closed.
    // TV: Back from a genre's page returns to the genre's tile, which may be rows down the landing page.
    var returnTile by rememberSaveable { mutableStateOf<String?>(null) }
    var handledVisit by rememberSaveable { mutableIntStateOf(freshVisit) }
    if (freshVisit != handledVisit) {
        handledVisit = freshVisit
        returnTile = null
        query = ""; showCatalogs = false; resultType = "All"; picker = null; focus = ""
        // Applied at the next layout, so the first frame of the page is already at the top.
        gridState.requestScrollToItem(0)
    }
    var fieldHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(entryFocusRequest) {
        if (entryFocusRequest) {
            if (discovering) { withFrameNanos { }; runCatching { firstResultFocus.requestFocus() } }
            else {
                // Arriving from the rail's OK the page is still fading in: keep offering focus for a moment until it takes.
                var attempts = 0
                while (!fieldHasFocus && attempts++ < 20) {
                    withFrameNanos { }
                    runCatching { queryFocus.requestFocus() }
                    if (!fieldHasFocus) delay(50)
                }
            }
            onEntryFocusHandled()
        }
    }
    // The field follows a search run elsewhere (a recent search, Search chosen again), but not its own typed search
    // coming back trimmed: that would eat the space just typed between two words.
    LaunchedEffect(state.query) { if (query.trim() != state.query) query = state.query }
    // Phone: results follow the typing, a moment after the last key. A TV's keyboard covers the screen, so there the
    // keyboard's Search key runs it and sends focus to the results.
    val shownQuery by rememberUpdatedState(state.query)
    if (!tv) LaunchedEffect(query) {
        if (typedSearch(query, shownQuery).isNullOrEmpty().not()) delay(TypedSearchDelayMs)
        // Read again after the pause: the keyboard's Search key may have run it meanwhile.
        typedSearch(query, shownQuery)?.let { model.search(it, remember = false) }
    }
    // A typed search is remembered once one of its results is opened, as a submitted one is at once.
    val openResult: (String, String) -> Unit = { type, id ->
        if (!tv && state.query.isNotBlank()) model.rememberSearch(state.query)
        onOpen(type, id)
    }
    var selectedAddon by rememberSaveable { mutableStateOf(state.selectedCatalog?.addonKey.orEmpty()) }
    var selectedCatalog by rememberSaveable { mutableStateOf(state.selectedCatalog?.catalogId.orEmpty()) }
    var selectedType by rememberSaveable { mutableStateOf(state.selectedCatalog?.type.orEmpty()) }
    var extraValues by rememberSaveable { mutableStateOf(HashMap(state.selectedCatalog?.extras.orEmpty())) }
    var extraSelections by rememberSaveable { mutableStateOf(HashMap(state.selectedCatalog?.extraSelections.orEmpty().mapValues { (_, values) -> ArrayList(values) })) }
    LaunchedEffect(state.selectedCatalog) {
        state.selectedCatalog?.let { active ->
            selectedAddon = active.addonKey
            selectedCatalog = active.catalogId
            selectedType = active.type
            extraValues = HashMap(active.extras)
            extraSelections = HashMap(active.extraSelections.mapValues { (_, values) -> ArrayList(values) })
        }
    }
    val catalog = state.addons.firstOrNull { it.key == selectedAddon }?.catalogs?.firstOrNull { it.id == selectedCatalog && it.type == selectedType }
    val active = state.selectedCatalog
    val activeCatalog = active?.let { sel ->
        state.addons.firstOrNull { it.key == sel.addonKey }?.catalogs?.firstOrNull { it.id == sel.catalogId && it.type == sel.type }
    }

    val hasQuery = state.query.isNotBlank()
    val local = remember(state.query, state.catalogRows, state.searchTrendingRows, state.searchRows, state.searchLoading) {
        if (!hasQuery || discovering || state.searchLoading || state.searchRows.any { it.items.isNotEmpty() }) emptyList()
        else (state.searchTrendingRows.orEmpty() + state.catalogRows).asSequence().flatMap { it.items.asSequence() }
            .take(350).filter { media -> (listOf(media.name) + media.alternateTitles).any { similarTitle(state.query, it) } }
            .distinctBy { it.type to it.id }.take(16).groupBy { it.type }.map { (type, matches) ->
                app.kleer.core.CatalogRow("local:$type", "kleer", type, "local", "Similar titles", matches, false)
            }
    }
    val allRows = if (discovering) state.catalogRows else state.searchRows + local
    val rows = allRows.filter {
        discovering || resultType == "All" || it.type == if (resultType == "Movies") "movie" else "series"
    }
    val merged = rows.flatMap { it.items }.distinctBy { it.type to it.id }
    val everything = if (rows.size == allRows.size) merged else allRows.flatMap { it.items }.distinctBy { it.type to it.id }
    // A search for a person reads as their movies, their series, then titles about them; a title search stays one grid.
    val sections = remember(merged, everything, state.query, discovering) {
        if (discovering) listOf(SearchSection("results", null, merged)) else searchSections(everything, merged, state.query)
    }
    val items = sections.flatMap { it.items }
    // Placed result cards by key, for Up to name the card above instead of searching by geometry.
    val cellFocus = remember { HashMap<String, FocusRequester>() }
    val loading = if (discovering) state.catalogLoading else state.searchLoading
    val count = items.size
    // "Refresh search results" pressed in the failed state: that state stays (its button busy) until the search ends,
    // then a remote goes to the first result, or stays on the button if it failed again.
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (!loading && refreshing) {
            refreshing = false
            if (tv && count > 0) { withFrameNanos { }; runCatching { firstResultFocus.requestFocus() } }
        }
    }
    val providers = state.addons.any { it.enabled && it.catalogs.any { catalog ->
        "search" in catalog.extraNames || catalog.extra.any { extra -> extra.name == "search" }
    } }
    // An empty answer from one catalog arrives as an "unavailable" error; only real failures warrant a warning.
    val failedRows = allRows.filter { row -> row.error?.let { it.category != app.kleer.core.CoreErrorCategory.UNAVAILABLE } == true }
    val catalogsWithGenres = remember(state.addons) { genreSources(state.addons) }
    var genreKey by rememberSaveable { mutableStateOf("") }
    val genres = catalogsWithGenres.firstOrNull { it.key == genreKey } ?: catalogsWithGenres.firstOrNull()
    val genreArt = remember(state.catalogRows, genres) { genres?.let { genreArtwork(state.catalogRows, it.genres) }.orEmpty() }
    val trending = if (!discovering && !hasQuery) (state.searchTrendingRows ?: state.catalogRows).firstOrNull { it.items.isNotEmpty() } else null
    val chooserVisible = showCatalogs && (discovering || !hasQuery)

    LaunchedEffect(landOnResultsFor) { if (tv && landOnResultsFor != null) { pendingResultFocus = landOnResultsFor; onLanded() } }
    // "Play X" from outside Kleer opens the title X names as soon as the results are in, so this page can already be
    // leaving when they arrive: focus then stays with the title's page, and Back to these results lands on the first.
    val leaving by rememberUpdatedState(LocalPaneExiting.current)
    LaunchedEffect(pendingResultFocus, state.query, count, loading) {
        val pending = pendingResultFocus ?: return@LaunchedEffect
        if (state.query != pending) return@LaunchedEffect
        if (count > 0) {
            withFrameNanos { }
            if (leaving) sections.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()?.let { focus = cellKey(it) }
            else runCatching { firstResultFocus.requestFocus() }
            pendingResultFocus = null
        } else if (!loading) {
            // Nothing to land on: stay with the query so the next keystroke is a new search.
            pendingResultFocus = null
            runCatching { queryFocus.requestFocus() }
        }
    }
    // TV: "Search titles" on a catalog page closes the page and goes to the search field. Focus used to be left on
    // the button as it disappeared, and fell to the rail.
    var seekQuery by remember { mutableStateOf(false) }
    LaunchedEffect(seekQuery, discovering) {
        if (seekQuery && !discovering) {
            var attempts = 0
            while (!fieldHasFocus && attempts++ < 20) { withFrameNanos { }; runCatching { queryFocus.requestFocus() }; if (!fieldHasFocus) delay(50) }
            seekQuery = false
        }
    }
    val returnTileFocus = remember { FocusRequester() }
    var wasDiscovering by remember { mutableStateOf(discovering) }
    LaunchedEffect(discovering) {
        val back = wasDiscovering && !discovering
        wasDiscovering = discovering
        val tile = returnTile
        if (!tv || !back || tile == null || seekQuery) return@LaunchedEffect
        returnTile = tile   // keeps the requester on the tile while it is looked for
        val row = tile.substringBefore('\n')
        repeat(12) {
            withFrameNanos { }
            if (gridState.layoutInfo.visibleItemsInfo.none { it.key == row }) gridState.scrollBy(gridState.layoutInfo.viewportSize.height * .6f)
            else if (runCatching { returnTileFocus.requestFocus() }.isSuccess) { returnTile = null; return@LaunchedEffect }
        }
        returnTile = null
    }
    // TV: arriving on a catalog page (from Home's See all) puts focus on its first poster, once. Saved, so that coming
    // back from a title's page keeps the poster that opened it instead of landing on the first one again.
    var landedOnCatalog by rememberSaveable { mutableStateOf(false) }
    // TV: a catalog picked in the chooser closes it and lands on the new page's first poster. The chooser used to stay
    // open above the posters, six presses away. [picked] waits for the new catalog rather than the one being replaced.
    var picked by remember { mutableStateOf(false) }
    LaunchedEffect(tv, discovering, count > 0, picked, loading) {
        if (!discovering) landedOnCatalog = false
        else if (tv && !landedOnCatalog && count > 0 && !(picked && loading)) {
            // The chooser stays up, with focus on the chip, until the new posters are there to take it.
            if (picked) { showCatalogs = false; withFrameNanos { }; gridState.scrollToItem(0) }
            withFrameNanos { }
            landedOnCatalog = runCatching { firstResultFocus.requestFocus() }.isSuccess
            if (landedOnCatalog) picked = false
        }
    }
    val pickCatalog = { if (tv) { picked = true; landedOnCatalog = false } }
    val warningFocus = remember { FocusRequester() }
    // A new query or catalog starts at the top; a restored screen keeps its saved scroll.
    val contentKey = if (discovering) "d:${state.selectedCatalog.hashCode()}" else "q:${state.query}"
    var lastContentKey by rememberSaveable { mutableStateOf(contentKey) }
    LaunchedEffect(contentKey) {
        if (contentKey != lastContentKey) { lastContentKey = contentKey; gridState.scrollToItem(0) }
    }
    // Discover pages in automatically as the end of the grid comes into view; "Load more" stays as a fallback.
    val latest by rememberUpdatedState(state)
    LaunchedEffect(discovering, state.catalogHasNextPage, state.catalogLoading) {
        if (!discovering || !state.catalogHasNextPage || state.catalogLoading) return@LaunchedEffect
        snapshotFlow {
            val info = gridState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 8
        }.filter { it }.collect { if (!latest.catalogLoading) model.nextPage() }
    }

    // Desktop uses the TV layout with an editable field. Leave caret movement and selection to the text editor.
    val headerKeys = if (desktop && tv) Modifier.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown || event.isShiftPressed || event.isCtrlPressed ||
            event.isAltPressed || event.isMetaPressed) return@onPreviewKeyEvent false
        val target = when {
            fieldHasFocus && event.key == Key.DirectionDown -> underField
            fieldHasFocus && event.key == Key.DirectionLeft && query.isEmpty() -> sectionRail
            !fieldHasFocus && event.key == Key.DirectionUp -> queryFocus
            else -> null
        } ?: return@onPreviewKeyEvent false
        target.requestFocus()
        true
    } else Modifier
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val spec = posterGridSpec(maxWidth)
        val screenWidth = maxWidth
        Column(Modifier.fillMaxSize()) {
            // Search keeps only the field and its type chips pinned; everything else scrolls with the results.
            if (!discovering) Column(Modifier.fillMaxWidth().then(headerKeys).padding(horizontal = metrics.gutter, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                QueryField("Search movies and series", query, { query = it }, ::search, Modifier.onFocusChanged { fieldHasFocus = it.hasFocus }.focusRequester(queryFocus)
                    .then(if (tv) Modifier.focusProperties {
                        down = underField
                        // Left goes to the rail; by geometry it went to the filters button under the field's icon.
                        sectionRail?.let { left = it }
                    } else Modifier),
                    leadingIcon = Icons.Default.Search, placeholder = "Search movies and series", showLabel = false,
                    onClear = if (query.isNotEmpty()) ({
                        query = ""; model.search(""); keyboard?.hide()
                        if (tv) runCatching { queryFocus.requestFocus() }
                    }) else null, testTag = "search-field", desktop = desktop)
                if (hasQuery) FlowRow(Modifier.onPreviewKeyEvent { event ->
                        // DOWN from the chips always lands on the first result, never on a neighbour by geometry.
                        if (tv && count > 0 && event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                            scope.launch {
                                gridState.scrollToItem(0)
                                withFrameNanos { }
                                runCatching { firstResultFocus.requestFocus() }
                            }
                            true
                        } else false
                    }.then(if (tv) Modifier.focusProperties { enter = { underField } }.focusGroup() else Modifier),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The selected chip is the way into the row, from the field above and from the results below (Up
                    // from any first-row result went to "All").
                    ResultTypes.forEach { type ->
                        key(type) { CinemaChip(type, resultType == type, { resultType = type }, if (resultType == type) Modifier.focusRequester(underField) else Modifier) }
                    }
                    if (!loading && count > 0) CinemaText(if (count == 1) "1 result" else "$count results",
                        Modifier.align(Alignment.CenterVertically).padding(start = 4.dp).statusRegion(),
                        style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, tabular = true)
                } else CinemaButton(if (showCatalogs) "Hide catalogs" else "Catalogs", { showCatalogs = !showCatalogs },
                    Modifier.focusRequester(underField).then(if (tv) Modifier.rowEnd() else Modifier),
                    variant = ButtonVariant.Secondary, size = ButtonSize.Compact, icon = KleerIcons.Tune)
            }
            LazyVerticalGrid(GridCells.Fixed(spec.columns), Modifier.fillMaxWidth().weight(1f), state = gridState,
                contentPadding = PaddingValues(start = spec.padding, end = spec.padding, top = 8.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(spec.rowGap),
                horizontalArrangement = Arrangement.spacedBy(spec.columnGap)) {
                fun full(key: Any, content: @Composable LazyGridItemScope.() -> Unit) =
                    item(key = key, span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = spec.bleed)) { content() }
                    }

                if (discovering) full("discover-header") {
                    DiscoverHeader(state, active, activeCatalog, model, chooserOpen = showCatalogs,
                        onToggleChooser = { showCatalogs = !showCatalogs }, onPicker = { picker = it },
                        onSearch = { if (tv) seekQuery = true; model.search("") }, padTop = metrics.gutter / 2)
                }
                if (chooserVisible) full("catalogs") {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        CinemaText(if (discovering) "All catalogs" else "Browse catalogs", style = CinemaStyle.TitleM, semanticHeading = true)
                        val labelled = state.addons.filter { it.enabled }.flatMap { addon ->
                            addon.catalogs.map { Triple(addon, it, catalogChipLabel(it.name, it.type)) }
                        }.distinctBy { (addon, item, _) -> Triple(addon.key, item.type, item.id) }
                        val ambiguous = labelled.groupingBy { it.third }.eachCount().filterValues { it > 1 }.keys
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            labelled.forEach { (addon, item, label) ->
                                key(addon.key, item.type, item.id) {
                                    CinemaChip(if (label in ambiguous) "$label · ${addon.displayName}" else label,
                                        selectedAddon == addon.key && selectedCatalog == item.id && selectedType == item.type, {
                                            selectedAddon = addon.key; selectedCatalog = item.id; selectedType = item.type
                                            extraValues = hashMapOf(); extraSelections = hashMapOf()
                                            if (item.requiredExtras.isEmpty()) { model.openCatalog(addon.key, item.type, item.id, emptyMap()); pickCatalog() }
                                        })
                                }
                            }
                        }
                        if (catalog != null) {
                            val declared = (catalog.extra + catalog.extraNames.filter { name -> catalog.extra.none { it.name == name } }
                                .map { name -> AddonExtra(name, name in catalog.requiredExtras) }).filter { it.name != "skip" }
                            declared.forEach { extra ->
                                val required = extra.required || extra.name in catalog.requiredExtras
                                val title = if (extra.name == "search") "Search in this catalog" else extra.name.replaceFirstChar { it.uppercase() }
                                if (extra.options.isEmpty()) QueryField(if (required) "$title (required)" else title,
                                    extraValues[extra.name].orEmpty(), { value ->
                                        extraValues = HashMap(extraValues).apply { put(extra.name, value) }
                                    }, {}, desktop = desktop) else {
                                    val chosen = extraSelections[extra.name].orEmpty()
                                    val limit = extra.optionsLimit.coerceAtLeast(1)
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
                                            CinemaText(title, style = CinemaStyle.TitleS)
                                            CinemaText(buildString {
                                                append(if (required) "Required" else "Optional")
                                                if (limit > 1) append(" · pick up to $limit")
                                            }, Modifier.padding(bottom = 1.dp), style = CinemaStyle.Caption, color = CinemaColors.TextTertiary)
                                        }
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            extra.options.forEach { option ->
                                                CinemaChip(option, option in chosen, {
                                                    val updated = if (option in chosen) chosen - option else if (limit == 1) listOf(option) else chosen + option
                                                    extraSelections = HashMap(extraSelections).apply { put(extra.name, ArrayList(updated)) }
                                                }, Modifier.describedAs("${extra.name}: $option"),
                                                    enabled = option in chosen || limit == 1 || chosen.size < limit)
                                            }
                                        }
                                    }
                                }
                            }
                            // Brought into view with room under it: scrolled the least it could, the button sat cut by the
                            // bottom edge of the television's screen.
                            val roomUnder = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                            Box(Modifier.bringIntoViewRequester(roomUnder).padding(bottom = if (tv) 48.dp else 0.dp)) {
                                CinemaButton("Open catalog", {
                                    model.openCatalog(selectedAddon, selectedType, selectedCatalog, extraValues.filterValues { it.isNotBlank() }, extraSelections)
                                    pickCatalog()
                                }, Modifier.onFocusChanged { if (it.isFocused && tv) scope.launch { withFrameNanos { }; runCatching { roomUnder.bringIntoView() } } },
                                    variant = ButtonVariant.Primary)
                            }
                        }
                    }
                }
                state.message?.let { message -> full("message") {
                    InlineBanner(message, Modifier.statusRegion(), tone = FeedbackTone.Warning)
                } }

                // Empty query: recent searches, genre tiles and the first catalog's row replace the blank page.
                if (!hasQuery && !discovering && !chooserVisible) {
                    if (state.recentSearches.isNotEmpty()) full("recent") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionHeader("Recent searches")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                state.recentSearches.forEach { recent ->
                                    key(recent) { CinemaChip(recent, false, { query = recent; search() }, icon = KleerIcons.History) }
                                }
                            }
                            CinemaButton("Clear recent searches", { model.clearRecentSearches() },
                                variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                        }
                    }
                    if (genres != null) {
                        full("genre-header") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SectionHeader(when (genres.type) {
                                    "movie" -> "Movie genres"
                                    "series" -> "Series genres"
                                    else -> "Browse by genre"
                                })
                                fun label(source: GenreSource): String {
                                    val addon = state.addons.first { it.key == source.addonKey }
                                    val catalog = addon.catalogs.first { it.id == source.catalogId && it.type == source.type }
                                    return "${addon.displayName} · ${shelfTitle(catalog.name, source.type).heading}"
                                }
                                if (catalogsWithGenres.size == 1) CinemaText(label(genres), muted = true)
                                else ChoiceRow("Genre catalog", genres.key, catalogsWithGenres.map { label(it) to it.key },
                                    KleerIcons.Tune) { genreKey = it }
                            }
                        }
                        val perRow = (screenWidth / 190.dp).toInt().coerceIn(2, 5)
                        genres.genres.chunked(perRow).forEachIndexed { index, chunk ->
                            full("genre-row-$index") {
                                Row(Modifier.fillMaxWidth().padding(vertical = if (tv) 4.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 10.dp)) {
                                    chunk.forEachIndexed { index, genre ->
                                        GenreTile(genre, genreArt[genre], {
                                            returnTile = "genre-row-${genres.genres.indexOf(genre) / perRow}\n$genre"
                                            model.openCatalog(genres.addonKey, genres.type, genres.catalogId, emptyMap(), mapOf("genre" to listOf(genre)))
                                        }, Modifier.weight(1f).then(if (tv) gridRowEnd(index, chunk.size, perRow) else Modifier)
                                            .then(if (tv && returnTile?.substringAfter('\n') == genre) Modifier.focusRequester(returnTileFocus) else Modifier))
                                    }
                                    repeat(perRow - chunk.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                    if (trending != null) {
                        // Named for the catalog it comes from (Popular Movies, say): nothing here measures what is trending.
                        full("trending-header") { SectionHeader(shelfTitle(trending.name, trending.type).heading,
                            supporting = state.addons.firstOrNull { it.key == trending.addonKey }?.name?.trim()?.takeIf { it.isNotEmpty() }) }
                        resultCells(trending.items.take(spec.columns * 2), "trending:", spec, tv, { focus }, { focus = it }, onOpen, firstResultFocus = null)
                    } else if (genres == null && state.recentSearches.isEmpty()) full("idle") {
                        EmptyState("Find something to watch", "Search a title, or browse catalog filters to explore what your addons offer.",
                            icon = Icons.Default.Search)
                    }
                }

                if (loading) full("loading") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CinemaText(if (discovering) "Loading catalog…" else "Searching…", Modifier.statusRegion(),
                            style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
                        // A long wait says so; a search can be asked again (issue #41).
                        if (rememberLongWait(true)) {
                            LongWaitNote("This is taking longer than usual. Your addons may be slow to answer.")
                            if (!discovering) CinemaButton("Try again", { model.retrySearch() }, variant = ButtonVariant.Glass,
                                size = ButtonSize.Compact, icon = Icons.Default.Refresh)
                        }
                    }
                }
                val warned = failedRows.isNotEmpty() && count > 0 && dismissedWarningFor != state.query + "|" + discovering
                if (warned) full("provider-errors") {
                    // TV: the warning is a stop between the chips and the first row of posters (Up from that row
                    // reaches it); its buttons used to be out of the remote's reach. A button that goes away under
                    // the remote hands focus to the first poster.
                    val toPosters = { if (tv && runCatching { firstResultFocus.requestFocus() }.isFailure) runCatching { underField.requestFocus() } }
                    SourceWarning(onRetry = { toPosters(); if (discovering) failedRows.first().let(model::retryCatalog) else model.retrySearch() },
                        onDismiss = { toPosters(); dismissedWarningFor = state.query + "|" + discovering },
                        retryFocus = warningFocus, up = underField.takeIf { tv && !discovering }, down = firstResultFocus.takeIf { tv })
                }
                if ((!loading || refreshing) && (hasQuery || discovering) && count == 0) full("empty") {
                    val filtered = !discovering && resultType != "All" && allRows.any { it.items.isNotEmpty() }
                    when {
                        discovering -> EmptyState("Nothing here yet",
                            if (failedRows.isNotEmpty()) "This catalog isn’t responding. Try again in a moment." else "No titles match these catalog filters.",
                            icon = KleerIcons.Tune) {
                            if (failedRows.isNotEmpty()) CinemaButton("Retry catalog", { failedRows.first().let(model::retryCatalog) },
                                variant = ButtonVariant.Primary)
                            CinemaButton("Clear catalog filters", {
                                extraValues = hashMapOf(); extraSelections = hashMapOf()
                                state.selectedCatalog?.let { active ->
                                    model.openCatalog(active.addonKey, active.type, active.catalogId, emptyMap())
                                }
                            }, variant = if (failedRows.isEmpty()) ButtonVariant.Primary else ButtonVariant.Secondary)
                        }
                        !providers -> EmptyState("No search addons", "None of your enabled addons can search.",
                            icon = Icons.Default.Search) {
                            CinemaButton("Manage addons", onAddons, variant = ButtonVariant.Primary)
                        }
                        filtered -> EmptyState("No $resultType results", "No results match the $resultType filter.",
                            icon = Icons.Default.Search) {
                            CinemaButton("Clear result filter", { resultType = "All" }, variant = ButtonVariant.Primary)
                        }
                        // While a refresh runs the button stays, busy, and keeps the remote; it used to vanish with the
                        // message and leave focus on the "All" chip.
                        refreshing || failedRows.isNotEmpty() -> EmptyState("Couldn’t load results",
                            "Some sources aren’t responding. Refresh to try again.", icon = Icons.Default.Search) {
                            CinemaButton(if (refreshing) "Refreshing…" else "Refresh search results", { refreshing = true; model.retrySearch() },
                                Modifier.describedAs("Refresh search results"), variant = ButtonVariant.Primary,
                                icon = Icons.Default.Refresh, enabled = !refreshing)
                        }
                        else -> EmptyState("No results for “${state.query}”", "Try another title or a different spelling.",
                            icon = Icons.Default.Search)
                    }
                }
                if (loading && !refreshing && count == 0 && (hasQuery || discovering)) {
                    items(spec.columns * 2, key = { "skeleton-$it" }) { PosterSkeleton(Modifier.padding(spec.bleed).width(spec.posterWidth)) }
                }

                if (hasQuery || discovering) {
                    val filled = sections.filter { it.items.isNotEmpty() }
                    filled.forEachIndexed { index, section ->
                        if (section.title != null) full("section:${section.key}") {
                            SectionHeader(section.title, Modifier.padding(top = if (index == 0) 4.dp else 12.dp))
                        }
                        // TV: Up and Down keep the column, across into the section above or below, and Up from the
                        // first row reaches the type chips. By geometry they drifted to the far end of a row that had
                        // scrolled away, since the grid brings back the card nearest in its own order first.
                        val above = filled.getOrNull(index - 1)
                        val below = filled.getOrNull(index + 1)
                        resultCells(section.items, "", spec, tv, { focus }, { focus = it }, openResult,
                            if (index == 0) firstResultFocus else null, cells = cellFocus, onMove = onMove@{ at, up ->
                                val size = section.items.size
                                val column = at % spec.columns
                                val here = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == cellKey(section.items[at]) }?.index
                                    ?: return@onMove false
                                val lastRowStart = (size - 1) / spec.columns * spec.columns
                                val (target, gridIndex) = when {
                                    up && at >= spec.columns -> section.items[at - spec.columns] to here - spec.columns
                                    up && above != null -> {
                                        val j = minOf((above.items.size - 1) / spec.columns * spec.columns + column, above.items.size - 1)
                                        above.items[j] to here - at - (if (section.title != null) 1 else 0) - (above.items.size - j)
                                    }
                                    up && warned -> {
                                        scope.launch { gridState.scrollToItem(0); withFrameNanos { }; runCatching { warningFocus.requestFocus() } }
                                        return@onMove true
                                    }
                                    up && !discovering -> {
                                        scope.launch { gridState.scrollToItem(0) }
                                        return@onMove runCatching { underField.requestFocus() }.isSuccess
                                    }
                                    up -> return@onMove false
                                    at < lastRowStart -> minOf(at + spec.columns, size - 1).let { section.items[it] to here + (it - at) }
                                    below != null -> {
                                        val j = minOf(column, below.items.size - 1)
                                        below.items[j] to here + (size - at) + (if (below.title != null) 1 else 0) + j
                                    }
                                    else -> return@onMove false
                                }
                                val key = cellKey(target)
                                if (gridState.layoutInfo.visibleItemsInfo.any { it.key == key })
                                    cellFocus[key]?.let { return@onMove runCatching { it.requestFocus() }.isSuccess }
                                scope.launch {
                                    // Down: the target row at the bottom edge; Up: at the top.
                                    if (up) gridState.scrollToItem(gridIndex.coerceAtLeast(0))
                                    else gridState.scrollToItem(gridIndex, -(gridState.layoutInfo.viewportSize.height / 2))
                                    withFrameNanos { }
                                    cellFocus[key]?.let { runCatching { it.requestFocus() } }
                                }
                                true
                            })
                    }
                }

                if (discovering && state.catalogHasNextPage) full("load-more") {
                    CinemaButton("Load more", { model.nextPage() }, enabled = !state.catalogLoading, variant = ButtonVariant.Secondary)
                } else if (discovering && !state.catalogLoading && count > 0) full("catalog-end") {
                    CinemaText("End of catalog.", Modifier.statusRegion(), style = CinemaStyle.Caption, color = CinemaColors.TextTertiary)
                }
            }
        }
    }

    val pickerExtra = picker?.let { name -> activeCatalog?.extra?.firstOrNull { it.name == name } }
    if (pickerExtra != null && active != null && activeCatalog != null) {
        val required = pickerExtra.required || pickerExtra.name in activeCatalog.requiredExtras
        val current = active.extraSelections[pickerExtra.name]?.firstOrNull() ?: active.extras[pickerExtra.name].orEmpty()
        val anyLabel = if (extraPickerLabel(pickerExtra.name) == "Sort") "Default" else "All"
        val options = (if (required) emptyList() else listOf(anyLabel to "")) + pickerExtra.options.distinct().map { it to it }
        ChoiceSheet(extraPickerLabel(pickerExtra.name), options, current, { value ->
            val selections = HashMap(active.extraSelections.mapValues { (_, values) -> ArrayList(values) })
            if (value.isEmpty()) selections.remove(pickerExtra.name) else selections[pickerExtra.name] = arrayListOf(value)
            model.openCatalog(active.addonKey, active.type, active.catalogId, active.extras - pickerExtra.name, selections)
        }, onDismiss = { picker = null })
    }
}

/** Catalog page header: friendly title, then one compact row of Type, Genre/Sort pickers and the catalog chooser. */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun DiscoverHeader(state: BrowseUiState, active: CatalogSelection?, catalog: AddonCatalog?, model: BrowseViewModel,
    chooserOpen: Boolean, onToggleChooser: () -> Unit, onPicker: (String) -> Unit, onSearch: () -> Unit, padTop: androidx.compose.ui.unit.Dp) {
    val title = catalog?.let { catalogChipLabel(it.name, it.type) } ?: "Browse"
    val current = active?.let { CatalogRef(it.addonKey, catalog ?: AddonCatalog(it.catalogId, it.type, title)) }
    val types = current?.let { discoverTypes(state.addons, it) }.orEmpty()
    val pickers = catalog?.extra.orEmpty().filter { it.options.isNotEmpty() && it.name != "skip" && it.name != "search" }.take(3)
    Column(Modifier.padding(top = padTop.coerceAtMost(16.dp)), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CinemaText(title, Modifier.weight(1f), style = CinemaStyle.Headline, maxLines = 2, semanticHeading = true)
            // TV: alone in its row, so Left goes to the rail like the start of any row (it used to drop to a chip below).
            val rail = LocalSectionRail.current
            CinemaIconButton(Icons.Default.Search, "Search titles", onSearch,
                if (LocalTelevision.current && rail != null) Modifier.focusProperties { left = rail }.rowEnd() else Modifier,
                variant = ButtonVariant.Ghost)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (current != null && types.size > 1) types.forEach { type ->
                CinemaChip(mediaTypePlural(type), type == current.catalog.type, {
                    // Movies/Series keeps the genre (and sort) picked on this page wherever the other catalog offers it.
                    val picks = active?.let { sel -> sel.extraSelections + sel.extras.filterValues { it.isNotBlank() }.mapValues { listOf(it.value) } }.orEmpty()
                    catalogForType(state.addons, current, type, picks)?.let { target ->
                        if (type != current.catalog.type) model.openCatalog(target.addonKey, target.catalog.type, target.catalog.id,
                            emptyMap(), carriedSelections(picks, target.catalog))
                    }
                })
            }
            pickers.forEach { extra ->
                val value = active?.extraSelections?.get(extra.name)?.firstOrNull() ?: active?.extras?.get(extra.name)
                val label = extraPickerLabel(extra.name)
                CinemaChip(if (value.isNullOrBlank()) label else "$label: $value", !value.isNullOrBlank(), { onPicker(extra.name) },
                    Modifier.describedAs(if (value.isNullOrBlank()) "Choose $label" else "$label: $value. Change"),
                    icon = Icons.Default.KeyboardArrowDown)
            }
            CinemaChip(if (chooserOpen) "Hide catalogs" else "All catalogs", chooserOpen, onToggleChooser, icon = KleerIcons.Tune)
        }
    }
}

/** A thin, dismissable notice that some addons did not answer; results stay the focus of the page. */
@Composable private fun SourceWarning(onRetry: () -> Unit, onDismiss: () -> Unit, retryFocus: FocusRequester? = null,
    up: FocusRequester? = null, down: FocusRequester? = null) {
    val route = Modifier.focusProperties { up?.let { this.up = it }; down?.let { this.down = it } }
    Row(Modifier.fillMaxWidth().clip(CinemaShapes.Pill).background(CinemaColors.WarningContainer).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Default.Warning, null, Modifier.size(16.dp), tint = CinemaColors.Warning)
        CinemaText("Some sources aren’t responding", Modifier.weight(1f).statusRegion(), style = CinemaStyle.BodyS, maxLines = 1)
        CinemaButton("Retry", onRetry, variant = ButtonVariant.Ghost, size = ButtonSize.Compact,
            modifier = Modifier.describedAs("Refresh search results").then(if (retryFocus != null) Modifier.focusRequester(retryFocus) else Modifier).then(route))
        CinemaIconButton(Icons.Default.Close, "Dismiss warning", onDismiss, route.rowEnd(),
            variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
    }
}

private fun cellKey(media: MediaItem) = media.titleKey

/**
 * Poster cells for [items]. On TV, with [cells] and [onMove], each placed card files its requester in [cells] under
 * its key, and Up or Down is handed to [onMove] with the card's index and whether it is Up (false: left to geometry).
 */
private fun LazyGridScope.resultCells(items: List<MediaItem>, prefix: String, spec: PosterGridSpec, tv: Boolean, focus: () -> String,
    onFocus: (String) -> Unit, onOpen: (String, String) -> Unit, firstResultFocus: FocusRequester?,
    cells: MutableMap<String, FocusRequester>? = null, onMove: ((Int, Boolean) -> Boolean)? = null) {
    itemsIndexed(items, key = { _, media -> prefix + cellKey(media) }) { index, media ->
        val restore = if (tv) restorationFocus(prefix + cellKey(media), focus, onFocus) else Modifier
        val steer = if (tv && cells != null && onMove != null) {
            val requester = remember { FocusRequester() }
            val key = cellKey(media)
            DisposableEffect(key, cells) { onDispose { if (cells[key] === requester) cells.remove(key) } }
            Modifier.focusRequester(requester).onPlaced { cells[key] = requester }.onPreviewKeyEvent { event ->
                event.type == KeyEventType.KeyDown && (event.key == Key.DirectionUp || event.key == Key.DirectionDown) &&
                    onMove(index, event.key == Key.DirectionUp)
            }
        } else Modifier
        PosterCard(media.name, media.poster, { onOpen(media.type, media.id) },
            Modifier.then(restore).then(steer).then(if (index == 0 && firstResultFocus != null) Modifier.focusRequester(firstResultFocus) else Modifier)
                .then(if (tv) gridRowEnd(index, items.size, spec.columns) else Modifier),
            width = spec.posterWidth, actions = PosterActions(media) { onOpen(media.type, media.id) },
            caption = listOfNotNull(mediaTypeSingular(media.type), media.releaseInfo).joinToString(" · "), showTitle = true)
    }
}

/** Genre tile: artwork from a title in that genre under a scrim, or a muted per-genre gradient when none is loaded. */
@Composable private fun GenreTile(genre: String, art: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tv = LocalTelevision.current
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val hue = (genre.lowercase().hashCode().mod(360)).toFloat()
    val top = Color.hsv(hue, .46f, .42f)
    val bottom = Color.hsv((hue + 24f) % 360f, .52f, .24f)
    Box(modifier.height(if (tv) 96.dp else 84.dp).describedAs("Browse $genre")
        .focusTrail()
        .onFocusChanged { focused = it.isFocused }
        .actionCursor()
        .artworkFocus(focused, interaction, CinemaShapes.L, scale = if (tv) 1.04f else 1f)
        .clip(CinemaShapes.L).background(Brush.linearGradient(listOf(top, bottom)))
        .clickable(interactionSource = interaction, indication = if (tv) null else LocalIndication.current, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.BottomStart) {
        if (art != null) CinemaArtwork(art, genre, Modifier.matchParentSize(), showName = false)
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            listOf(Color.Black.copy(alpha = if (art != null) .15f else 0f), Color.Black.copy(alpha = if (art != null) .75f else .2f)))))
        CinemaText(genre, Modifier.padding(horizontal = 14.dp, vertical = 10.dp), style = CinemaStyle.TitleM, maxLines = 2,
            color = CinemaColors.TextPrimary)
    }
}

/**
 * Phones and desktops accept typing on focus, including the desktop's TV layout. On a TV, [TvSafeTextField]
 * waits for OK before opening the keyboard so a remote can move past the field.
 */
@Composable fun QueryField(label: String, value: String, onChange: (String) -> Unit, onSearch: () -> Unit,
    modifier: Modifier = Modifier, leadingIcon: ImageVector? = null, placeholder: String? = null,
    onClear: (() -> Unit)? = null, showLabel: Boolean = true, testTag: String? = null, desktop: Boolean = false) {
    val tagged = modifier.then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
    if (LocalTelevision.current && !desktop) TvSafeTextField(value, onChange, label, Modifier.fillMaxWidth(), fieldModifier = tagged,
        placeholder = placeholder, leadingIcon = leadingIcon, onClear = onClear, imeAction = ImeAction.Search,
        onImeAction = onSearch, showLabel = showLabel)
    else CinemaTextField(value, onChange, label, Modifier.fillMaxWidth(), fieldModifier = tagged,
        placeholder = placeholder, leadingIcon = leadingIcon, onClear = onClear, imeAction = ImeAction.Search,
        onImeAction = onSearch, showLabel = showLabel)
}
