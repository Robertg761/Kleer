package app.kleer.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.kleer.ui.*
import app.kleer.core.LibraryEntry

@OptIn(ExperimentalLayoutApi::class)
@Composable fun LibraryScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit,
    onResume: ((LibraryEntry) -> Unit)? = null, onClearProgress: ((LibraryEntry) -> Unit)? = null,
    onBrowseHome: (() -> Unit)? = null) {
    var focus by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("All") }
    val saved = state.library.filter { it.inLibrary }
    val visible = saved.filter { when (filter) {
        "Movies" -> it.type == "movie"
        "Series" -> it.type == "series"
        "In progress" -> it.canResume
        else -> true
    } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { CinemaText("Your library", heading = true); CinemaText("${saved.size} saved · Ready when you are", muted = true) }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = if (LocalTelevision.current) PaddingValues(8.dp) else PaddingValues(0.dp)) {
                items(listOf("All", "Movies", "Series", "In progress")) { label ->
                    CinemaAction(label, selected = filter == label) { filter = label }
                }
            }
        }
        if (visible.isEmpty()) item {
            CinemaText(if (saved.isEmpty()) "Your next favorite belongs here." else "No titles in this view.", heading = true)
            CinemaText(if (saved.isEmpty()) "Save a title from its details and come back whenever you’re ready." else "Choose another filter to see your saved titles.", muted = true)
            if (saved.isEmpty() && onBrowseHome != null) CinemaAction("Browse Home", primary = true, onClick = onBrowseHome)
        }
        items(visible, key = { it.type + it.id }) { entry ->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CinemaSurface).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Artwork(entry.poster, entry.name, Modifier.width(72.dp).aspectRatio(2f / 3f))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CinemaText(entry.name, heading = true, maxLines = 2)
                        CinemaText(when {
                            entry.canResume -> "Continue from ${entry.positionMs / 60000} min"
                            entry.watched -> "Watched"
                            else -> entry.type.replaceFirstChar { it.uppercase() }
                        }, muted = true)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaAction(if (entry.canResume) "Continue watching" else "View title",
                        restorationFocus("open:${entry.type}:${entry.id}", focus) { focus = it }.actionDescription(if (entry.canResume) "Continue watching ${entry.name}" else "View ${entry.name}"), primary = true) {
                        if (entry.canResume && onResume != null) onResume(entry) else onOpen(entry.type, entry.id)
                    }
                    if (entry.canResume) CinemaAction("Details", restorationFocus("details:${entry.type}:${entry.id}", focus) { focus = it }.actionDescription("View details for ${entry.name}")) { onOpen(entry.type, entry.id) }
                    CinemaAction(if (entry.watched) "Mark unwatched" else "Mark watched", Modifier.actionDescription(if (entry.watched) "Mark ${entry.name} unwatched" else "Mark ${entry.name} watched")) { model.setWatched(entry.type, entry.id, !entry.watched) }
                    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
                    CinemaAction(if (expanded) "Fewer actions" else "More actions", Modifier.actionDescription(if (expanded) "Fewer actions for ${entry.name}" else "More actions for ${entry.name}")) { expanded = !expanded }
                    if (expanded) {
                        if (entry.canResume) CinemaAction("Remove from Continue Watching", Modifier.actionDescription("Remove ${entry.name} from Continue Watching")) {
                            if (onClearProgress != null) onClearProgress(entry) else model.clearProgress(entry)
                        }
                        CinemaAction("Remove from library", Modifier.actionDescription("Remove ${entry.name} from library")) { model.setLibrary(entry.type, entry.id, false) }
                    }
                }
            }
        }
    }
}
