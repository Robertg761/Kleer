@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.kleer.browse

import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.lazy.LazyListScope

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.kleer.core.*
import app.kleer.playback.PlaybackSourceKind
import app.kleer.playback.classifyStream
import app.kleer.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import kotlinx.serialization.json.*

internal sealed interface DetailRow {
    val key: String
    data object Hero : DetailRow { override val key = "hero" }
    data object EpisodesHeader : DetailRow { override val key = "episodes-header" }
    data object Seasons : DetailRow { override val key = "seasons" }
    data class Episode(val video: VideoInfo) : DetailRow { override val key = "episode:${video.id}" }
    data object About : DetailRow { override val key = "about" }
    data object More : DetailRow { override val key = "more" }
    /** A feature module's row of posters (app.kleer.features.TitleShelf). */
    data class Shelf(val shelfKey: String) : DetailRow { override val key = "shelf:$shelfKey" }
}

/** The season of the episode in progress (or up next), when the title has more than one season. */
internal fun resumeSeason(media: MediaItem?, entry: LibraryEntry?): Int? {
    val videos = media?.videos ?: return null
    val current = entry?.videoId?.let { id -> videos.firstOrNull { it.id == id } }?.season ?: return null
    return current.takeIf { videos.mapNotNull { it.season }.distinct().size > 1 }
}

/** Specials (season 0) never interleave with the regular run; everything else keeps provider order. */
private fun visibleEpisodes(media: MediaItem, season: Int?, hideWatched: Boolean = false): List<VideoInfo> {
    val (regular, specials) = media.videos.filter { (season == null || it.season == season) && (!hideWatched || !it.watched) }.distinctBy { it.id }
        .partition { (it.season ?: 1) > 0 }
    return regular + specials
}

internal fun detailRows(media: MediaItem?, season: Int?, about: Boolean = false, more: Boolean = false,
    shelves: List<String> = emptyList(), hideWatched: Boolean = false): List<DetailRow> = buildList {
    add(DetailRow.Hero)
    if (media != null && media.videos.isNotEmpty()) {
        add(DetailRow.EpisodesHeader)
        if (media.videos.any { it.season != null }) add(DetailRow.Seasons)
        visibleEpisodes(media, season, hideWatched).forEach { add(DetailRow.Episode(it)) }
    }
    shelves.forEach { add(DetailRow.Shelf(it)) }
    if (about) add(DetailRow.About)
    if (more) add(DetailRow.More)
}

/** Which lazy row owns a focus key. Index lookups go through row keys so layout changes cannot break restoration. */
private fun rowKeyFor(focusKey: String): String = when {
    focusKey.startsWith("season:") -> DetailRow.Seasons.key
    focusKey.startsWith("episode:") -> focusKey
    focusKey.startsWith("more:") -> DetailRow.More.key
    focusKey.startsWith("cast:") -> DetailRow.About.key
    focusKey.startsWith("shelf:") -> "shelf:" + focusKey.removePrefix("shelf:").substringBefore(':')
    else -> DetailRow.Hero.key
}

private val MarkWatchedUndoMs = 6_000L

/** A watched change just made on a title's page, and how to take it back. A new one replaces it. */
private class WatchedChange(val message: String, val undoDescription: String, val undo: () -> Unit)

/** Episodes composed this soon after a season pick belong to the new list on screen and rise in. */
private const val SeasonRiseWindowNs = 300_000_000L

/**
 * A new season's episodes fade up from slightly below, one after another (a short stagger, capped), so the switch
 * reads as one list replacing another. Off under reduced motion, and for anything not just put there by a pick.
 */
@Composable private fun Modifier.riseIn(play: Boolean, order: Int): Modifier {
    val motion = LocalMotion.current
    val progress = remember { androidx.compose.animation.core.Animatable(if (play && !motion.reduced) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (progress.value < 1f) {
            delay(Motion.StaggerStep.toLong() * order.coerceIn(0, Motion.StaggerMax))
            progress.animateTo(1f, motion.tween(Motion.Long, easing = Motion.Decelerate))
        }
    }
    return graphicsLayer {
        val p = progress.value
        alpha = p
        translationY = (1f - p) * 28.dp.toPx()
    }
}

@OptIn(ExperimentalLayoutApi::class)
/** How much of the next section shows under the TV hero, so the page reads as scrollable. */
private val TvDetailPeek = 64.dp

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable fun DetailScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit,
    onClearProgress: ((LibraryEntry) -> Unit)? = null, onQuickPlay: ((String, String, Boolean) -> Unit)? = null,
    onOpenTitle: (String, String) -> Unit = { _, _ -> }, onPerson: ((String) -> Unit)? = null, onStreams: (String, String) -> Unit) {
    // A provider can return a bare title while the provider with its episodes is still loading.
    // Once loading finishes, a series with no episodes falls back to the usual title page.
    val media = state.details?.takeUnless { state.startAtEpisodes && state.detailsLoading && it.videos.isEmpty() }
    val television = LocalTelevision.current
    val entry = media?.let { item -> state.library.firstOrNull { it.id == item.id && it.type == item.type } }
    val primaryFocus = when {
        !television || media == null -> "back"
        entry?.canResume == true -> "resume"
        media.videos.isEmpty() -> "play"
        else -> "episodes"
    }
    var focus by rememberSaveable(state.metaId) { mutableStateOf(primaryFocus) }
    var initializedFocus by rememberSaveable(state.metaId) { mutableStateOf(false) }
    // A series in progress opens on the season being watched instead of the whole run.
    var season by rememberSaveable(media?.id) { mutableStateOf(resumeSeason(media, entry)) }
    // When the season last changed: episodes composed just after it rise into place, later ones (scrolled to) do not.
    var seasonSwitchedAt by remember(media?.id) { mutableLongStateOf(0L) }
    fun pickSeason(number: Int?) {
        if (number == season) return
        seasonSwitchedAt = System.nanoTime()
        season = number
    }
    var expanded by rememberSaveable(media?.id) { mutableStateOf(false) }
    // The last watched change (the whole title, or one episode by a held OK, a long press or its tick), shown for a
    // few seconds with Undo.
    var watchedChange by remember(media?.id) { mutableStateOf<WatchedChange?>(null) }
    val listState = rememberLazyListState()
    val listTop = if (television) 27.dp else 12.dp
    val rowGap = 12.dp
    // The hero ends just above Episodes. Don't leave a sliver of its buttons in the TV's top padding.
    val episodeOffset = with(LocalDensity.current) { (listTop - rowGap).roundToPx() }
    // The season chips' row keeps its place here, not in the row: scrolled off the page and back, a row of its own
    // started again at "All seasons", so the chosen season further along was not there for Up to reach.
    val seasonRow = rememberLazyListState()
    val chosenChip = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val focusToRestore = focus
    val similar = remember(media, state.catalogRows) { media?.let { similarTitles(it, state.catalogRows) }.orEmpty() }
    val about = media != null && hasAboutContent(media)
    // Feature modules' rows of posters (a film's series): they arrive below what is focused and never take focus.
    val shelves = app.kleer.features.featureTitleShelves(media)
    val shelfKeys = shelves.map { it.key }
    var hideWatched by rememberSaveable(media?.id) { mutableStateOf(false) }
    val rows = remember(media, season, about, similar.isNotEmpty(), shelfKeys, hideWatched) {
        detailRows(media, season, about, similar.isNotEmpty(), shelfKeys, hideWatched)
    }

    // A settled load with no title is held as a skeleton until the core reports a failure or a grace period passes,
    // so the one or two frames between "loading ended" and "title arrived" never flash an error.
    val settledEmpty = media == null && !state.detailsLoading
    val explicitError = state.errors.any { it.operation == CoreOperation.DETAILS }
    var graceElapsed by remember(state.metaId) { mutableStateOf(false) }
    LaunchedEffect(state.metaId, settledEmpty) {
        graceElapsed = false
        if (settledEmpty) { delay(DetailsFailureGraceMs); graceElapsed = true }
    }
    val failed = showDetailsFailure(media != null, state.detailsLoading, explicitError, graceElapsed)

    // Where the chosen season's chip sits in its row ("All seasons" first), and whether it is laid out to take focus.
    fun chosenChipIndex(): Int = season?.let { number -> media?.let { orderedSeasons(it.videos).indexOf(number) + 1 } } ?: 0
    fun chosenChipShown(): Boolean = seasonRow.layoutInfo.visibleItemsInfo.any { it.index == chosenChipIndex() }
    /** Brings the chosen chip into its row, with a chip or two before it left in sight. */
    suspend fun revealChosenChip() { if (!chosenChipShown()) seasonRow.scrollToItem((chosenChipIndex() - 2).coerceAtLeast(0)) }
    LaunchedEffect(media?.id, season) { if (television && media != null) revealChosenChip() }

    fun showEpisodes(): Boolean {
        val first = rows.firstOrNull { it is DetailRow.Episode } ?: return false
        // Position the list on its next layout pass, including when a cached title is still composing.
        listState.requestScrollToItem(rows.indexOf(DetailRow.EpisodesHeader), episodeOffset)
        if (!television && season != null) seasonRow.requestScrollToItem((chosenChipIndex() - 1).coerceAtLeast(0))
        focus = first.key
        return true
    }

    var previousSeason by remember { mutableStateOf(season) }
    val similarNow by rememberUpdatedState(similar)
    val shelvesNow by rememberUpdatedState(shelves)
    // Restore on entry or season navigation. Filtering and progress updates keep the current viewport.
    LaunchedEffect(media?.id, season) {
        if (media != null) {
            // Only jump on entry. Returning from sources or changing season keeps the viewer's choice.
            if (!initializedFocus && state.startAtEpisodes && showEpisodes()) {
                previousSeason = season
                initializedFocus = true
                return@LaunchedEffect
            }
            val visibleVideos = visibleEpisodes(media, season, hideWatched)
            val seasons = orderedSeasons(media.videos)
            val valid = buildSet {
                add("back")
                if (entry?.canResume == true) addAll(listOf("resume", "start-over", "choose-source", "more"))
                else if (media.videos.isEmpty()) addAll(listOf("play", "choose-source"))
                else if (television) addAll(listOf("episodes", "play-first"))
                if (television) {
                    addAll(listOf("library", "watched"))
                    if (entry?.canResume == true) add("clear-progress")
                }
                if (television && seasons.isNotEmpty()) {
                    add("season:all")
                    addAll(seasons.map { "season:$it" })
                }
                addAll(visibleVideos.map { "episode:${it.id}" })
                if (television) addAll(similarNow.map(::similarFocusKey))
                if (television) shelvesNow.forEach { shelf -> addAll(shelf.cards.map { shelfFocusKey(shelf, it) }) }
                if (television && onPerson != null) addAll(media.cast.map(::castFocusKey))
                // A feature module's button (app.kleer.features.TitleAction) that opened a page Back returns from.
                if (television && focusToRestore.startsWith(app.kleer.features.TitleActionFocusPrefix) &&
                    focusToRestore in app.kleer.features.DrawnTitleButtons) add(focusToRestore)
            }
            val target = if (!initializedFocus) primaryFocus else focusToRestore.takeIf { it in valid } ?: primaryFocus
            val current = detailRows(media, season, about, similarNow.isNotEmpty(), shelvesNow.map { it.key }, hideWatched)
            val itemIndex = current.indexOfFirst { it.key == rowKeyFor(target) }.coerceAtLeast(0)
            // Switching season on a phone keeps the reading position; only TV needs the chip scrolled back into view.
            val seasonOnly = initializedFocus && season != previousSeason
            previousSeason = season
            // A lazy item must be composed before its focus requester can restore the launch action. A season picked on
            // the TV leaves the page where it is (the chip in focus is on screen); jumping its row to the top was the jolt.
            val rowShown = listState.layoutInfo.visibleItemsInfo.any { it.key == rowKeyFor(target) }
            if (seasonOnly && television) { if (!rowShown) listState.animateScrollToItem(itemIndex) }
            else if (!seasonOnly) listState.scrollToItem(itemIndex)
            focus = target
            initializedFocus = true
        }
    }
    LaunchedEffect(watchedChange) { if (watchedChange != null) { delay(MarkWatchedUndoMs); watchedChange = null } }
    val hPad = if (television) 48.dp else 20.dp
    BoxWithConstraints(Modifier.fillMaxSize().background(CinemaColors.Canvas)) {
        val landscape = !television && maxWidth > maxHeight && maxWidth >= 520.dp
        val heroFraction = when {
            media != null && media.background.isNullOrBlank() && media.poster.isNullOrBlank() -> .32f
            landscape -> .8f
            television -> if (media?.videos?.isEmpty() == false) .72f else .64f
            else -> .6f
        }
        val artPane = maxWidth * .42f
        val loading = media == null && !failed
        if (landscape) {
            Box(Modifier.fillMaxHeight().width(artPane)) {
                DetailBackdrop(media?.background ?: media?.poster, media?.name.orEmpty(), loading, null, 1f)
                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                    .55f to Color.Transparent, 1f to CinemaColors.Canvas)))
            }
        } else DetailBackdrop(media?.background ?: media?.poster, media?.name.orEmpty(), loading, listState,
            heightFraction = if (television) 1f else heroFraction + .12f)
        val shown = rememberHeld(media)
        val startPad = if (landscape) artPane + 8.dp else hPad
        val lookaheadPx = with(LocalDensity.current) { DetailLookahead.toPx() }
        CompositionLocalProvider(LocalBringIntoViewSpec provides if (television) LocalMotion.current.reduced.let { reduced -> remember(lookaheadPx, reduced) { DetailScrollSpec(lookaheadPx, reduced) } } else LocalBringIntoViewSpec.current) {
        LazyColumn(if (television) Modifier.fillMaxSize().lookahead(DetailLookahead) else Modifier.fillMaxSize(), state = listState,
            contentPadding = PaddingValues(start = startPad, end = hPad, top = listTop, bottom = if (television) 40.dp + DetailLookahead else 24.dp),
            verticalArrangement = Arrangement.spacedBy(rowGap)) {
            // Episodes are keyed per season pick, so a new season replaces the list as a whole (and rises in) instead of
            // the episodes both seasons share sliding the length of the page while the others cross-fade over them.
            items(rows, key = { if (it is DetailRow.Episode) "${it.key}@${season ?: "all"}" else it.key }) { row ->
                when (row) {
                    // TV: the hero is the whole first screen, minus a peek of the next section, with the copy at
                    // the bottom left over full-bleed art. Phones keep a hero sized to their content.
                    DetailRow.Hero -> Box(Modifier.fillMaxWidth().then(if (television) Modifier.heightIn(min = maxHeight - listTop - TvDetailPeek)
                        else Modifier.heightIn(min = maxHeight * heroFraction))) {
                        val phase = when { media != null -> 0; failed -> 2; else -> 1 }
                        // TV: the copy never rises into the Back pill's band at the top of the screen.
                        Crossfade(phase, Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(top = if (television) 52.dp else 0.dp),
                            animationSpec = LocalMotion.current.tween(Motion.Medium), label = "details reveal") { current ->
                            val item = shown
                            if (current == 0 && item != null) HeroContent(item, entry, model, { focus }, { focus = it }, onClearProgress, onQuickPlay,
                                onStreams, expanded, { expanded = !expanded }, onChooseEpisodes = if (television) ({ showEpisodes() }) else null,
                                onMarkedWatched = {
                                    watchedChange = WatchedChange("Marked as watched", "Undo marking ${item.name} watched") {
                                        model.setWatched(item.type, item.id, false)
                                    }
                                })
                            else if (current == 2) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Spacer(Modifier.height(56.dp))
                                CinemaText("Couldn't load this title", Modifier.browseStatus(), style = CinemaStyle.Headline, semanticHeading = true)
                                state.message?.let { CinemaText(it, Modifier.browseStatus(), muted = true) }
                                state.errors.filter { it.operation == CoreOperation.DETAILS }.forEach { InlineBanner(it.message) }
                                // TV: the page opened on Back while it loaded; the remote belongs on the way forward.
                                val retry = remember { FocusRequester() }
                                LaunchedEffect(Unit) { if (television) { withFrameNanos { }; runCatching { retry.requestFocus() } } }
                                CinemaButton("Try again", { model.retryDetails() }, Modifier.focusRequester(retry), variant = ButtonVariant.Primary,
                                    size = ButtonSize.Large, icon = Icons.Default.Refresh)
                            } else Column {
                                Spacer(Modifier.height(56.dp))
                                HeroSkeleton("Loading details…")
                                // A long wait says so and offers to ask again (issue #41).
                                if (rememberLongWait(true)) Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    LongWaitNote("This is taking longer than usual. The addon for this title may be slow.")
                                    CinemaButton("Try again", { model.retryDetails() }, variant = ButtonVariant.Glass,
                                        size = ButtonSize.Compact, icon = Icons.Default.Refresh)
                                }
                            }
                        }
                        if (television) BackPill("Back", onBack, Modifier.align(Alignment.TopStart).then(restorationFocus("back", { focus }) { focus = it }))
                    }
                    // Leave room for the floating Back button when opening here on a portrait phone.
                    DetailRow.EpisodesHeader -> SectionHeader("Episodes", Modifier.padding(
                        top = if (state.startAtEpisodes && !television && !landscape) 56.dp else 8.dp).animateItem(),
                        actionLabel = if (hideWatched) "Show all" else "Hide watched".takeIf { media?.videos?.any { it.watched } == true },
                        onAction = if (hideWatched || media?.videos?.any { it.watched } == true) ({ hideWatched = !hideWatched }) else null,
                        supporting = if (hideWatched) "${rows.count { it is DetailRow.Episode }} unwatched"
                        else media?.videos?.size?.let { (if (it == 1) "1 episode" else "$it episodes") +
                            // Touch has a tick button on every episode, so only the remote needs telling about the hold.
                            if (television) "  ·  hold OK to mark watched" else "" })
                    DetailRow.Seasons -> {
                        val seasons = media?.let { orderedSeasons(it.videos) }.orEmpty()
                        // Down from the actions above enters on the chosen season, like Up from the episodes below.
                        LazyRow(Modifier.animateItem().then(if (television) Modifier.focusProperties {
                            enter = { if (chosenChipShown()) chosenChip else FocusRequester.Default }
                        }.rowStopsAtEnds().focusGroup() else Modifier), state = seasonRow, horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(horizontal = if (television) 8.dp else 0.dp, vertical = if (television) 6.dp else 0.dp)) {
                            item(key = "season:all") {
                                CinemaChip("All seasons", season == null, { pickSeason(null) },
                                    if (television) restorationFocus("season:all", { focus }) { focus = it }
                                        .then(if (season == null) Modifier.focusRequester(chosenChip) else Modifier) else Modifier)
                            }
                            items(seasons, key = { "season:$it" }) { number ->
                                CinemaChip(seasonLabel(number), season == number, { pickSeason(number) },
                                    if (television) restorationFocus("season:$number", { focus }) { focus = it }
                                        .then(if (season == number) Modifier.focusRequester(chosenChip) else Modifier) else Modifier)
                            }
                        }
                    }
                    is DetailRow.Episode -> {
                        val item = media ?: return@items
                        val video = row.video
                        val label = episodeLabel(video)
                        // An episode only queued behind a finished one has no time left to show.
                        val resume = entry?.takeIf { it.canResume && it.begun && it.videoId == video.id }
                        val multiSeason = season == null && orderedSeasons(item.videos).size > 1
                        val shortLabel = buildList {
                            if (multiSeason) video.season?.let { add(if (it <= 0) "Special" else "S$it") }
                            video.episode?.let { add("E$it") }
                            add(video.title)
                        }.joinToString(" · ")
                        val progress = resume?.takeIf { it.durationMs > 0 }?.let { it.positionMs.toFloat() / it.durationMs }
                        // Up from the first episode goes to the season chip that is selected, not to whichever chip is
                        // nearest by position. The chip may be out of its row's sight, or its row off the page: both are
                        // brought back first, then focus is asked of the chip itself (the remembered key alone was set
                        // and then never acted on, which left Up doing nothing at all).
                        val upToSeason = if (television && media.videos.any { it.season != null } &&
                            visibleEpisodes(item, season, hideWatched).firstOrNull()?.id == video.id) Modifier.onPreviewKeyEvent { event ->
                            if (event.key == androidx.compose.ui.input.key.Key.DirectionUp) {
                                if (event.type == KeyEventType.KeyDown) scope.launch {
                                    val seasonsRow = rows.indexOf(DetailRow.Seasons)
                                    if (seasonsRow >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == seasonsRow })
                                        listState.scrollToItem(seasonsRow)
                                    revealChosenChip()
                                    focus = season?.let { "season:$it" } ?: "season:all"
                                    withFrameNanos { }
                                    runCatching { chosenChip.requestFocus() }
                                }
                                true
                            } else false
                        } else Modifier
                        val toggleEpisode = {
                            val was = video.watched
                            model.setWatched(item.type, item.id, !was, video.id)
                            watchedChange = WatchedChange((if (was) "Marked unwatched: " else "Marked watched: ") + shortLabel,
                                "Undo marking $label " + if (was) "unwatched" else "watched") {
                                model.setWatched(item.type, item.id, was, video.id)
                            }
                        }
                        EpisodeCard(shortLabel, label, video.thumbnail ?: item.background ?: item.poster,
                            formatAirDate(video.released), video.overview,
                            progress = progress,
                            resumeText = resume?.let { remainingLabel(it) ?: resumeFromLabel(it.positionMs) },
                            // One press plays the best source; the player's source button and Choose source pick another.
                            onClick = { if (onQuickPlay != null) onQuickPlay(item.type, video.id, false) else onStreams(item.type, video.id) },
                            modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
                                .riseIn(remember { seasonSwitchedAt != 0L && System.nanoTime() - seasonSwitchedAt < SeasonRiseWindowNs },
                                    visibleEpisodes(item, season, hideWatched).indexOfFirst { it.id == video.id })
                                .then(upToSeason).then(restorationFocus("episode:${video.id}", { focus }) { focus = it })
                                .actionDescription("Play ${item.name}, $label" + if (video.watched) ", watched" else ""),
                            runtime = formatRuntime(item.runtime), watched = video.watched,
                            // Holding OK (or a long press) ticks or unticks the episode: the way to mark one seen
                            // elsewhere, or to take back a tick that playback put there.
                            onToggleWatched = toggleEpisode,
                            // Feature modules' actions for this episode (app.kleer.features.EpisodeAction): with any, the
                            // hold opens a sheet with Mark watched first; with none it ticks as before.
                            onHold = app.kleer.features.episodeHold(item, video, toggleEpisode))
                    }
                    // With nothing focusable under it, About is a TV focus stop, or a remote could never scroll down to it.
                    // With cast names to press, About is reached through them; facts alone are a reading stop.
                    DetailRow.About -> media?.let { AboutSection(it, Modifier.padding(top = 12.dp).animateItem()
                        .tvReadingStop(enabled = aboutIsLastStop(rows) && (onPerson == null || it.cast.isEmpty())),
                        onPerson = onPerson, focus = { focus }, onFocused = { focus = it }) }
                    is DetailRow.Shelf -> shelves.firstOrNull { it.key == row.shelfKey }?.let { shelf ->
                        FeatureShelfRow(shelf, state.library, { focus }, { focus = it }, onOpenTitle, hPad, Modifier.padding(top = 12.dp).animateItem())
                    }
                    DetailRow.More -> MoreLikeThis(similar, { focus }, { focus = it }, onOpenTitle, hPad,
                        Modifier.padding(top = 12.dp).animateItem())
                }
            }
        }
        }
        // Phones: Back floats over the page, so it never scrolls away with the hero.
        if (!television) BackPill("Back", onBack, Modifier.align(Alignment.TopStart).padding(start = hPad, top = 12.dp)
            .then(restorationFocus("back", { focus }) { focus = it }))
        app.kleer.features.FeatureEpisodeSheet()
        val change = rememberHeld(watchedChange)
        CinemaToast(watchedChange != null, change?.message.orEmpty(), toastPlace(phonePadding = PaddingValues(start = hPad, end = hPad, bottom = 24.dp))
            .inert(watchedChange == null)) {
            change?.let { shown ->
                CinemaButton("Undo", { if (watchedChange === shown) { watchedChange = null; shown.undo() } },
                    Modifier.actionDescription(shown.undoDescription), variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun HeroContent(media: MediaItem, entry: LibraryEntry?, model: BrowseViewModel, focus: () -> String,
    onFocused: (String) -> Unit, onClearProgress: ((LibraryEntry) -> Unit)?, onQuickPlay: ((String, String, Boolean) -> Unit)?,
    onStreams: (String, String) -> Unit, expanded: Boolean, onToggleExpanded: () -> Unit, onChooseEpisodes: (() -> Unit)?,
    onMarkedWatched: () -> Unit) {
    val television = LocalTelevision.current
    val readable = Modifier.fillMaxWidth(if (television) .55f else 1f)
    val synopsis = media.description?.takeIf { it.isNotBlank() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (television) 18.dp else 14.dp)) {
        // TV reads top to bottom like a poster: title art, facts, story, credits, then the actions nearest the
        // episodes below. Phones keep the actions above the synopsis, within thumb reach.
        if (!television) Spacer(Modifier.height(56.dp))
        Column(readable, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TitleBlock(media.name, media.logo)
            MetadataLine(metaFacts(media))
            app.kleer.features.FeatureTitleFacts(media)
            val seasonCount = media.videos.mapNotNull { it.season }.filter { it > 0 }.distinct().size
            if (media.videos.isNotEmpty()) CinemaText(buildString {
                append(media.videos.size).append(if (media.videos.size == 1) " episode" else " episodes")
                if (seasonCount > 1) append(" · ").append(seasonCount).append(" seasons")
            }, style = CinemaStyle.Caption, color = CinemaColors.TextTertiary)
        }
        if (television) {
            synopsis?.let { Synopsis(it, media.name, expanded, onToggleExpanded, readable) }
            // With a synopsis the hero has no room for credits as well; the cast is in About further down.
            if (synopsis == null) CreditsLine(media, readable)
        }
        DetailActions(media, entry, model, focus, onFocused, onClearProgress, onQuickPlay, onStreams, onChooseEpisodes, onMarkedWatched)
        if (!television) synopsis?.let { Synopsis(it, media.name, expanded, onToggleExpanded, readable) }
    }
}

/**
 * Keep playback and Save immediately available. Phone actions share a More sheet, and TV keeps
 * a short row of labeled actions with fixed slots for Save and Watched.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun DetailActions(media: MediaItem, entry: LibraryEntry?, model: BrowseViewModel,
    focus: () -> String, onFocused: (String) -> Unit, onClearProgress: ((LibraryEntry) -> Unit)?,
    onQuickPlay: ((String, String, Boolean) -> Unit)?, onStreams: (String, String) -> Unit,
    onChooseEpisodes: (() -> Unit)?, onMarkedWatched: () -> Unit) {
    val television = LocalTelevision.current
    val glass = ButtonVariant.Glass
    val saved = entry?.inLibrary == true
    val watched = entry?.watched == true
    val resuming = entry?.canResume == true
    val first = remember(media) { firstEpisode(media) }
    val toggleLibrary = { model.setLibrary(media.type, media.id, !saved) }
    val toggleWatched = { model.setWatched(media.type, media.id, !watched); if (!watched) onMarkedWatched() }
    val resumeAction = {
        val video = entry?.videoId ?: media.id
        if (onQuickPlay != null) onQuickPlay(media.type, video, false) else onStreams(media.type, video)
    }
    val startOver = {
        val video = entry?.videoId ?: media.id
        if (onQuickPlay != null) onQuickPlay(media.type, video, true) else { onStreams(media.type, video); model.resumeAt(0) }
    }
    val chooseSource = { onStreams(media.type, entry?.videoId ?: media.id) }
    /** Starts [video] on the best source without showing the list ([QuickPlayController]). */
    val play = { video: String -> if (onQuickPlay != null) onQuickPlay(media.type, video, false) else onStreams(media.type, video) }
    val clearProgress = { entry?.let { (onClearProgress ?: model::clearProgress)(it) }; Unit }
    var moreOpen by remember { mutableStateOf(false) }
    // On TV the first extra action can sit in the row. Phone actions live in More.
    val featureButtons = app.kleer.features.featureTitleButtons(media, entry?.videoId, first)
    // Not resuming, the row has room for one more pill, not for More and a pill: two or more all go under More.
    val featureInline = if (television && !resuming && featureButtons.size > 1) emptyList() else if (television) featureButtons.take(1) else featureButtons
    val featureOverflow = if (television) featureButtons - featureInline.toSet() else emptyList()

    if (television) {
        val showMore = resuming || featureOverflow.isNotEmpty()
        // Clearing progress, undoing it or syncing another device can replace the focused button.
        // Keep the page still and only move focus if the previous action has gone away.
        // Capture this before the old node detaches. Android can assign focus to a different
        // part of the page in the same frame, before a launched effect gets to run.
        val previousAction = remember(resuming, showMore) { focus() }
        LaunchedEffect(resuming, showMore) {
            val disappeared = when (previousAction) {
                "play", "choose-source", "episodes", "play-first" -> resuming
                "resume" -> !resuming
                "more" -> !showMore
                else -> false
            }
            if (disappeared) onFocused(when {
                resuming -> "resume"
                media.videos.isEmpty() -> "play"
                else -> "episodes"
            })
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val center = Modifier.align(Alignment.CenterVertically)
            if (resuming) {
                CinemaButton(resumeLabel(entry), resumeAction,
                    center.then(restorationFocus("resume", focus, onFocused)).actionDescription("Resume ${media.name}"),
                    variant = ButtonVariant.Primary, size = ButtonSize.Large, icon = Icons.Default.PlayArrow)
                // Start over, Choose source and Remove from Continue Watching are under "More" (after Save and Watched):
                // six pills wrapped to a second row that the 540dp screen cut in half.
            } else if (media.videos.isEmpty()) {
                // Play starts the best source straight away; Choose source opens the full list.
                CinemaButton("Play", { play(media.id) },
                    center.then(restorationFocus("play", focus, onFocused)).actionDescription("Play ${media.name}"),
                    variant = ButtonVariant.Primary, size = ButtonSize.Large, icon = Icons.Default.PlayArrow)
                CinemaButton("Choose source", { onStreams(media.type, media.id) },
                    center.then(restorationFocus("choose-source", focus, onFocused)).lookupText("Choose a source")
                        .actionDescription("Choose source for ${media.name}"), variant = glass, icon = KleerIcons.Tune)
            } else if (onChooseEpisodes != null) {
                CinemaButton("Choose an episode", onChooseEpisodes,
                    center.then(restorationFocus("episodes", focus, onFocused)).actionDescription("Choose an episode of ${media.name}"),
                    variant = ButtonVariant.Primary, size = ButtonSize.Large, icon = Icons.Default.PlayArrow)
                if (first != null) CinemaButton(playEpisodeLabel(first), { play(first.id) },
                    center.then(restorationFocus("play-first", focus, onFocused))
                        .actionDescription("${playEpisodeLabel(first)} of ${media.name}"), variant = glass, icon = Icons.Default.PlayArrow)
            }
            CinemaButton(if (saved) "Saved" else "Save", toggleLibrary,
                center.then(restorationFocus("library", focus, onFocused)).width(132.dp)
                    .actionDescription(if (saved) "Remove ${media.name} from library" else "Save ${media.name} to library"),
                variant = glass, icon = libraryIcon(saved))
            CinemaButton(if (watched) "Watched" else "Mark watched", toggleWatched,
                center.then(restorationFocus("watched", focus, onFocused)).width(196.dp)
                    .actionDescription(if (watched) "Mark ${media.name} unwatched" else "Mark ${media.name} watched"),
                variant = glass, icon = watchedIcon(watched))
            if (showMore) CinemaButton("More", { moreOpen = true },
                center.then(restorationFocus("more", focus, onFocused)).actionDescription("More actions for ${media.name}"),
                variant = glass, icon = Icons.Default.MoreVert)
            featureInline.firstOrNull()?.let { app.kleer.features.FeatureTitleButton(it, center, focus, onFocused) }
        }
        if (moreOpen && (entry != null && resuming || featureOverflow.isNotEmpty())) {
            val firstRow = remember { FocusRequester() }
            CinemaSheet(media.name, { moreOpen = false }, firstRow) { dismiss ->
                if (entry != null && resuming) {
                    SheetRow("Start over", { dismiss(); startOver() }, Modifier.focusRequester(firstRow),
                        description = "Start ${media.name} over", icon = KleerIcons.Replay)
                    SheetRow("Choose source", { dismiss(); chooseSource() }, description = "Choose source for ${media.name}", icon = KleerIcons.Tune)
                    SheetRow("Remove from Continue Watching", { dismiss(); clearProgress() },
                        description = "Remove ${media.name} from Continue Watching", icon = Icons.Default.Delete, danger = true)
                }
                featureOverflow.forEachIndexed { index, shown ->
                    androidx.compose.runtime.key(shown.key) {
                        app.kleer.features.FeatureTitleSheetRow(shown, dismiss,
                            if (index == 0 && !(entry != null && resuming)) Modifier.focusRequester(firstRow) else Modifier)
                    }
                }
            }
        }
        return
    }

    val primaryLabel = when {
        resuming -> resumeLabel(entry)
        media.videos.isEmpty() -> "Play"
        else -> playEpisodeLabel(first)
    }
    val primaryClick: () -> Unit = when {
        resuming -> resumeAction
        media.videos.isEmpty() -> ({ play(media.id) })
        else -> ({ first?.let { play(it.id) } })
    }
    val primaryDescription = when {
        resuming -> "Resume ${media.name}"
        media.videos.isEmpty() -> "Play ${media.name}"
        else -> "$primaryLabel of ${media.name}"
    }
    // The primary button has the whole width, so "Resume S1 E2 · 12 min" is never cut short; the smaller actions
    // sit on the line under it.
    Column(Modifier.widthIn(max = 460.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CinemaButton(primaryLabel, primaryClick, Modifier.fillMaxWidth().actionDescription(primaryDescription),
            variant = ButtonVariant.Primary, size = ButtonSize.Large, icon = Icons.Default.PlayArrow)
        // Every action carries its word: bare icons left the viewer guessing what a bookmark or an eye would do.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!resuming && media.videos.isEmpty()) CinemaButton("Source", chooseSource,
                Modifier.lookupText("Choose a source").actionDescription("Choose source for ${media.name}"),
                variant = glass, size = ButtonSize.Compact, icon = KleerIcons.Tune)
            CinemaButton(if (saved) "Saved" else "Save", toggleLibrary,
                Modifier.actionDescription(if (saved) "Remove ${media.name} from library" else "Save ${media.name} to library"),
                variant = if (saved) ButtonVariant.Secondary else glass, size = ButtonSize.Compact, icon = libraryIcon(saved))
            CinemaButton("More", { moreOpen = true }, Modifier.actionDescription("More actions for ${media.name}"),
                variant = glass, size = ButtonSize.Compact, icon = Icons.Default.MoreVert)
        }
    }
    if (moreOpen) DetailMoreSheet({ moreOpen = false }, media.name) { dismiss ->
        if (resuming) {
            SheetRow("Start over", { dismiss(); startOver() }, description = "Start ${media.name} over", icon = KleerIcons.Replay)
            SheetRow("Choose source", { dismiss(); chooseSource() }, description = "Choose source for ${media.name}", icon = KleerIcons.Tune)
        }
        SheetRow(if (watched) "Mark unwatched" else "Mark watched", { dismiss(); toggleWatched() }, icon = watchedIcon(watched))
        featureButtons.forEach { shown ->
            androidx.compose.runtime.key(shown.key) { app.kleer.features.FeatureTitleSheetRow(shown, dismiss) }
        }
        if (resuming) SheetRow("Remove from Continue Watching", { dismiss(); clearProgress() },
            description = "Remove ${media.name} from Continue Watching", icon = Icons.Default.Delete, danger = true)
    }
}

/** Save and Watched each have their own "on" icon (a filled bookmark, a tick), so the two are told apart when both are on. */
internal fun libraryIcon(saved: Boolean) = if (saved) KleerIcons.Bookmark else KleerIcons.BookmarkAdd
internal fun watchedIcon(watched: Boolean) = if (watched) Icons.Default.Check else KleerIcons.Visibility

@Composable fun StreamPickerScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit,
    onSelect: (SelectedStream) -> Unit) = StreamPickerScreen(state, model, onBack, onSelect, {})

@OptIn(ExperimentalLayoutApi::class)
@Composable fun StreamPickerScreen(state: BrowseUiState, model: BrowseViewModel, onBack: () -> Unit,
    onSelect: (SelectedStream) -> Unit, onSetupProvider: () -> Unit, backLabel: String = "Back to details") {
    val television = LocalTelevision.current
    val preferences = SourcePreferencesRuntime.observed()
    val ranked = remember(state.streams, state.details?.country, preferences) { rankedSources(state.streams, wantedLanguages(state.details?.country), preferences) }
    fun provider(group: StreamGroup) = state.addons.firstOrNull { it.key == group.addonKey }?.displayName ?: "Unknown addon"
    // The best match owns first focus on every visit, so one press of OK plays; Back is the fallback. Not saved
    // across visits: row keys are provider positions, which a refresh reorders, so a saved key lands mid-list.
    // Except on the way back from the player: then the row that was playing has it, and the list is where it was.
    // The row is recognised by its key and its content together, so a reordered list never focuses a stranger.
    var played by rememberSaveable(state.videoId) { mutableStateOf("") }
    var playedMark by rememberSaveable(state.videoId) { mutableIntStateOf(0) }
    val returning = remember(state.videoId) { ranked.firstOrNull { it.key == played && it.stream.payload.hashCode() == playedMark } }
    // Where the list stood when that row was started. A visit that is not a return starts at the top, whatever an
    // earlier visit scrolled to, so the best match is there to take focus.
    var playedIndex by rememberSaveable(state.videoId) { mutableIntStateOf(0) }
    var playedOffset by rememberSaveable(state.videoId) { mutableIntStateOf(0) }
    val sourceList = remember(state.videoId) { if (returning != null) LazyListState(playedIndex, playedOffset) else LazyListState() }
    // Set once a source has been started: focus changes after that belong to the screen leaving, not to the viewer.
    val leaving = remember(state.videoId) { booleanArrayOf(false) }
    val play = { source: RankedSource ->
        model.selectStream(source.stream)?.let { selection ->
            played = source.key; playedMark = source.stream.payload.hashCode(); leaving[0] = true
            playedIndex = sourceList.firstVisibleItemIndex; playedOffset = sourceList.firstVisibleItemScrollOffset
            onSelect(selection)
        }
        Unit
    }
    val playedFocus = returning?.let { if (it.key == ranked.first().key) "best" else it.key }
    // Back from the Addons screen "Add a source addon" opened returns to that button (or, if the new addon found
    // something, to the best match), not to Back.
    var addonOpened by rememberSaveable(state.videoId) { mutableStateOf(false) }
    var focus by remember(state.videoId) { mutableStateOf(playedFocus ?: if (addonOpened) "addon" else if (ranked.isNotEmpty()) "best" else "back") }
    LaunchedEffect(Unit) { addonOpened = false }
    // While the screen arrives, the window hands focus to the first control it finds, which is Back; that must not
    // count as the viewer choosing Back, or the row that should have focus never gets it. [entering] ends with the
    // first key press or once the row has had its chance.
    var entering by remember(state.videoId) { mutableStateOf(television) }
    var listFocused by remember { mutableStateOf(false) }
    // Once focus has moved on from the row that played, the next visit is an ordinary one again.
    val onFocus = { key: String ->
        if (!(entering && key == "back" && focus != "back")) {
            focus = key
            if (!leaving[0] && key != playedFocus) played = ""
        }
    }
    LaunchedEffect(state.videoId) {
        repeat(6) {
            delay(250)
            if (!entering) return@LaunchedEffect
            // The row was asked for focus before the window was ready to give it: ask again.
            if (!listFocused && focus != "back" && ranked.isNotEmpty()) { val wanted = focus; focus = ""; withFrameNanos { }; focus = wanted }
        }
        entering = false
    }
    var autoFocused by remember(state.videoId) { mutableStateOf(ranked.isNotEmpty()) }
    val ready = remember(ranked) { ranked.drop(1).filter { sourceTier(it.display) > 0 } }
    val downloads = remember(ranked) { ranked.drop(1).filter { sourceTier(it.display) == 0 } }
    LaunchedEffect(ranked.isNotEmpty()) {
        if (ranked.isNotEmpty() && !autoFocused) { autoFocused = true; if (focus == "back" || focus == "addon" || focus == "retry") focus = "best" }
    }
    var unavailableOpen by rememberSaveable(state.videoId) { mutableStateOf(false) }
    var revealUnavailable by remember(state.videoId) { mutableIntStateOf(0) }
    val title = state.details?.name.orEmpty()
    val unavailable = remember(state.streams) {
        prioritizeStreamGroups(state.streams).filter { group -> !group.loading && group.streams.none { describeStream(it).playable } }
    }
    val episode = state.details?.videos?.firstOrNull { it.id == state.videoId }
    val hPad = if (television) 48.dp else 20.dp
    val refresh: @Composable (Boolean) -> Unit = { compact ->
        CinemaButton(if (compact) "Refresh" else "Refresh sources", { model.reloadStreams() }, Modifier.actionDescription("Refresh sources for $title"),
            variant = ButtonVariant.Glass, size = ButtonSize.Compact, icon = Icons.Default.Refresh, enabled = !state.streamsLoading)
    }
    // Loading finished with nothing playable: why (no addon, an addon that failed, nothing found) and what to do next.
    val empty = when {
        state.streamsLoading || ranked.isNotEmpty() -> null
        state.details != null -> emptySources(state.streams, ::provider)
        state.detailsLoading -> null
        else -> EmptySources("Couldn’t load title details", "Try again to find sources for this title.",
            canRetry = true, offerAddon = false)
    }
    // Once an empty result settles, focus the recovery action that is actually on screen.
    LaunchedEffect(empty) {
        if (television && empty != null && focus == "back") {
            delay(300)
            if (focus == "back") focus = if (empty.canRetry) "retry" else "addon"
        }
    }
    val status: @Composable () -> Unit = {
        // One line says what happened: a message that nothing was found is not shown over "Finding sources…", and
        // the list's own "nothing returned" line is left out when a message already says so.
        val note = state.message?.takeIf { !(state.streamsLoading && ranked.isEmpty()) }
        note?.let { CinemaText(it, Modifier.browseStatus(), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary) }
        if (state.details == null && !state.detailsLoading) state.errors.filter { it.operation == CoreOperation.DETAILS }
            .forEach { CinemaText(it.message, Modifier.browseStatus(), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary) }
        if (state.streamsLoading || ranked.isNotEmpty()) Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.streamsLoading) CircularProgressIndicator(Modifier.size(16.dp), color = CinemaColors.Accent, strokeWidth = 2.dp)
            CinemaText(when {
                state.streamsLoading -> "Finding sources…"
                ranked.size == 1 -> "1 source available"
                else -> "${ranked.size} sources available"
            }, Modifier.browseStatus(), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
        }
        // A long search names the addons still being waited on; what has arrived is already listed.
        if (rememberLongWait(state.streamsLoading)) {
            val slow = state.streams.filter { it.loading }.map { provider(it) }.filter { it != "Unknown addon" }.distinct()
            LongWaitNote(buildString {
                append(if (slow.isEmpty()) "This is taking longer than usual." else "Still waiting on ${slow.take(3).joinToString(", ")}.")
                append(if (ranked.isEmpty()) " Some addons take a while to answer." else " Sources that answered are listed.")
            })
        }
    }
    // The way on from an empty list: try again, or add an addon. "Add a source addon" is only offered once loading has
    // finished with nothing, never while "Finding sources…" still runs.
    val emptyActions: @Composable RowScope.(EmptySources) -> Unit = { why ->
        if (why.canRetry) CinemaButton("Try again", { model.reloadStreams() },
            (if (television) restorationFocus("retry", { focus }, onFocus) else Modifier).actionDescription("Try finding sources for $title again"),
            variant = ButtonVariant.Primary, size = ButtonSize.Compact, icon = Icons.Default.Refresh)
        if (why.offerAddon) CinemaButton("Add a source addon", { addonOpened = true; onSetupProvider() },
            if (television) restorationFocus("addon", { focus }, onFocus) else Modifier,
            variant = if (why.canRetry) ButtonVariant.Glass else ButtonVariant.Primary, size = ButtonSize.Compact, icon = KleerIcons.Extension)
    }
    fun LazyListScope.sources() {
        ranked.firstOrNull()?.let { best ->
            item(key = "best") {
                BestMatchCard(best, provider(best.group), title, { play(best) },
                    Modifier.animateItem(), restorationFocus("best", { focus }, onFocus))
            }
        }
        if (ready.isNotEmpty()) item(key = "others") {
            SectionHeader("Other sources", Modifier.padding(top = 12.dp).animateItem(), supporting = "${ready.size}")
        }
        items(ready, key = { it.key }) { source ->
            SourceRow(source, provider(source.group), title, { play(source) },
                Modifier.animateItem().then(restorationFocus(source.key, { focus }, onFocus)))
        }
        // Releases the debrid service still has to fetch sit apart, after everything that starts now.
        if (downloads.isNotEmpty()) item(key = "downloads") {
            SectionHeader("May not start immediately", Modifier.padding(top = 12.dp).animateItem(), supporting = "${downloads.size}")
        }
        items(downloads, key = { it.key }) { source ->
            SourceRow(source, provider(source.group), title, { play(source) },
                Modifier.animateItem().then(restorationFocus(source.key, { focus }, onFocus)))
        }
        if (state.streamsLoading) items(if (ranked.isEmpty()) 3 else 1, key = { "loading-$it" }) { SourceRowSkeleton(Modifier.animateItem()) }
        // TV: the empty list's own column says why and holds the way on, centred, instead of a blank right half.
        if (television && empty != null) item(key = "empty") {
            EmptyState(empty.title, empty.message, Modifier.fillParentMaxHeight(.8f).wrapContentHeight().animateItem(),
                icon = KleerIcons.Extension) { emptyActions(empty) }
        }
        if (unavailable.isNotEmpty()) item(key = "unavailable") {
            val count = unavailable.size
            Row(Modifier.fillMaxWidth().padding(top = 8.dp).animateItem(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Default.Info, null, Modifier.size(18.dp), tint = CinemaColors.TextTertiary)
                CinemaText(if (count == 1) "1 addon unavailable" else "$count addons unavailable",
                    Modifier.weight(1f), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
                CinemaButton(if (unavailableOpen) "Hide unavailable sources" else "Show unavailable sources",
                    { unavailableOpen = !unavailableOpen; if (unavailableOpen) revealUnavailable++ },
                    Modifier.actionDescription(if (unavailableOpen) "Hide unavailable sources" else "Show unavailable sources"),
                    variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
            }
        }
        if (unavailableOpen) itemsIndexed(unavailable, key = { _, it -> "unavailable:${it.key}" }) { index, group ->
            // What "Show" revealed comes into view at once: it opened below the screen's edge, so nothing seemed to happen.
            val reveal = remember { BringIntoViewRequester() }
            if (index == 0) LaunchedEffect(revealUnavailable) {
                if (revealUnavailable == 0) return@LaunchedEffect
                withFrameNanos { }
                if (television) focus = "unavailable:${group.key}" else runCatching { reveal.bringIntoView() }
            }
            UnavailableGroup(provider(group), group, Modifier.animateItem().bringIntoViewRequester(reveal)
                .then(restorationFocus("unavailable:${group.key}", { focus }, onFocus)))
        }
    }
    Box(Modifier.fillMaxSize().background(CinemaColors.Canvas)
        // A press, not a release: the release of the key that opened this screen arrives here too.
        .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) entering = false; false }) {
        if (television) {
            // Two panes: the title holds still on the left over its art while the sources scroll on the right.
            DetailBackdrop(state.details?.background ?: state.details?.poster, title, false, null, 1f,
                Modifier.graphicsLayer { alpha = .7f })
            Row(Modifier.fillMaxSize().padding(start = hPad, end = hPad - 8.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                Column(Modifier.weight(.38f).fillMaxHeight().padding(top = 27.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    BackPill(backLabel, onBack, restorationFocus("back", { focus }, onFocus))
                    Spacer(Modifier.weight(1f))
                    CinemaText("Choose your source", style = CinemaStyle.TitleS, color = CinemaColors.Accent, semanticHeading = true)
                    state.details?.let { TitleBlock(it.name, it.logo) }
                        ?: CinemaText(title, style = CinemaStyle.Headline, maxLines = 2)
                    episode?.let { CinemaText(episodeLabel(it), style = CinemaStyle.TitleS, color = CinemaColors.TextSecondary, maxLines = 2) }
                    status()
                    if (ranked.isNotEmpty()) Box(Modifier.padding(top = 8.dp)) { refresh(false) }
                }
                // A lazy list keeps its place by the key of its first visible item. While sources load that item is a
                // placeholder, so when the sources arrived above it the list followed it to the bottom: the best match
                // was off screen and focus stayed on Back. The first sources to arrive put the list back at its top.
                var listed by remember(state.videoId) { mutableStateOf(ranked.isNotEmpty()) }
                if (listed != ranked.isNotEmpty()) SideEffect {
                    listed = ranked.isNotEmpty()
                    if (listed) sourceList.requestScrollToItem(0)
                }
                // The TV default pivots whatever takes focus to 30% from the top, which pushed the top of the best
                // match (its label and name) off the screen as soon as its button was focused.
                CompositionLocalProvider(LocalBringIntoViewSpec provides DetailScroll) {
                    LazyColumn(Modifier.weight(.62f).fillMaxHeight().onFocusChanged { listFocused = it.hasFocus }, state = sourceList,
                        contentPadding = PaddingValues(top = 27.dp, bottom = 40.dp, start = 8.dp, end = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) { sources() }
                }
            }
        } else {
            DetailBackdrop(state.details?.background ?: state.details?.poster, title, false, null, .6f,
                Modifier.graphicsLayer { alpha = .5f })
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = hPad, end = hPad, top = 12.dp, bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                pinnedHeader(false, key = "toolbar") {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val compact = maxWidth < 340.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            BackPill(if (compact) "Back" else backLabel, onBack,
                                restorationFocus("back", { focus }, onFocus).actionDescription(backLabel))
                            if (ranked.isNotEmpty()) refresh(compact)
                        }
                    }
                }
                item(key = "heading") {
                    Column(Modifier.padding(top = 8.dp).animateItem(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CinemaText("Choose your source", style = CinemaStyle.Headline, semanticHeading = true)
                        if (title.isNotEmpty()) CinemaText(title, style = CinemaStyle.TitleM, color = CinemaColors.TextSecondary, maxLines = 2)
                        episode?.let { CinemaText(episodeLabel(it), style = CinemaStyle.BodyM, color = CinemaColors.TextTertiary, maxLines = 2) }
                        status()
                    }
                }
                if (empty != null) item(key = "empty") {
                    EmptyState(empty.title, empty.message, Modifier.animateItem(), icon = KleerIcons.Extension) { emptyActions(empty) }
                }
                sources()
            }
        }
    }
}

/** A quiet card for an addon that returned nothing playable: its name, then one calm line per entry saying why. */
@Composable private fun UnavailableGroup(name: String, group: StreamGroup, modifier: Modifier = Modifier) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().focusTrail().onFocusChanged { focused = it.isFocused }.focusable()
        .background(CinemaColors.Surface1.copy(alpha = .8f), CinemaShapes.M)
        .border(if (focused) 2.dp else 1.dp, if (focused) CinemaColors.Accent else CinemaColors.Outline, CinemaShapes.M)
        .padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Info, null, Modifier.size(16.dp), tint = CinemaColors.TextTertiary)
            CinemaText(name, style = CinemaStyle.TitleS, color = CinemaColors.TextSecondary, maxLines = 1)
        }
        group.error?.let { CinemaText(it.message, Modifier.browseStatus(), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary) }
        if (group.error == null && group.streams.isEmpty()) CinemaText("No sources for this title.",
            style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
        group.streams.forEach { stream ->
            val display = describeStream(stream)
            Column(Modifier.padding(start = 24.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                CinemaText(display.title, style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary, maxLines = 2)
                if (display.description.isNotBlank()) CinemaText(display.description, style = CinemaStyle.BodyS,
                    color = CinemaColors.TextTertiary, maxLines = 2)
                CinemaText(display.kind, style = CinemaStyle.Caption, color = CinemaColors.TextTertiary)
            }
        }
    }
}

/** Why a finished source list is empty, and which ways on make sense. */
internal data class EmptySources(val title: String, val message: String, val canRetry: Boolean, val offerAddon: Boolean)

internal fun emptySources(groups: List<StreamGroup>, provider: (StreamGroup) -> String): EmptySources {
    fun names(of: List<StreamGroup>) = of.map(provider).distinct().let { list ->
        if (list.size <= 2) list.joinToString(" and ") else list.dropLast(1).joinToString(", ") + " and " + list.last()
    }
    val failed = groups.filter { it.error != null }
    val answered = groups.filter { it.error == null }
    return when {
        groups.isEmpty() -> EmptySources("No source addons for this title",
            "None of your addons offers sources for it. Add a source addon to find some.", canRetry = false, offerAddon = true)
        answered.isEmpty() -> EmptySources("Sources didn’t respond",
            if (failed.size == 1) "One addon couldn’t connect. Try again in a moment."
            else "${failed.size} addons couldn’t connect. Try again in a moment.",
            canRetry = true, offerAddon = false)
        failed.isNotEmpty() -> EmptySources("No playable sources yet",
            "${names(answered)} found nothing playable, and ${names(failed)} couldn't be reached. Try again in a moment.",
            canRetry = true, offerAddon = true)
        else -> EmptySources("No playable sources",
            "${names(answered)} found nothing playable for this title. Try again later, or add another source addon.",
            canRetry = true, offerAddon = true)
    }
}

internal fun Modifier.actionDescription(label: String) = semantics { contentDescription = SafeDiagnostics.displayText(label) }
internal fun Modifier.browseStatus() = semantics { liveRegion = LiveRegionMode.Polite }
fun prioritizeStreamGroups(groups: List<StreamGroup>): List<StreamGroup> =
    groups.filter { group -> group.streams.any { describeStream(it).playable } } +
        groups.filterNot { group -> group.streams.any { describeStream(it).playable } }

/**
 * [title] and [description] keep their historical meaning (the addon's own name and detail text); [headline] is the
 * clearer release name for display and [quality] holds parsed resolution, HDR, size and seeder signals.
 */
data class StreamDisplay(val title: String, val description: String, val kind: String, val playable: Boolean,
    val headline: String = title, val quality: StreamQuality = StreamQuality(),
    /** The file or release name, when it is not already the headline. */
    val release: String? = null)

/** Comet and its relatives put the file name on a line of its own behind a page emoji. */
private val fileLinePattern = Regex("""^\s*📄\s*(.+?)\s*$""", RegexOption.MULTILINE)

private fun meaningfulLine(text: String): String? = text.lines().map { it.trim() }
    .firstOrNull { line -> line.isNotEmpty() && (line.first().isLetterOrDigit() || line.first() in "[(") }

private val statusNamePattern = Regex("(?:^|.*[\\s:_-])status(?: video)?$", RegexOption.IGNORE_CASE)

/**
 * Parsed displays by stream payload. The core hands over fresh descriptor objects on every state change while
 * sources load, and the picker, ranking and quick play each describe every stream; parsing hundreds of release
 * names with a dozen patterns each, several times per update on the main thread, made the source list stutter.
 */
private val streamDisplays = object : LinkedHashMap<JsonObject, StreamDisplay>(256, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<JsonObject, StreamDisplay>?) = size > 2048
}

fun describeStream(stream: StreamDescriptor): StreamDisplay {
    synchronized(streamDisplays) { streamDisplays[stream.payload] }?.let { return it }
    return parseStreamDisplay(stream).also { synchronized(streamDisplays) { streamDisplays[stream.payload] = it } }
}

private fun parseStreamDisplay(stream: StreamDescriptor): StreamDisplay {
    fun field(key: String) = (stream.payload[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val name = field("name").ifBlank { "Source" }
    val description = field("description").ifBlank { field("title") }
    val status = statusNamePattern.matches(name.trim())
    val source = classifyStream(stream)
    val kind = if (status) "Status message from the addon" else when (source) {
        PlaybackSourceKind.TORRENT -> "Torrent"
        PlaybackSourceKind.DIRECT -> "Direct video"
        PlaybackSourceKind.USENET -> "Usenet isn't supported"
        PlaybackSourceKind.EXTERNAL -> "Unsupported source type"
        PlaybackSourceKind.NOTICE -> "Addon notice"
    }
    val nameLines = name.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val release = meaningfulLine(field("description")) ?: meaningfulLine(field("title"))
    // Providers like "Torrentio\n4k HDR" put the provider and quality in the name and the release in the description.
    val headline = if (nameLines.size > 1 || name == "Source") release ?: nameLines.joinToString(" ") else name.trim()
    val filename = ((stream.payload["behaviorHints"] as? JsonObject)?.get("filename") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val quality = parseStreamQuality(listOf(field("name"), field("description"), field("title"), filename).joinToString("\n"))
    val named = (fileLinePattern.find(description)?.groupValues?.get(1) ?: filename.ifBlank { null } ?: release)
        ?.let(SafeDiagnostics::displayText)?.trim()?.takeIf { it.isNotEmpty() && it != headline }
    return StreamDisplay(name, description, kind,
        !status && source in setOf(PlaybackSourceKind.DIRECT, PlaybackSourceKind.TORRENT), headline, quality, named)
}
