package app.kleer.browse

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.focusable
import androidx.compose.foundation.border
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kleer.core.*
import app.kleer.playback.PlaybackSourceKind
import app.kleer.playback.classifyStream
import app.kleer.playback.formatPlaybackTime
import app.kleer.ui.*
import kotlinx.serialization.json.*

@Composable fun DetailScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit, onStreams: (String, String) -> Unit) {
    val media = state.details
    var focus by rememberSaveable { mutableStateOf("back") }
    var season by rememberSaveable(media?.id) { mutableStateOf<Int?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { CinemaAction("Back", restorationFocus("back", focus) { focus = it }, onClick = onBack) }
        if (media == null) item {
            CinemaText(if (state.loading) "Loading details…" else "Metadata is unavailable.", heading = true)
            state.errors.filter { it.operation == CoreOperation.DETAILS }.forEach { CinemaText(it.message) }
            if (!state.loading) CinemaAction("Retry details") { model.retryDetails() }
        } else {
            item {
                val entry = state.library.firstOrNull { it.id == media.id && it.type == media.type }
                val posterCard: @Composable () -> Unit = {
                    MediaCard(media.name, media.poster, media.type) { onStreams(media.type, media.videos.firstOrNull()?.id ?: media.id) }
                }
                val metadataColumn: @Composable (Modifier) -> Unit = { columnModifier ->
                    Column(columnModifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CinemaText(media.type.uppercase(), muted = true)
                        CinemaText(media.name, heading = true)
                        media.description?.let { CinemaText(it, muted = true) }
                        CinemaAction(if (entry?.inLibrary == true) "Remove from library" else "Save to library") { model.setLibrary(media.type, media.id, entry?.inLibrary != true) }
                        CinemaAction(if (entry?.watched == true) "Mark unwatched" else "Mark watched") { model.setWatched(media.type, media.id, entry?.watched != true) }
                        if (entry != null && entry.positionMs > 0 && !entry.watched) {
                            CinemaAction("Resume · ${formatPlaybackTime(entry.positionMs)}") { onStreams(media.type, entry.videoId ?: media.id) }
                        }
                        if (media.videos.isEmpty()) CinemaAction("Choose a source") { onStreams(media.type, media.id) }
                    }
                }
                if (LocalTelevision.current) {
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        posterCard()
                        metadataColumn(Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (media.poster != null) posterCard()
                        metadataColumn(Modifier.fillMaxWidth())
                    }
                }
            }
            if (media.videos.isNotEmpty()) {
                item { CinemaText("Episodes", heading = true) }
                val seasons = media.videos.mapNotNull { it.season }.distinct().sorted()
                if (seasons.isNotEmpty()) item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { CinemaAction(if (season == null) "✓ All seasons" else "All seasons") { season = null } }
                        items(seasons) { number -> CinemaAction("${if (season == number) "✓ " else ""}Season $number") { season = number } }
                    }
                }
                val filteredVideos = media.videos.filter { season == null || it.season == season }
                itemsIndexed(filteredVideos, key = { index, video -> "${video.id}:$index" }) { index, video ->
                    CinemaAction("${video.episode?.let { "Episode $it · " }.orEmpty()}${video.title}", restorationFocus("${video.id}:$index", focus) { focus = it }.fillMaxWidth()) { onStreams(media.type, video.id) }
                }
            }
        }
    }
}

@Composable fun StreamPickerScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit, onSelect: (SelectedStream) -> Unit) {
    var focus by rememberSaveable(state.videoId) { mutableStateOf("back") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { CinemaAction("Back to details", restorationFocus("back", focus) { focus = it }, onClick = onBack) }
        item { CinemaText("Choose your source", heading = true); CinemaText(state.details?.name.orEmpty(), muted = true) }
        if (state.streams.isEmpty()) item {
            CinemaText(if (state.loading) "Finding sources…" else "No sources returned. Install a compatible stream addon or try again.", muted = true)
            if (!state.loading) CinemaAction("Retry sources") { model.retryStreams() }
        }
        state.streams.forEach { group ->
            val addon = state.addons.firstOrNull { it.key == group.addonKey }?.name ?: "Metadata provider"
            item(key = "provider:${group.key}") {
                CinemaText(addon, heading = true)
                if (group.loading) CinemaText("Finding sources…", muted = true)
                group.error?.let { CinemaText(it.message, muted = true); CinemaAction("Refresh sources") { model.retryStreams() } }
                if (!group.loading && group.error == null && group.streams.isEmpty()) CinemaText("No sources for this episode.", muted = true)
            }
            itemsIndexed(group.streams, key = { index, _ -> "${group.key}:$index" }) { index, stream ->
                val display = describeStream(stream)
                var focused by remember { mutableStateOf(false) }
                val noticeFocus = if (display.playable) Modifier else restorationFocus("${group.key}:$index", focus) { focus = it }.onFocusChanged { focused = it.isFocused }.focusable()
                Column(noticeFocus.border(if (focused) 3.dp else 0.dp, if (focused) CinemaMint else Color.Transparent, RoundedCornerShape(10.dp)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CinemaText(display.title)
                    if (display.description.isNotBlank()) CinemaText(display.description, muted = true)
                    CinemaText(display.kind, muted = true)
                    if (display.playable) CinemaAction("Select ${display.title}", restorationFocus("${group.key}:$index", focus) { focus = it }) {
                        model.selectStream(stream)?.let(onSelect)
                    }
                }
            }
        }
    }
}

data class StreamDisplay(val title: String, val description: String, val kind: String, val playable: Boolean)
fun describeStream(stream: StreamDescriptor): StreamDisplay {
    fun field(key: String) = (stream.payload[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val name = field("name").ifBlank { "Source" }
    val description = field("description").ifBlank { field("title") }
    val status = Regex("(?:^|.*[\\s:_-])status(?: video)?$", RegexOption.IGNORE_CASE).matches(name.trim())
    val source = classifyStream(stream)
    val kind = if (status) "Addon status video · not the requested title" else when (source) {
        PlaybackSourceKind.TORRENT -> "Torrent"
        PlaybackSourceKind.DIRECT -> "Direct video"
        PlaybackSourceKind.USENET -> "Usenet · playback unavailable in this build"
        PlaybackSourceKind.EXTERNAL -> "Unsupported source type"
        PlaybackSourceKind.NOTICE -> "Addon notice"
    }
    return StreamDisplay(name, description, kind,
        !status && source in setOf(PlaybackSourceKind.DIRECT, PlaybackSourceKind.TORRENT))
}
