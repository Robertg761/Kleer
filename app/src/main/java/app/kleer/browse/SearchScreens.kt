package app.kleer.browse

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import app.kleer.core.*
import app.kleer.ui.*
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.CachePolicy
import androidx.compose.ui.platform.LocalContext

@Composable fun SearchScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit) =
    SearchScreen(state, model, onOpen, {})

@OptIn(ExperimentalLayoutApi::class)
@Composable fun SearchScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit,
    onAddons: () -> Unit, entryFocusRequest: Boolean = false, onEntryFocusHandled: () -> Unit = {}) {
    var query by rememberSaveable { mutableStateOf(state.query) }
    val keyboard = LocalSoftwareKeyboardController.current
    fun search() { model.search(query); keyboard?.hide() }
    var focus by rememberSaveable { mutableStateOf("") }
    var showCatalogs by rememberSaveable { mutableStateOf(state.discovering) }
    var resultType by rememberSaveable { mutableStateOf("All") }
    val listState = rememberLazyListState()
    val queryFocus = remember { FocusRequester() }
    LaunchedEffect(entryFocusRequest) {
        if (entryFocusRequest) {
            // The query may have left composition after browsing a long result list.
            listState.scrollToItem(1)
            withFrameNanos { }
            queryFocus.requestFocus()
            onEntryFocusHandled()
        }
    }
    LaunchedEffect(state.query) { query = state.query }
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
            showCatalogs = true
        }
    }
    val catalog = state.addons.firstOrNull { it.key == selectedAddon }?.catalogs?.firstOrNull { it.id == selectedCatalog && it.type == selectedType }
    LazyColumn(Modifier.fillMaxSize(), state = listState, verticalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(20.dp)) {
        item { CinemaText("Find something worth watching", heading = true) }
        item {
            QueryField("Search movies and series", query, { query = it }, ::search, Modifier.focusRequester(queryFocus))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CinemaAction("Search", enabled = query.isNotBlank(), primary = true, onClick = ::search)
                if (query.isNotEmpty()) CinemaAction("Clear") { query = ""; model.search(""); keyboard?.hide() }
            }
        }
        if (state.recentSearches.isNotEmpty() && state.query.isBlank() && !state.discovering) item {
            CinemaText("Recent searches", heading = true)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = if (LocalTelevision.current) PaddingValues(8.dp) else PaddingValues(0.dp)) {
                items(state.recentSearches, key = { it }) { recent -> CinemaAction(recent) { query = recent; search() } }
            }
            CinemaAction("Clear recent searches") { model.clearRecentSearches() }
        }
        item { CinemaAction(if (showCatalogs) "Hide catalog filters" else "Browse catalog filters") { showCatalogs = !showCatalogs } }
        if (showCatalogs) item {
            CinemaText("Discover catalogs", heading = true)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = if (LocalTelevision.current) PaddingValues(8.dp) else PaddingValues(0.dp)) {
                state.addons.filter { it.enabled }.forEach { addon ->
                    items(addon.catalogs, key = { addon.key + it.type + it.id }) { item ->
                        CinemaAction("${addon.displayName} · ${item.name} · ${item.type}", selected = selectedAddon == addon.key && selectedCatalog == item.id && selectedType == item.type) {
                            selectedAddon = addon.key; selectedCatalog = item.id; selectedType = item.type; extraValues = hashMapOf(); extraSelections = hashMapOf()
                            if (item.requiredExtras.isEmpty()) model.openCatalog(addon.key, item.type, item.id, emptyMap())
                        }
                    }
                }
            }
        }
        if (showCatalogs && catalog != null) item {
            CinemaText("${catalog.name} · ${catalog.type}")
            val declared = (catalog.extra + catalog.extraNames.filter { name -> catalog.extra.none { it.name == name } }
                .map { name -> AddonExtra(name, name in catalog.requiredExtras) }).filter { it.name != "skip" }
            declared.forEach { extra ->
                val label = extra.name.replaceFirstChar { it.uppercase() } + if (extra.required || extra.name in catalog.requiredExtras) " · required" else " · optional"
                if (extra.options.isEmpty()) QueryField(label, extraValues[extra.name].orEmpty(), { value ->
                    extraValues = HashMap(extraValues).apply { put(extra.name, value) }
                }, {}) else {
                    val chosen = extraSelections[extra.name].orEmpty()
                    val limit = extra.optionsLimit.coerceAtLeast(1)
                    CinemaText("$label · choose up to $limit", muted = true)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        extra.options.forEach { option ->
                            CinemaAction(option, Modifier.actionDescription("${extra.name}: $option"), selected = option in chosen,
                                enabled = option in chosen || limit == 1 || chosen.size < limit) {
                                val updated = if (option in chosen) chosen - option else if (limit == 1) listOf(option) else chosen + option
                                extraSelections = HashMap(extraSelections).apply { put(extra.name, ArrayList(updated)) }
                            }
                        }
                    }
                }
            }
            CinemaAction("Open catalog", primary = true) {
                model.openCatalog(selectedAddon, selectedType, selectedCatalog, extraValues.filterValues { it.isNotBlank() }, extraSelections)
            }
        }
        state.message?.let { message -> item { CinemaText(message, Modifier.browseStatus(), muted = true) } }
        if (state.query.isNotEmpty() && !state.discovering) item { CinemaText("Results for “${state.query}”", heading = true) }
        if (state.query.isNotEmpty() && !state.discovering) item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = if (LocalTelevision.current) PaddingValues(8.dp) else PaddingValues(0.dp)) {
                items(listOf("All", "Movies", "Series")) { type -> CinemaAction(type, selected = resultType == type) { resultType = type } }
            }
        }
        val allRows = if (state.discovering) state.catalogRows else state.searchRows
        val rows = allRows.filter {
            state.discovering || resultType == "All" || it.type == if (resultType == "Movies") "movie" else "series"
        }
        val loading = if (state.discovering) state.catalogLoading else state.searchLoading
        val count = rows.sumOf { it.items.size }
        val providers = state.addons.any { it.enabled && it.catalogs.any { catalog ->
            "search" in catalog.extraNames || catalog.extra.any { extra -> extra.name == "search" }
        } }
        if (loading) item { CinemaText(if (state.discovering) "Loading catalog…" else "Searching…", Modifier.browseStatus(), muted = true) }
        else if (state.query.isBlank() && !state.discovering) item {
            CinemaText("Search a title or browse catalog filters.", muted = true)
        } else if (count == 0) item {
            CinemaText(when {
                state.discovering -> "No titles match these catalog filters."
                !providers -> "No enabled search providers are available."
                resultType != "All" && allRows.any { it.items.isNotEmpty() } -> "No results match the $resultType filter."
                allRows.any { it.error != null } -> "Search providers could not return results. Try refreshing."
                else -> "No results for “${state.query}”. Try another title."
            }, Modifier.browseStatus(), muted = true)
            if (!state.discovering && resultType != "All") CinemaAction("Clear result filter") { resultType = "All" }
            if (state.discovering) CinemaAction("Clear catalog filters") {
                extraValues = hashMapOf(); extraSelections = hashMapOf()
                state.selectedCatalog?.let { active ->
                    model.openCatalog(active.addonKey, active.type, active.catalogId, emptyMap())
                }
            }
            if (!state.discovering && !providers) CinemaAction("Manage addons", onClick = onAddons)
        } else if (!state.discovering) item { CinemaText("$count results available.", Modifier.browseStatus(), muted = true) }
        items(rows, key = { it.key }) { row -> CatalogShelf(row, state.addons.firstOrNull { it.key == row.addonKey }?.displayName.orEmpty(), focus, { focus = it }, onOpen,
            onMore = null, onRetry = { if (state.discovering) model.retryCatalog(row) else model.retrySearch() },
            retryLabel = if (state.discovering) "Retry catalog" else "Refresh search results") }
        if (state.discovering && state.catalogHasNextPage) item {
            CinemaAction("Load more", enabled = !state.catalogLoading) { model.nextPage() }
        } else if (state.discovering && !state.catalogLoading && count > 0) item {
            CinemaText("End of catalog.", Modifier.browseStatus(), muted = true)
        }
    }
}

@Composable fun QueryField(label: String, value: String, onChange: (String) -> Unit, onSearch: () -> Unit,
    modifier: Modifier = Modifier) {
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        CinemaText(label, muted = true)
        BasicTextField(value, onChange, modifier.semantics { contentDescription = label }.fillMaxWidth().heightIn(min = 56.dp).onFocusChanged { focused = it.isFocused }
            .border(if (focused) 3.dp else 1.dp, if (focused) CinemaMint else Color(0xFF526174), RoundedCornerShape(12.dp)).padding(16.dp),
            singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = 18.sp), cursorBrush = SolidColor(CinemaMint),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSearch() }))
    }
}

