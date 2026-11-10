package app.kleer.browse

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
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
import app.kleer.playback.DeviceVideoSupport
import app.kleer.playback.PlaybackSourceKind
import app.kleer.playback.classifyStream
import app.kleer.playback.compatibilityNote
import app.kleer.playback.streamTraits
import app.kleer.ui.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalLayoutApi::class)
@Composable fun DetailScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit,
    onClearProgress: ((LibraryEntry) -> Unit)? = null, onQuickPlay: ((String, String, Boolean) -> Unit)? = null, onStreams: (String, String) -> Unit) {
    val media = state.details
    var focus by rememberSaveable { mutableStateOf("back") }
    var season by rememberSaveable(media?.id) { mutableStateOf<Int?>(null) }
    var expanded by rememberSaveable(media?.id) { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { CinemaAction("Back", restorationFocus("back", focus) { focus = it }, onClick = onBack) }
        if (media == null) item {
            CinemaText(if (state.loading) "Loading details…" else "Metadata is unavailable.", heading = true)
            state.message?.let { CinemaText(it, muted = true) }
            state.errors.filter { it.operation == CoreOperation.DETAILS }.forEach { CinemaText(it.message) }
            CinemaAction("Retry details") { model.retryDetails() }
        } else {
            item {
                val entry = state.library.firstOrNull { it.id == media.id && it.type == media.type }
                Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    media.background?.let { Artwork(it, media.name, Modifier.fillMaxWidth().height(if (LocalTelevision.current) 240.dp else 160.dp)) }
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Artwork(media.poster, media.name, Modifier.width(if (LocalTelevision.current) 180.dp else 104.dp).aspectRatio(2f / 3f))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            CinemaText(media.type.uppercase(), muted = true)
                            CinemaText(media.name, heading = true)
                            if (media.summary.isNotEmpty()) CinemaText(media.summary, muted = true)
                            if (entry?.watched == true) CinemaText("Previously watched", muted = true)
                            if (media.videos.isNotEmpty()) CinemaText("${media.videos.size} episodes", muted = true)
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (entry?.canResume == true) {
                            CinemaAction("Resume · ${entry.positionMs / 60000} min", primary = true) {
                                if (onQuickPlay != null) onQuickPlay(media.type, entry.videoId ?: media.id, false)
                                else onStreams(media.type, entry.videoId ?: media.id)
                            }
                            CinemaAction("Start over") {
                                if (onQuickPlay != null) onQuickPlay(media.type, entry.videoId ?: media.id, true)
                                else { onStreams(media.type, entry.videoId ?: media.id); model.resumeAt(0) }
                            }
                            CinemaAction("Choose source") { onStreams(media.type, entry.videoId ?: media.id) }
                            CinemaAction("Remove from Continue Watching") { (onClearProgress ?: model::clearProgress)(entry) }
                        } else if (media.videos.isEmpty()) {
                            CinemaAction("Choose a source", primary = true) { onStreams(media.type, media.id) }
                        }
                        CinemaAction(if (entry?.inLibrary == true) "Remove from library" else "Save to library") { model.setLibrary(media.type, media.id, entry?.inLibrary != true) }
                        CinemaAction(if (entry?.watched == true) "Mark unwatched" else "Mark watched") { model.setWatched(media.type, media.id, entry?.watched != true) }
                    }
                    media.description?.takeIf { it.isNotBlank() }?.let {
                        CinemaText(it, muted = true, maxLines = if (expanded) Int.MAX_VALUE else 4)
                        if (it.length > 180) CinemaAction(if (expanded) "Show less" else "Read more") { expanded = !expanded }
                    }
                }
            }
            if (media.videos.isNotEmpty()) {
                item { CinemaText("Episodes", heading = true) }
                val seasons = media.videos.mapNotNull { it.season }.distinct().sorted()
                if (seasons.isNotEmpty()) item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { CinemaAction("All seasons", selected = season == null) { season = null } }
                        items(seasons) { number -> CinemaAction("Season $number", selected = season == number) { season = number } }
                    }
                }
                items(media.videos.filter { season == null || it.season == season }, key = { it.id }) { video ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CinemaAction(episodeLabel(video), restorationFocus(video.id, focus) { focus = it }.fillMaxWidth()) { onStreams(media.type, video.id) }
                        state.library.firstOrNull { it.id == media.id && it.type == media.type && it.videoId == video.id && it.canResume }?.let {
                            CinemaText("In progress · ${it.positionMs / 60000} min", muted = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable fun StreamPickerScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit, onSelect: (SelectedStream) -> Unit) {
    var focus by rememberSaveable(state.videoId) { mutableStateOf("back") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { CinemaAction("Back to details", restorationFocus("back", focus) { focus = it }, onClick = onBack) }
        item {
            CinemaText("Choose your source", heading = true)
            CinemaText(state.details?.name.orEmpty(), muted = true)
            state.details?.videos?.firstOrNull { it.id == state.videoId }?.let { CinemaText(episodeLabel(it), muted = true) }
            state.message?.let { CinemaText(it, muted = true) }
        }
        if (state.streams.isEmpty()) item { CinemaText(if (state.loading) "Finding sources…" else "No sources returned. Install a compatible stream addon or try again.", muted = true); CinemaAction("Retry sources") { model.retryStreams() } }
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
                Column(noticeFocus.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CinemaSurface).border(if (focused) 3.dp else 0.dp, if (focused) CinemaMint else Color.Transparent, RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CinemaText(display.title)
                    if (display.description.isNotBlank()) CinemaText(display.description, muted = true)
                    CinemaText(display.kind, muted = true)
                    if (display.playable) remember(stream) { DeviceVideoSupport.cached()?.let { compatibilityNote(streamTraits(stream), it) } }
                        ?.let { CinemaText(it, muted = true) }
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
