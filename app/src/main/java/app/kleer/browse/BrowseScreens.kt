package app.kleer.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kleer.core.*
import app.kleer.playback.formatPlaybackTime
import app.kleer.ui.*
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest

@Composable fun HomeScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit, onAddons: () -> Unit) {
    var focus by rememberSaveable { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.dp), contentPadding = PaddingValues(20.dp)) {
        item { CinemaText("Your next good watch", heading = true); CinemaText("Stories from your installed catalogs", muted = true) }
        val continuing = state.library.filter { !it.watched && it.positionMs > 0 && it.durationMs > it.positionMs }
        if (continuing.isNotEmpty()) item {
            CinemaText("Continue watching", heading = true)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                itemsIndexed(continuing, key = { index, it -> "${it.type}:${it.id}:$index" }) { _, entry ->
                    MediaCard(entry.name, entry.poster, "Resume · ${formatPlaybackTime(entry.positionMs)}",
                        restorationFocus("resume:${entry.type}:${entry.id}", focus) { focus = it }) { onOpen(entry.type, entry.id) }
                }
            }
        }
        if (state.catalogRows.isEmpty()) item {
            CinemaText(if (state.loading) "Loading catalogs…" else "No catalogs to show yet.", muted = true)
            CinemaText("Install a catalog addon to browse. Stream addons provide sources after you choose a title.", muted = true)
            CinemaAction("Manage addons", onClick = onAddons)
        }
        items(state.catalogRows, key = { it.key }) { row ->
            CatalogShelf(row, state.addons.firstOrNull { it.key == row.addonKey }?.name.orEmpty(), focus, { focus = it }, onOpen,
                onMore = { model.openCatalog(row.addonKey, row.type, row.catalogId, emptyMap()) },
                onRetry = { model.retryCatalog(row) })
        }
    }
}

@Composable fun SearchScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit) {
    var query by rememberSaveable { mutableStateOf(state.query) }
    var focus by rememberSaveable { mutableStateOf("") }
    var selectedAddon by rememberSaveable { mutableStateOf("") }
    var selectedCatalog by rememberSaveable { mutableStateOf("") }
    var selectedType by rememberSaveable { mutableStateOf("") }
    var extraValues by rememberSaveable { mutableStateOf(hashMapOf<String, String>()) }
    LaunchedEffect(state.query) { if (state.query.isEmpty() && query.isNotEmpty()) query = "" }
    val catalog = state.addons.firstOrNull { it.key == selectedAddon }?.catalogs?.firstOrNull { it.id == selectedCatalog && it.type == selectedType }
    fun submitCatalog() {
        model.openCatalog(selectedAddon, selectedType, selectedCatalog, extraValues.filterValues { it.isNotBlank() })
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(20.dp)) {
        item { CinemaText("Find something worth watching", heading = true) }
        item {
            QueryField("Search movies and series", query, { query = it }, { model.search(query) })
            CinemaAction("Search", enabled = query.isNotBlank()) { model.search(query) }
        }
        item { CinemaText("Discover catalogs", heading = true) }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.addons.filter { it.enabled }.forEach { addon ->
                    itemsIndexed(addon.catalogs, key = { index, item -> "${addon.key}:${item.type}:${item.id}:$index" }) { _, item ->
                        val isSelected = selectedAddon == addon.key && selectedCatalog == item.id && selectedType == item.type
                        CinemaAction("${if (isSelected) "✓ " else ""}${addon.name} · ${item.name} · ${item.type}") {
                            selectedAddon = addon.key; selectedCatalog = item.id; selectedType = item.type; extraValues = hashMapOf()
                            if (item.requiredExtras.isEmpty()) model.openCatalog(addon.key, item.type, item.id, emptyMap())
                        }
                    }
                }
            }
        }
        if (catalog != null) item {
            CinemaText("${catalog.name} · ${catalog.type}")
            catalog.extraNames.filter { it != "skip" }.forEach { name ->
                QueryField(name.replaceFirstChar { it.uppercase() } + if (name in catalog.requiredExtras) " · required" else " · optional",
                    extraValues[name].orEmpty(), { value -> extraValues = HashMap(extraValues).apply { put(name, value) } }, ::submitCatalog)
            }
            CinemaAction("Open catalog", onClick = ::submitCatalog)
        }
        state.message?.let { message -> item { CinemaText(message, muted = true) } }
        if (state.query.isNotEmpty()) item { CinemaText("Results for “${state.query}”", heading = true) }
        val rows = if (state.discovering) state.catalogRows else state.searchRows
        if (rows.isEmpty()) item { CinemaText(if (state.loading) "Loading…" else "Search your addons or choose a catalog above.", muted = true) }
        items(rows, key = { it.key }) { row -> CatalogShelf(row, state.addons.firstOrNull { it.key == row.addonKey }?.name.orEmpty(), focus, { focus = it }, onOpen,
            onMore = null, onRetry = { if (state.discovering) model.retryCatalog(row) else model.retrySearch() },
            retryLabel = if (state.discovering) "Retry catalog" else "Refresh search results") }
        if (state.discovering && state.selectedCatalog?.let { selected -> state.addons.firstOrNull { it.key == selected.addonKey }?.catalogs?.any { it.id == selected.catalogId && it.type == selected.type && "skip" in it.extraNames } } == true) item { CinemaAction("Load more", enabled = !state.loading) { model.nextPage() } }
    }
}

@Composable fun QueryField(label: String, value: String, onChange: (String) -> Unit, onSearch: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        CinemaText(label, muted = true)
        BasicTextField(value, onChange, Modifier.semantics { contentDescription = label }.fillMaxWidth().heightIn(min = 56.dp).onFocusChanged { focused = it.isFocused }
            .border(if (focused) 3.dp else 1.dp, if (focused) CinemaMint else Color(0xFF526174), RoundedCornerShape(12.dp)).padding(16.dp),
            singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = 18.sp), cursorBrush = SolidColor(CinemaMint),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSearch() }))
    }
}

@Composable fun CatalogShelf(row: CatalogRow, addonName: String, focus: String, onFocus: (String) -> Unit,
    onOpen: (String, String) -> Unit, onMore: (() -> Unit)?, onRetry: () -> Unit, retryLabel: String = "Retry $addonName") {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CinemaText(row.name, heading = true)
        CinemaText(addonName, muted = true)
        if (row.loading) CinemaText("Loading…", muted = true)
        row.error?.let { CinemaText(it.message, muted = true); CinemaAction(retryLabel, onClick = onRetry) }
        if (!row.loading && row.error == null && row.items.isEmpty()) CinemaText("No results in this catalog.", muted = true)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(row.items, key = { index, media -> "${row.key}:${media.type}:${media.id}:$index" }) { index, media ->
                MediaCard(media.name, media.poster, media.type, restorationFocus("${row.key}:${media.type}:${media.id}:$index", focus, onFocus)) { onOpen(media.type, media.id) }
            }
            if (onMore != null && row.items.isNotEmpty()) item { CinemaAction("Explore catalog", onClick = onMore) }
        }
    }
}

@Composable fun MediaCard(name: String, poster: String?, subtitle: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val width = if (LocalTelevision.current) 170.dp else 145.dp
    Column(modifier.semantics { contentDescription = name }.width(width).onFocusChanged { focused = it.isFocused }
        .border(if (focused) 3.dp else 1.dp, if (focused) CinemaMint else CinemaSurface, RoundedCornerShape(14.dp))
        .clip(RoundedCornerShape(14.dp)).background(CinemaSurface).clickable(onClick = onClick).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (poster != null) AsyncImage(ImageRequest.Builder(LocalContext.current).data(poster).diskCachePolicy(CachePolicy.DISABLED).build(), null, Modifier.fillMaxWidth().height(width * 1.4f).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
        else Box(Modifier.fillMaxWidth().height(width * 1.4f).clip(RoundedCornerShape(8.dp)).background(Color(0xFF243645)).padding(12.dp), contentAlignment = Alignment.Center) {
            CinemaText(subtitle.uppercase(), muted = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        CinemaText(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
        CinemaText(subtitle, muted = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
