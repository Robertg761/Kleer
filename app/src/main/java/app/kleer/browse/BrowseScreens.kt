package app.kleer.browse

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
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

@Composable fun HomeScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit, onResume: ((LibraryEntry) -> Unit)? = null,
    onAddons: () -> Unit) {
    var focus by rememberSaveable { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.dp), contentPadding = PaddingValues(20.dp)) {
        val featured = state.catalogRows.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()
        val continuing = state.library.filter { it.canResume }
        if (continuing.isNotEmpty()) item {
            CinemaText("Continue watching", heading = true)
            Spacer(Modifier.height(12.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(continuing, key = { it.type + it.id }) { entry ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        MediaCard(entry.name, entry.poster, "Resume · ${entry.positionMs / 60000} min",
                            restorationFocus("resume:${entry.id}", focus) { focus = it },
                            progress = if (entry.durationMs > 0) entry.positionMs.toFloat() / entry.durationMs else null) {
                            if (onResume != null) onResume(entry) else onOpen(entry.type, entry.id)
                        }
                        CinemaAction("Details") { onOpen(entry.type, entry.id) }
                    }
                }
            }
        }
        if (featured != null) item { FeaturedTitle(featured) { onOpen(featured.type, featured.id) } }
        else item { CinemaText("Your next good watch", heading = true); CinemaText("A home for the stories you love.", muted = true) }
        if (state.catalogRows.isEmpty()) item {
            CinemaText(if (state.loading) "Loading catalogs…" else "No catalogs to show yet.", muted = true)
            CinemaText("Install a catalog addon to browse. Stream addons provide sources after you choose a title.", muted = true)
            CinemaAction("Manage addons", primary = true, onClick = onAddons)
        }
        items(state.catalogRows, key = { it.key }) { row ->
            CatalogShelf(row, state.addons.firstOrNull { it.key == row.addonKey }?.name.orEmpty(), focus, { focus = it }, onOpen,
                onMore = { model.openCatalog(row.addonKey, row.type, row.catalogId, emptyMap()) },
                onRetry = { model.retryCatalog(row) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable fun SearchScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit) {
    var query by rememberSaveable { mutableStateOf(state.query) }
    val keyboard = LocalSoftwareKeyboardController.current
    fun search() { model.search(query); keyboard?.hide() }
    var focus by rememberSaveable { mutableStateOf("") }
    var showCatalogs by rememberSaveable { mutableStateOf(false) }
    var resultType by rememberSaveable { mutableStateOf("All") }
    LaunchedEffect(state.query) { query = state.query }
    var selectedAddon by rememberSaveable { mutableStateOf("") }
    var selectedCatalog by rememberSaveable { mutableStateOf("") }
    var selectedType by rememberSaveable { mutableStateOf("") }
    var extraValues by rememberSaveable { mutableStateOf(hashMapOf<String, String>()) }
    val catalog = state.addons.firstOrNull { it.key == selectedAddon }?.catalogs?.firstOrNull { it.id == selectedCatalog && it.type == selectedType }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(20.dp)) {
        item { CinemaText("Find something worth watching", heading = true) }
        item {
            QueryField("Search movies and series", query, { query = it }, ::search)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CinemaAction("Search", enabled = query.isNotBlank(), primary = true, onClick = ::search)
                if (query.isNotEmpty()) CinemaAction("Clear") { query = ""; model.search(""); keyboard?.hide() }
            }
        }
        if (state.recentSearches.isNotEmpty() && state.query.isBlank() && !state.discovering) item {
            CinemaText("Recent searches", heading = true)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.recentSearches, key = { it }) { recent -> CinemaAction(recent) { query = recent; search() } }
            }
            CinemaAction("Clear recent searches") { model.clearRecentSearches() }
        }
        item { CinemaAction(if (showCatalogs) "Hide catalog filters" else "Browse catalog filters") { showCatalogs = !showCatalogs } }
        if (showCatalogs) item {
            CinemaText("Discover catalogs", heading = true)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.addons.filter { it.enabled }.forEach { addon ->
                    items(addon.catalogs, key = { addon.key + it.type + it.id }) { item ->
                        CinemaAction("${addon.name} · ${item.name} · ${item.type}", selected = selectedAddon == addon.key && selectedCatalog == item.id && selectedType == item.type) {
                            selectedAddon = addon.key; selectedCatalog = item.id; selectedType = item.type; extraValues = hashMapOf()
                            if (item.requiredExtras.isEmpty()) model.openCatalog(addon.key, item.type, item.id, emptyMap())
                        }
                    }
                }
            }
        }
        if (showCatalogs && catalog != null) item {
            CinemaText("${catalog.name} · ${catalog.type}")
            catalog.extraNames.filter { it != "skip" }.forEach { name ->
                QueryField(name.replaceFirstChar { it.uppercase() } + if (name in catalog.requiredExtras) " · required" else " · optional",
                    extraValues[name].orEmpty(), { value -> extraValues = HashMap(extraValues).apply { put(name, value) } }, {})
            }
            CinemaAction("Open catalog", primary = true) {
                model.openCatalog(selectedAddon, selectedType, selectedCatalog, extraValues.filterValues { it.isNotBlank() })
            }
        }
        state.message?.let { message -> item { CinemaText(message, muted = true) } }
        if (state.query.isNotEmpty() && !state.discovering) item { CinemaText("Results for “${state.query}”", heading = true) }
        if (state.query.isNotEmpty() && !state.discovering) item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf("All", "Movies", "Series")) { type -> CinemaAction(type, selected = resultType == type) { resultType = type } }
            }
        }
        val rows = (if (state.discovering) state.catalogRows else state.searchRows).filter {
            state.discovering || resultType == "All" || it.type == if (resultType == "Movies") "movie" else "series"
        }
        if (rows.isEmpty()) item { CinemaText(if (state.loading) "Loading…" else "Search a title or browse catalog filters.", muted = true) }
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
        if (row.loading) {
            CinemaText("Loading…", muted = true)
            if (row.items.isEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                repeat(3) { Box(Modifier.width(if (LocalTelevision.current) 156.dp else 124.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)).background(CinemaSurface)) }
            }
        }
        row.error?.let { CinemaText(it.message, muted = true); CinemaAction(retryLabel, onClick = onRetry) }
        if (!row.loading && row.error == null && row.items.isEmpty()) CinemaText("No results in this catalog.", muted = true)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(row.items, key = { it.type + it.id }) { media ->
                MediaCard(media.name, media.poster, media.type.replaceFirstChar { it.uppercase() }, restorationFocus("${row.key}:${media.id}", focus, onFocus)) { onOpen(media.type, media.id) }
            }
            if (onMore != null && row.items.isNotEmpty()) item { CinemaAction("Explore catalog", onClick = onMore) }
        }
    }
}

/** Artwork remains in memory only: configured addon addresses can carry credentials. */
@Composable internal fun Artwork(poster: String?, name: String, modifier: Modifier = Modifier) {
    var placeholder by remember(poster) { mutableStateOf(true) }
    Box(modifier.clip(RoundedCornerShape(12.dp)).background(CinemaSurface), contentAlignment = Alignment.Center) {
        if (placeholder) CinemaText(name.take(1).uppercase(), Modifier.padding(16.dp), heading = true, muted = true)
        if (poster != null) AsyncImage(ImageRequest.Builder(LocalContext.current).data(poster)
            .diskCachePolicy(CachePolicy.DISABLED).crossfade(180).build(), null,
            Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            onSuccess = { placeholder = false }, onError = { placeholder = true })
    }
}

@Composable private fun FeaturedTitle(media: MediaItem, onClick: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(CinemaSurface)) {
        val wide = maxWidth > 560.dp
        val art = media.background ?: media.poster
        if (art != null) AsyncImage(ImageRequest.Builder(LocalContext.current).data(art)
            .diskCachePolicy(CachePolicy.DISABLED).crossfade(180).build(), null,
            Modifier.matchParentSize(), contentScale = ContentScale.Crop, alignment = Alignment.CenterEnd)
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(
            CinemaBackground.copy(alpha = .95f), CinemaBackground.copy(alpha = .7f), CinemaBackground.copy(alpha = .18f)))))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, CinemaBackground.copy(alpha = .8f)))))
        Column(Modifier.widthIn(max = if (wide) 480.dp else 400.dp).fillMaxWidth(if (wide) .7f else .9f)
            .heightIn(min = if (wide) 300.dp else 280.dp).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)) {
            CinemaText("IN THE SPOTLIGHT", muted = true)
            CinemaText(media.name, heading = true, maxLines = 3)
            CinemaText(media.description?.takeIf { it.isNotBlank() } ?: when (media.type) {
                "series" -> "Find your next episode."
                "movie" -> "Settle in for a good story."
                else -> "Discover something new."
            }, muted = true, maxLines = 2)
            CinemaAction("Explore title", primary = true, onClick = onClick)
        }
    }
}

@Composable fun MediaCard(name: String, poster: String?, subtitle: String, modifier: Modifier = Modifier,
    progress: Float? = null, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.035f else 1f, tween(140), label = "poster focus")
    val width = if (LocalTelevision.current) 164.dp else 138.dp
    Column(modifier.semantics { contentDescription = name }.width(width).onFocusChanged { focused = it.isFocused }
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .border(if (focused) 2.dp else 0.dp, if (focused) CinemaMint else Color.Transparent, RoundedCornerShape(14.dp))
        .clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Artwork(poster, name, Modifier.fillMaxWidth().aspectRatio(2f / 3f))
        if (progress != null) LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(3.dp), color = CinemaMint, trackColor = CinemaSurface)
        CinemaText(name, maxLines = 2)
        CinemaText(subtitle, muted = true, maxLines = 1)
    }
}
