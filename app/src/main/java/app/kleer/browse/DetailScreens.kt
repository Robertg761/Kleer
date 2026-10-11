package app.kleer.browse

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.focusable
import androidx.compose.foundation.border
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.*
import app.kleer.core.*
import app.kleer.playback.PlaybackSourceKind
import app.kleer.playback.classifyStream
import app.kleer.ui.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable fun DetailScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit,
    onClearProgress: ((LibraryEntry) -> Unit)? = null, onQuickPlay: ((String, String, Boolean) -> Unit)? = null, onStreams: (String, String) -> Unit) {
    val media = state.details
    val television = LocalTelevision.current
    val entry = media?.let { item -> state.library.firstOrNull { it.id == item.id && it.type == item.type } }
    val primaryFocus = when {
        !television || media == null -> "back"
        entry?.canResume == true -> "resume"
        media.videos.isEmpty() -> "choose-source"
        else -> "episodes"
    }
    var focus by rememberSaveable(state.metaId) { mutableStateOf(primaryFocus) }
    var initializedFocus by rememberSaveable(state.metaId) { mutableStateOf(false) }
    var season by rememberSaveable(media?.id) { mutableStateOf<Int?>(null) }
    var expanded by rememberSaveable(media?.id) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focusToRestore = focus
    LaunchedEffect(media?.id, entry?.canResume, season) {
        if (media != null) {
            val visibleVideos = media.videos.filter { season == null || it.season == season }
            val seasons = media.videos.mapNotNull { it.season }.distinct().sorted()
            val valid = buildSet {
                add("back")
                if (entry?.canResume == true) addAll(listOf("resume", "start-over", "choose-source"))
                else if (media.videos.isEmpty()) add("choose-source")
                else if (television) add("episodes")
                if (television) {
                    addAll(listOf("library", "watched"))
                    if (entry?.canResume == true) add("clear-progress")
                }
                if (television && seasons.isNotEmpty()) {
                    add("season:all")
                    addAll(seasons.map { "season:$it" })
                }
                addAll(visibleVideos.map { "episode:${it.id}" })
            }
            val target = if (!initializedFocus) primaryFocus else focusToRestore.takeIf { it in valid } ?: primaryFocus
            val videoIndex = visibleVideos.indexOfFirst { "episode:${it.id}" == target }
            val seasonsRow = media.videos.any { it.season != null }
            val itemIndex = when {
                television && target.startsWith("season:") -> 3
                target == "back" || (television && videoIndex < 0) -> 0
                videoIndex >= 0 -> 3 + (if (seasonsRow) 1 else 0) + videoIndex
                else -> 1
            }
            // A lazy item must be composed before its focus requester can restore the launch action.
            listState.scrollToItem(itemIndex)
            focus = target
            initializedFocus = true
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState,
        contentPadding = PaddingValues(if (television) 20.dp else 24.dp),
        verticalArrangement = Arrangement.spacedBy(if (television) 12.dp else 16.dp)) {
        item { CinemaAction("Back", restorationFocus("back", focus) { focus = it }, onClick = onBack) }
        if (media == null) item {
            CinemaText(if (state.detailsLoading) "Loading details…" else "Metadata is unavailable.", Modifier.browseStatus(), heading = true)
            state.message?.let { CinemaText(it, Modifier.browseStatus(), muted = true) }
            state.errors.filter { it.operation == CoreOperation.DETAILS }.forEach { CinemaText(it.message, Modifier.browseStatus()) }
            CinemaAction("Retry details") { model.retryDetails() }
        } else {
            item {
                val actions: @Composable () -> Unit = {
                    DetailActions(media, entry, model, focus, { focus = it }, onClearProgress, onQuickPlay, onStreams,
                        onChooseEpisodes = if (television) ({
                            val videos = media.videos.filter { season == null || it.season == season }
                            videos.firstOrNull()?.let { first ->
                                scope.launch {
                                    listState.scrollToItem(3 + if (media.videos.any { it.season != null }) 1 else 0)
                                    focus = "episode:${first.id}"
                                }
                            }
                        }) else null)
                }
                Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    if (television) {
                        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CinemaSurface)) {
                            media.background?.let {
                                Artwork(it, media.name, Modifier.matchParentSize())
                                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(
                                    CinemaBackground.copy(alpha = .80f), CinemaBackground.copy(alpha = .94f)))))
                            }
                            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                Artwork(media.poster, media.name, Modifier.width(140.dp).aspectRatio(2f / 3f))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                    DetailMetadata(media, entry, compact = true)
                                    actions()
                                }
                            }
                        }
                    } else {
                        media.background?.let { Artwork(it, media.name, Modifier.fillMaxWidth().height(160.dp)) }
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            Artwork(media.poster, media.name, Modifier.width(104.dp).aspectRatio(2f / 3f))
                            Column(Modifier.weight(1f)) { DetailMetadata(media, entry, compact = false) }
                        }
                        actions()
                    }
                    media.description?.takeIf { it.isNotBlank() }?.let {
                        var overflows by remember(it) { mutableStateOf(false) }
                        val size = if (LocalTelevision.current) 18.sp else 16.sp
                        androidx.compose.material3.Text(SafeDiagnostics.displayText(it), color = CinemaMuted,
                            fontSize = size, lineHeight = size * 1.35f,
                            maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
                            onTextLayout = { layout -> if (!expanded) overflows = layout.hasVisualOverflow })
                        if (expanded || overflows) CinemaAction(if (expanded) "Show less" else "Read more",
                            Modifier.actionDescription(if (expanded) "Show less synopsis for ${media.name}" else "Read full synopsis for ${media.name}")) { expanded = !expanded }
                    }
                }
            }
            if (media.videos.isNotEmpty()) {
                item { CinemaText("Episodes", heading = true) }
                val seasons = media.videos.mapNotNull { it.season }.distinct().sorted()
                if (seasons.isNotEmpty()) item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(if (television) 8.dp else 0.dp)) {
                        item {
                            CinemaAction("All seasons", if (television) restorationFocus("season:all", focus) { focus = it } else Modifier,
                                selected = season == null) { season = null }
                        }
                        items(seasons) { number ->
                            CinemaAction("Season $number", if (television) restorationFocus("season:$number", focus) { focus = it } else Modifier,
                                selected = season == number) { season = number }
                        }
                    }
                }
                items(media.videos.filter { season == null || it.season == season }, key = { it.id }) { video ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CinemaAction(episodeLabel(video), restorationFocus("episode:${video.id}", focus) { focus = it }.actionDescription("Choose source for ${media.name}, ${episodeLabel(video)}").fillMaxWidth()) { onStreams(media.type, video.id) }
                        state.library.firstOrNull { it.id == media.id && it.type == media.type && it.videoId == video.id && it.canResume }?.let {
                            CinemaText("In progress · ${it.positionMs / 60000} min", muted = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun DetailMetadata(media: MediaItem, entry: LibraryEntry?, compact: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp)) {
        CinemaText(media.type.uppercase(), muted = true)
        CinemaText(media.name, heading = true, maxLines = if (compact) 2 else Int.MAX_VALUE)
        if (media.summary.isNotEmpty()) CinemaText(media.summary, muted = true, maxLines = if (compact) 1 else Int.MAX_VALUE)
        if (compact) {
            val status = listOfNotNull(
                "Previously watched".takeIf { entry?.watched == true },
                "${media.videos.size} episodes".takeIf { media.videos.isNotEmpty() }
            ).joinToString(" · ")
            if (status.isNotEmpty()) CinemaText(status, muted = true, maxLines = 1)
        } else {
            if (entry?.watched == true) CinemaText("Previously watched", muted = true)
            if (media.videos.isNotEmpty()) CinemaText("${media.videos.size} episodes", muted = true)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun DetailActions(media: MediaItem, entry: LibraryEntry?, model: BrowseViewModel,
    focus: String, onFocused: (String) -> Unit, onClearProgress: ((LibraryEntry) -> Unit)?,
    onQuickPlay: ((String, String, Boolean) -> Unit)?, onStreams: (String, String) -> Unit,
    onChooseEpisodes: (() -> Unit)?) {
    val television = LocalTelevision.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (entry?.canResume == true) {
            CinemaAction("Resume · ${entry.positionMs / 60000} min", restorationFocus("resume", focus, onFocused)
                .actionDescription("Resume ${media.name}"), primary = true) {
                if (onQuickPlay != null) onQuickPlay(media.type, entry.videoId ?: media.id, false)
                else onStreams(media.type, entry.videoId ?: media.id)
            }
            CinemaAction("Start over", restorationFocus("start-over", focus, onFocused)
                .actionDescription("Start ${media.name} over")) {
                if (onQuickPlay != null) onQuickPlay(media.type, entry.videoId ?: media.id, true)
                else { onStreams(media.type, entry.videoId ?: media.id); model.resumeAt(0) }
            }
            CinemaAction("Choose source", restorationFocus("choose-source", focus, onFocused)
                .actionDescription("Choose source for ${media.name}")) { onStreams(media.type, entry.videoId ?: media.id) }
            CinemaAction("Remove from Continue Watching",
                (if (television) restorationFocus("clear-progress", focus, onFocused) else Modifier)
                    .actionDescription("Remove ${media.name} from Continue Watching")) {
                (onClearProgress ?: model::clearProgress)(entry)
            }
        } else if (media.videos.isEmpty()) {
            CinemaAction("Choose a source", restorationFocus("choose-source", focus, onFocused)
                .actionDescription("Choose source for ${media.name}"), primary = true) { onStreams(media.type, media.id) }
        } else if (onChooseEpisodes != null) {
            CinemaAction("Choose an episode", restorationFocus("episodes", focus, onFocused)
                .actionDescription("Choose an episode of ${media.name}"), primary = true, onClick = onChooseEpisodes)
        }
        CinemaAction(if (entry?.inLibrary == true) "Remove from library" else "Save to library",
            (if (television) restorationFocus("library", focus, onFocused) else Modifier)
                .actionDescription(if (entry?.inLibrary == true) "Remove ${media.name} from library" else "Save ${media.name} to library")) {
            model.setLibrary(media.type, media.id, entry?.inLibrary != true)
        }
        CinemaAction(if (entry?.watched == true) "Mark unwatched" else "Mark watched",
            (if (television) restorationFocus("watched", focus, onFocused) else Modifier)
                .actionDescription(if (entry?.watched == true) "Mark ${media.name} unwatched" else "Mark ${media.name} watched")) {
            model.setWatched(media.type, media.id, entry?.watched != true)
        }
    }
}

@Composable fun StreamPickerScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit,
    onSelect: (SelectedStream) -> Unit) = StreamPickerScreen(state, model, onBack, onSelect, {})

@Composable fun StreamPickerScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit,
    onSelect: (SelectedStream) -> Unit, onSetupProvider: () -> Unit) {
    var focus by rememberSaveable(state.videoId) { mutableStateOf("back") }
    var expandedGroups by rememberSaveable(state.videoId) { mutableStateOf(listOf<String>()) }
    val playableCount = state.streams.sumOf { group -> group.streams.count { describeStream(it).playable } }
    val title = state.details?.name.orEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { CinemaAction("Back to details", restorationFocus("back", focus) { focus = it }, onClick = onBack) }
        item {
            CinemaText("Choose your source", heading = true)
            CinemaText(title, muted = true)
            state.details?.videos?.firstOrNull { it.id == state.videoId }?.let { CinemaText(episodeLabel(it), muted = true) }
            state.message?.let { CinemaText(it, Modifier.browseStatus(), muted = true) }
            if (state.details == null && !state.detailsLoading) state.errors.filter { it.operation == CoreOperation.DETAILS }
                .forEach { CinemaText(it.message, Modifier.browseStatus(), muted = true) }
            CinemaText(if (state.streamsLoading) "Finding sources…" else if (playableCount == 0)
                "No playable sources returned. Set up a compatible stream provider or refresh sources."
                else "$playableCount playable sources available.", Modifier.browseStatus(), muted = true)
            CinemaAction("Refresh sources", Modifier.actionDescription("Refresh sources for $title"), enabled = !state.streamsLoading) { model.reloadStreams() }
            CinemaAction("Set up a stream provider", onClick = onSetupProvider)
        }
        prioritizeStreamGroups(state.streams).forEach { group ->
            val addon = state.addons.firstOrNull { it.key == group.addonKey }?.displayName ?: "Metadata provider"
            val hasPlayable = group.streams.any { describeStream(it).playable }
            val expanded = hasPlayable || group.key in expandedGroups
            item(key = "provider:${group.key}") {
                CinemaText(addon, heading = true)
                if (group.loading) CinemaText("Finding sources from $addon…", Modifier.browseStatus(), muted = true)
                group.error?.let { CinemaText("$addon: ${it.message}", Modifier.browseStatus(), muted = true) }
                if (!hasPlayable) CinemaAction(if (expanded) "Hide unavailable sources" else "Show unavailable sources",
                    Modifier.actionDescription(if (expanded) "Hide unavailable sources from $addon" else "Show unavailable sources from $addon")) {
                    expandedGroups = if (expanded) expandedGroups - group.key else expandedGroups + group.key
                }
                if (expanded && !group.loading && group.error == null && group.streams.isEmpty()) CinemaText("No sources for this episode.", muted = true)
            }
            if (expanded) itemsIndexed(group.streams, key = { index, _ -> "${group.key}:$index" }) { index, stream ->
                val display = describeStream(stream)
                var focused by remember { mutableStateOf(false) }
                val noticeFocus = if (display.playable) Modifier else restorationFocus("${group.key}:$index", focus) { focus = it }.onFocusChanged { focused = it.isFocused }.focusable()
                Column(noticeFocus.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CinemaSurface).border(if (focused) 3.dp else 0.dp, if (focused) CinemaMint else Color.Transparent, RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CinemaText(display.title)
                    if (display.description.isNotBlank()) CinemaText(display.description, muted = true)
                    CinemaText(display.kind, muted = true)
                    if (display.playable) CinemaAction("Select ${display.title}", restorationFocus("${group.key}:$index", focus) { focus = it }
                        .actionDescription("Select ${display.title} from $addon for $title")) {
                        model.selectStream(stream)?.let(onSelect)
                    }
                }
            }
        }
    }
}

internal fun Modifier.actionDescription(label: String) = semantics { contentDescription = SafeDiagnostics.displayText(label) }
internal fun Modifier.browseStatus() = semantics { liveRegion = LiveRegionMode.Polite }
fun prioritizeStreamGroups(groups: List<StreamGroup>): List<StreamGroup> =
    groups.filter { group -> group.streams.any { describeStream(it).playable } } +
        groups.filterNot { group -> group.streams.any { describeStream(it).playable } }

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
