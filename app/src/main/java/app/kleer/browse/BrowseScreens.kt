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

@Composable fun HomeScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit, onResume: ((LibraryEntry) -> Unit)? = null,
    resetFocus: Boolean = false, onAddons: () -> Unit) {
    var focus by rememberSaveable { mutableStateOf("") }
    val restoringFocus = if (resetFocus) "" else focus
    LaunchedEffect(resetFocus) {
        // An explicit return to the rail supersedes saved content focus, including rows
        // that are still loading and will enter composition after the rail gains focus.
        if (resetFocus) focus = ""
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.dp), contentPadding = PaddingValues(20.dp)) {
        val featured = state.catalogRows.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()
        val continuing = state.library.filter { it.canResume }
        if (continuing.isNotEmpty()) item {
            CinemaText("Continue watching", heading = true)
            Spacer(Modifier.height(12.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = if (LocalTelevision.current) PaddingValues(8.dp) else PaddingValues(0.dp)) {
                items(continuing, key = { it.type + it.id }) { entry ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        MediaCard(entry.name, entry.poster, "Resume · ${entry.positionMs / 60000} min",
                            restorationFocus("resume:${entry.type}:${entry.id}", restoringFocus) { focus = it },
                            progress = if (entry.durationMs > 0) entry.positionMs.toFloat() / entry.durationMs else null,
                            reserveProgressSpace = LocalTelevision.current) {
                            if (onResume != null) onResume(entry) else onOpen(entry.type, entry.id)
                        }
                        CinemaAction("Details", restorationFocus("details:${entry.type}:${entry.id}", restoringFocus) { focus = it }.actionDescription("View details for ${entry.name}")) { onOpen(entry.type, entry.id) }
                    }
                }
            }
        }
        if (featured != null) item { FeaturedTitle(featured, restorationFocus("featured:${featured.type}:${featured.id}", restoringFocus) { focus = it }) { onOpen(featured.type, featured.id) } }
        else item { CinemaText("Your next good watch", heading = true); CinemaText("A home for the stories you love.", muted = true) }
        if (state.catalogRows.isEmpty()) item {
            CinemaText(if (state.catalogLoading) "Loading catalogs…" else "No catalogs to show yet.", Modifier.browseStatus(), muted = true)
            CinemaText("Install a catalog addon to browse. Stream addons provide sources after you choose a title.", muted = true)
            CinemaAction("Manage addons", primary = true, onClick = onAddons)
        }
        items(state.catalogRows, key = { it.key }) { row ->
            CatalogShelf(row, state.addons.firstOrNull { it.key == row.addonKey }?.displayName.orEmpty(), restoringFocus, { focus = it }, onOpen,
                onMore = { model.openCatalog(row.addonKey, row.type, row.catalogId, emptyMap()) },
                onRetry = { model.retryCatalog(row) })
        }
    }
}

@Composable fun CatalogShelf(row: CatalogRow, addonName: String, focus: String, onFocus: (String) -> Unit,
    onOpen: (String, String) -> Unit, onMore: (() -> Unit)?, onRetry: () -> Unit, retryLabel: String = "Retry $addonName") {
    val catalogName = row.name.trim().ifEmpty { "Catalog" }
    val provider = addonName.trim().ifEmpty { "Addon" }
    val type = when (row.type) {
        "movie" -> "Movies"
        "series" -> "Series"
        else -> row.type.trim().replaceFirstChar { it.uppercase() }.ifEmpty { "Titles" }
    }
    val heading = "$catalogName · $type"
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CinemaText(heading, heading = true)
        CinemaText(provider, muted = true)
        if (row.loading) {
            CinemaText("Loading $heading from $provider…", Modifier.browseStatus(), muted = true)
            if (row.items.isEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                repeat(3) { Box(Modifier.width(if (LocalTelevision.current) 156.dp else 124.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)).background(CinemaSurface)) }
            }
        }
        row.error?.let { CinemaText("$provider: ${it.message}", Modifier.browseStatus(), muted = true); CinemaAction(retryLabel, Modifier.actionDescription("$retryLabel for $heading from $provider"), onClick = onRetry) }
        if (!row.loading && row.error == null && row.items.isEmpty()) CinemaText("No results in this catalog.", muted = true)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = if (LocalTelevision.current) PaddingValues(8.dp) else PaddingValues(0.dp)) {
            items(row.items, key = { it.type + it.id }) { media ->
                MediaCard(media.name, media.poster, media.type.replaceFirstChar { it.uppercase() }, restorationFocus("${row.key}:${media.id}", focus, onFocus)) { onOpen(media.type, media.id) }
            }
            if (onMore != null && row.items.isNotEmpty()) item { CinemaAction("Explore catalog", Modifier.actionDescription("Explore $heading from $provider"), onClick = onMore) }
        }
    }
}

/** Artwork remains in memory only: configured addon addresses can carry credentials. */
@Composable internal fun Artwork(poster: String?, name: String, modifier: Modifier = Modifier) = CinemaArtwork(poster, name, modifier)

@Composable private fun FeaturedTitle(media: MediaItem, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val television = LocalTelevision.current
    val title = media.name.trim().ifEmpty { "Untitled" }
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
            .heightIn(min = if (television) 220.dp else if (wide) 300.dp else 280.dp)
            .padding(if (television) 20.dp else 24.dp),
            verticalArrangement = Arrangement.spacedBy(if (television) 8.dp else 12.dp, Alignment.Bottom)) {
            CinemaText("IN THE SPOTLIGHT", muted = true)
            CinemaText(title, heading = true, maxLines = if (television) 2 else 3)
            CinemaText(media.description?.takeIf { it.isNotBlank() } ?: when (media.type) {
                "series" -> "Find your next episode."
                "movie" -> "Settle in for a good story."
                else -> "Discover something new."
            }, muted = true, maxLines = 2)
            CinemaAction("Explore title", modifier.actionDescription("Explore $title"), primary = true, onClick = onClick)
        }
    }
}

@Composable fun MediaCard(name: String, poster: String?, subtitle: String, modifier: Modifier = Modifier,
    progress: Float? = null, reserveProgressSpace: Boolean = false, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.035f else 1f, tween(140), label = "poster focus")
    val television = LocalTelevision.current
    val width = if (television) 164.dp else 138.dp
    val title = name.trim().ifEmpty { "Untitled" }
    val interaction = remember { MutableInteractionSource() }
    val target = modifier.semantics { contentDescription = SafeDiagnostics.displayText(title) }
        .width(width).onFocusChanged { focused = it.isFocused }
    // Include the scale clearance in the TV focus target so the outer list brings it
    // into view. Row padding alone does not enlarge this child's requested rectangle.
    val focusBounds = if (television) target.clickable(interactionSource = interaction, indication = null, onClick = onClick)
        .padding(vertical = 8.dp) else target
    Column(focusBounds
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .border(if (focused) 2.dp else 0.dp, if (focused) CinemaMint else Color.Transparent, RoundedCornerShape(14.dp))
        .clip(RoundedCornerShape(14.dp))
        .then(if (television) Modifier.indication(interaction, LocalIndication.current) else Modifier.clickable(onClick = onClick))
        .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Artwork(poster, title, Modifier.fillMaxWidth().aspectRatio(2f / 3f))
        if (progress != null) LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(3.dp), color = CinemaMint, trackColor = CinemaSurface)
        else if (reserveProgressSpace) Spacer(Modifier.height(3.dp))
        // Equal focus bounds keep Down from preferring a taller neighbor in the same shelf.
        CinemaText(title, maxLines = 2, minLines = if (television) 2 else 1)
        CinemaText(subtitle, muted = true, maxLines = 1)
    }
}
