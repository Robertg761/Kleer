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

/**
 * The modules' buttons on a title page, after the page's own, in module order. On a television each one is a stop of
 * the action row and is where focus returns ([focus], [onFocused]: the page's saved focus); on a phone they are compact.
 * Draws nothing when no module has a title action, or outside the shell.
 */
@Composable internal fun FeatureTitleButtons(media: MediaItem, resumeVideoId: String?, firstEpisode: VideoInfo?, modifier: Modifier = Modifier,
    focus: (() -> String)? = null, onFocused: ((String) -> Unit)? = null) {
    val host = LocalFeatureHost.current ?: return
    val modules = FeatureRegistry.modules
    if (modules.all { it.titleActions.isEmpty() }) return
    // The episode Resume would continue, else the one Play would start.
    val target = remember(media, resumeVideoId, firstEpisode) {
        TitleTarget(media, media.videos.firstOrNull { it.id == resumeVideoId } ?: firstEpisode)
    }
    for (module in modules) for (action in module.titleActions) key(action.key) {
        val button = action.button(target, host.env)
        if (button != null) {
            if (host.television) CinemaButton(button.label, button.onClick, modifier
                .then(if (focus != null && onFocused != null) restorationFocus(titleActionFocusKey(action.key), focus, onFocused) else Modifier)
                .actionDescription(button.description), variant = ButtonVariant.Glass, icon = button.icon)
            else CinemaButton(button.label, button.onClick, modifier.actionDescription(button.description),
                variant = ButtonVariant.Glass, size = ButtonSize.Compact, icon = button.icon)
        }
    }
}

/**
 * The frame of a feature page, like Open torrent's and Account's: Back and the page's title (pinned on a phone while
 * the page scrolls under it), then [content] in a column of cards at most [width] wide. On a television Back is also
 * the remote's Back key; put the page's main control first so focus lands there (`FocusOnAppear` or a requester).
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
