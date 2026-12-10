package app.kleer.features

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kleer.browse.actionDescription
import app.kleer.core.MediaItem
import app.kleer.core.VideoInfo
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.LocalTelevision
import app.kleer.ui.TvEdgeMargins
import app.kleer.ui.pinnedHeader
import app.kleer.ui.restorationFocus

/** A title page's saved focus key for the button of the [TitleAction] keyed [key]. */
internal fun titleActionFocusKey(key: String) = TitleActionFocusPrefix + key
internal const val TitleActionFocusPrefix = "feature-action:"

/** A module's button that draws on a title page now, with its [TitleAction.key]. */
internal class ShownTitleButton(val key: String, val button: TitleButton)

/** The title buttons drawn on a television now, by focus key: a saved focus key for one that is gone is not valid. */
internal object DrawnTitleButtons {
    private val keys = mutableSetOf<String>()
    operator fun contains(focusKey: String) = focusKey in keys
    internal fun add(focusKey: String) { keys += focusKey }
    internal fun remove(focusKey: String) { keys -= focusKey }
}

/**
 * The modules' buttons for a title page now, in module order, leaving out those placed on the other kind of device.
 * Empty when no module has a title action, or outside the shell. On a television the page draws the first in its
 * action row ([FeatureTitleButton]) and offers the rest in its More sheet ([FeatureTitleSheetRow]).
 */
@Composable internal fun featureTitleButtons(media: MediaItem, resumeVideoId: String?, firstEpisode: VideoInfo?): List<ShownTitleButton> {
    val host = LocalFeatureHost.current ?: return emptyList()
    val modules = FeatureRegistry.modules
    if (modules.all { it.titleActions.isEmpty() }) return emptyList()
    // The episode Resume would continue, else the one Play would start.
    val target = remember(media, resumeVideoId, firstEpisode) {
        TitleTarget(media, media.videos.firstOrNull { it.id == resumeVideoId } ?: firstEpisode)
    }
    val shown = mutableListOf<ShownTitleButton>()
    for (module in modules) for (action in module.titleActions) if (action.placement.shows(host.television)) key(action.key) {
        action.button(target, host.env)?.let { shown += ShownTitleButton(action.key, it) }
    }
    return shown
}

/**
 * One module button in a title page's action row. On a television it is a stop of the row and where focus returns
 * ([focus], [onFocused]: the page's saved focus); on a phone it is compact.
 */
@Composable internal fun FeatureTitleButton(shown: ShownTitleButton, modifier: Modifier = Modifier,
    focus: (() -> String)? = null, onFocused: ((String) -> Unit)? = null) {
    val button = shown.button
    if (LocalTelevision.current) {
        val focusKey = titleActionFocusKey(shown.key)
        androidx.compose.runtime.DisposableEffect(focusKey) { DrawnTitleButtons.add(focusKey); onDispose { DrawnTitleButtons.remove(focusKey) } }
        CinemaButton(button.label, button.onClick, modifier
            .then(if (focus != null && onFocused != null) restorationFocus(focusKey, focus, onFocused) else Modifier)
            .actionDescription(button.description), variant = ButtonVariant.Glass, icon = button.icon)
    }
    else CinemaButton(button.label, button.onClick, modifier.actionDescription(button.description),
        variant = ButtonVariant.Glass, size = ButtonSize.Compact, icon = button.icon)
}

/** A module button moved into a television title page's More sheet. */
@Composable internal fun FeatureTitleSheetRow(shown: ShownTitleButton, dismiss: () -> Unit, modifier: Modifier = Modifier) {
    app.kleer.ui.SheetRow(shown.button.label, { dismiss(); shown.button.onClick() }, modifier, description = shown.button.description, icon = shown.button.icon)
}

/**
 * The frame of a feature page, like Open torrent's and Account's: Back and the page's title (pinned on a phone while
 * the page scrolls under it), then [content] in a column of cards at most [width] wide. On a television Back is also
 * the remote's Back key; put the page's main control first so focus lands there (`rememberFocusOnAppear(active)` or a requester).
 * Keep [state] from [rememberLazyListState] (the default): it is saved, so a page left for a title comes back scrolled
 * as it was.
 */
@Composable internal fun FeaturePaneScaffold(title: String, env: FeaturePaneEnv, subtitle: String? = null,
    state: LazyListState = rememberLazyListState(), width: Dp = 640.dp, content: LazyListScope.() -> Unit) {
    val tv = LocalTelevision.current
    val pane = Modifier.widthIn(max = width).fillMaxWidth()
    TvEdgeMargins {
        LazyColumn(Modifier.fillMaxSize(), state = state, horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = PaddingValues(start = if (tv) 48.dp else 20.dp, end = if (tv) 48.dp else 20.dp, top = if (tv) 27.dp else 16.dp,
                bottom = if (tv) 54.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            pinnedHeader(tv) {
                Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CinemaButton("Back", env::back, variant = ButtonVariant.Glass, size = ButtonSize.Compact, icon = Icons.AutoMirrored.Filled.ArrowBack)
                    Column(Modifier.weight(1f)) {
                        CinemaText(title, heading = true, style = CinemaStyle.Headline)
                        if (subtitle != null) CinemaText(subtitle, muted = true, style = CinemaStyle.BodyM)
                    }
                }
            }
            content()
        }
    }
}

// ---- episode actions ----

/** The episode sheet open now: its title and lines. */
internal class EpisodeSheet(val title: String, val lines: List<Pair<String, () -> Unit>>)

/**
 * What holding (or long-pressing) an episode row does: [toggleWatched] itself when no module offers an action for
 * that episode (as before modules existed), else it opens a sheet with "Mark watched"/"Mark unwatched" first, then
 * the modules' actions, drawn by [FeatureEpisodeSheet].
 */
@Composable internal fun episodeHold(series: MediaItem, episode: VideoInfo, toggleWatched: () -> Unit): () -> Unit {
    val host = LocalFeatureHost.current ?: return toggleWatched
    if (FeatureRegistry.modules.all { it.episodeActions.isEmpty() }) return toggleWatched
    return {
        val items = FeatureRegistry.modules.flatMap { it.episodeActions }.filter { it.placement.shows(host.television) }
            .mapNotNull { it.action(series, episode, host.env) }
        if (items.isEmpty()) toggleWatched()
        else host.episodeSheet = EpisodeSheet(episode.title.takeIf { it.isNotBlank() } ?: series.name,
            listOf((if (episode.watched) "Mark unwatched" else "Mark watched") to toggleWatched) + items.map { it.label to it.onClick })
    }
}

/** The sheet [episodeHold] opened, if any. Put once on the title page; the sheet closes for good when the page goes. */
@Composable internal fun FeatureEpisodeSheet() {
    val host = LocalFeatureHost.current ?: return
    if (FeatureRegistry.modules.all { it.episodeActions.isEmpty() }) return
    // A page replaced from outside (a request, a title from the TV's search) takes its sheet with it: never reopen it
    // on the next title page with the old episode's lines.
    androidx.compose.runtime.DisposableEffect(host) { onDispose { host.episodeSheet = null } }
    val sheet = host.episodeSheet ?: return
    val first = remember(sheet) { androidx.compose.ui.focus.FocusRequester() }
    app.kleer.ui.CinemaSheet(sheet.title, { host.episodeSheet = null }, first) { dismiss ->
        sheet.lines.forEachIndexed { index, (label, run) ->
            app.kleer.ui.SheetRow(label, { dismiss(); run() }, if (index == 0) Modifier.focusRequester(first) else Modifier)
        }
    }
}
