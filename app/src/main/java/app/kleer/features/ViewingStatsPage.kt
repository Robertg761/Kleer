package app.kleer.features

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kleer.account.AccountRuntime
import app.kleer.playback.PlaybackPhase
import app.kleer.settings.GuestProfileId
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaShapes
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.KleerIcons
import app.kleer.ui.LocalTelevision
import app.kleer.ui.PosterCard
import app.kleer.ui.SettingsCard
import app.kleer.ui.rememberFocusOnAppear
import app.kleer.ui.restorationFocus
import app.kleer.ui.tvReadingStop
import app.kleer.ui.typedIdKey
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val ViewingStatsPaneId = "viewing-stats"

/** Where the page reads from: the app's log and genre cache, or a test's. */
internal object ViewingStatsSources {
    @Volatile var today: () -> LocalDate = { LocalDate.now() }
    @Volatile var zone: () -> ZoneId = { ZoneId.systemDefault() }
}

/** Settings: "Viewing stats" for the profile watching now, in the account lane's card. */
internal object ViewingStatsSettings : SettingsSlot {
    override val id = "viewing-stats"
    @Composable override fun Content(env: SettingsSlotEnv) {
        val name = profileName(env)
        SettingsCard("Your viewing") {
            CinemaListRow("Viewing stats", env.opener(ViewingStatsPaneId),
                supporting = if (name == null) "Hours watched, top genres and your year" else "$name's hours watched, top genres and year",
                icon = KleerIcons.Movie, onClick = { env.openPane(ViewingStatsPaneId) })
        }
    }
}

@Composable private fun profileName(env: FeatureEnv): String? {
    val id = env.rememberProfileId()
    val profiles by remember(env.core) { AccountRuntime.sync(env.core).profiles }.collectAsState()
    return if (id == GuestProfileId) null else profiles.profiles.firstOrNull { it.id == id }?.name
}

/** The page: totals first (worked out off the main thread), genres as they settle. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal object ViewingStatsPage : FeaturePane {
    override val id = ViewingStatsPaneId
    @Composable override fun Content(env: FeaturePaneEnv) {
        val context = LocalContext.current
        val profile = env.rememberProfileId()
        val name = profileName(env)
        val library by env.core.state.collectAsState()
        val entries = library.library
        var totals by remember(profile) { mutableStateOf<ViewingTotals?>(null) }
        var known by remember(profile) { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
        LaunchedEffect(profile, entries) {
            totals = withContext(Dispatchers.IO) {
                val log = ViewingLog.get(context)
                val today = ViewingStatsSources.today()
                ViewingStatsMath.totals(entries, log.entries(profile), log.since(today.toEpochDay().toInt()), today, topCount = 40)
            }
        }
        val genreTitles = totals?.genreTitles
        LaunchedEffect(profile, genreTitles) {
            val titles = genreTitles ?: return@LaunchedEffect
            val cache = GenreCache.get(context)
            withContext(Dispatchers.IO) {
                known = cache.known()
                cache.resolve(titles.map { it.type to it.id }, { env.playback.state.value.phase == PlaybackPhase.IDLE }) { known = it }
            }
        }
        val tv = LocalTelevision.current
        var focus by rememberSaveable { mutableStateOf("summary") }
        FeaturePaneScaffold("Viewing stats", env, subtitle = name?.let { "Watching as $it" } ?: "On this device",
            state = rememberLazyListState()) {
            val t = totals
            if (t == null) {
                item(key = "loading") { CinemaText("Counting…", muted = true, style = CinemaStyle.BodyL) }
                return@FeaturePaneScaffold
            }
            if (t.empty) {
                item(key = "empty") {
                    Box(Modifier.widthIn(max = 640.dp).fillMaxWidth().then(rememberFocusOnAppear(tv)).tvReadingStop().semantics(mergeDescendants = true) { }) {
                        StatCard("Nothing watched yet") {
                            CinemaText("Start something and your hours, genres and year show up here.", muted = true, style = CinemaStyle.BodyL)
                        }
                    }
                }
                return@FeaturePaneScaffold
            }
            item(key = "summary") {
                Box(Modifier.widthIn(max = 640.dp).fillMaxWidth().then(rememberFocusOnAppear(tv && focus == "summary"))
                    .then(restorationFocus("summary", { focus }) { focus = it }).tvReadingStop().semantics(mergeDescendants = true) { }) {
                    StatCard("Time watched") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Figure(ViewingStatsMath.loggedLabel(t), ViewingStatsMath.words(t.logged), Modifier.weight(1f))
                            Figure(ViewingStatsMath.monthLabel(t), ViewingStatsMath.words(t.thisMonth), Modifier.weight(1f))
                            Figure(ViewingStatsMath.yearLabel(t), ViewingStatsMath.words(t.thisYear), Modifier.weight(1f))
                        }
                        if (t.filmMs + t.seriesMs > 0) {
                            CinemaText("Films ${ViewingStatsMath.words(t.filmMs)} · Series ${ViewingStatsMath.words(t.seriesMs)}",
                                muted = true, style = CinemaStyle.BodyM)
                            Bar((t.filmMs.toFloat() / (t.filmMs + t.seriesMs)).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            item(key = "finished") {
                Box(Modifier.widthIn(max = 640.dp).fillMaxWidth().then(restorationFocus("finished", { focus }) { focus = it }).tvReadingStop().semantics(mergeDescendants = true) { }) {
                    StatCard("Finished") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Figure("Films", t.filmsFinished.toString(), Modifier.weight(1f))
                            Figure("Episodes", t.episodesFinished.toString(), Modifier.weight(1f))
                        }
                    }
                }
            }
            val genres = ViewingStatsMath.genres(t.genreTitles, known)
            if (genres.isNotEmpty()) item(key = "genres") {
                Box(Modifier.widthIn(max = 640.dp).fillMaxWidth().then(restorationFocus("genres", { focus }) { focus = it }).tvReadingStop().semantics(mergeDescendants = true) { }) {
                    StatCard("Top genres") {
                        genres.forEach { g ->
                            // A share only: the weight behind it is an estimate until the log has a month of data.
                            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = g.name },
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                CinemaText(g.name, style = CinemaStyle.BodyL)
                                Bar(g.share)
                            }
                        }
                    }
                }
            }
            if (t.topTitles.isNotEmpty()) item(key = "top") {
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaText("MOST WATCHED", Modifier.padding(start = 4.dp), style = CinemaStyle.LabelS, color = CinemaColors.TextTertiary, semanticHeading = true)
                    // As More like this on a title page: on a TV the row is one focus group entered at the poster last
                    // focused in it, else its first, so Down from the card above lands in the row and not past it.
                    val first = remember { FocusRequester() }
                    val last = remember { arrayOfNulls<FocusRequester>(1) }
                    val firstComposed = remember { booleanArrayOf(false) }
                    val titles = remember(t.topTitles) { t.topTitles.distinctBy { it.type to it.id }.take(10) }
                    LazyRow((if (tv) Modifier.focusProperties { enter = { last[0] ?: if (firstComposed[0]) first else FocusRequester.Default } }.focusGroup() else Modifier),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 2.dp)) {
                        itemsIndexed(titles, key = { _, it -> typedIdKey(it.type, it.id) }) { index, title ->
                            val own = remember { FocusRequester() }
                            DisposableEffect(own, index) {
                                if (index == 0) firstComposed[0] = true
                                onDispose { if (last[0] === own) last[0] = null; if (index == 0) firstComposed[0] = false }
                            }
                            PosterCard(title.name, title.poster, { env.openTitle(title.type, title.id) },
                                (if (tv) Modifier.focusRequester(own).then(if (index == 0) Modifier.focusRequester(first) else Modifier)
                                    .onFocusChanged { if (it.isFocused) last[0] = own } else Modifier)
                                    .then(restorationFocus("title:${typedIdKey(title.type, title.id)}", { focus }) { focus = it }),
                                caption = title.caption, showTitle = true)
                        }
                    }
                }
            }
            if (!t.review.empty || t.review.partial) item(key = "year") {
                val r = t.review
                Box(Modifier.widthIn(max = 640.dp).fillMaxWidth().then(restorationFocus("year", { focus }) { focus = it }).tvReadingStop().semantics(mergeDescendants = true) { }) {
                    StatCard("Your ${r.year}") {
                        r.busiestMonth?.let { (month, ms) ->
                            Line("Busiest month", "${java.time.Month.of(month).getDisplayName(TextStyle.FULL, Locale.getDefault())} · ${ViewingStatsMath.words(ms)}")
                        }
                        r.longestDay?.let { (day, ms) -> Line("Longest day", "${day.format(DayFormat)} · ${ViewingStatsMath.words(ms)}") }
                        r.topSeries?.let { Line("Most watched series", "${it.name} · ${ViewingStatsMath.words(it.weight)}") }
                        r.firstTitle?.let { (day, title) -> Line("First of the year", "${title.name} · ${day.format(DayFormat)}") }
                        // The log began this year: say so rather than hide the year.
                        if (r.partial) CinemaText(YearFillsIn, muted = true, style = CinemaStyle.BodyM)
                    }
                }
            }
            item(key = "note") {
                Box(Modifier.widthIn(max = 640.dp).fillMaxWidth().then(restorationFocus("note", { focus }) { focus = it }).tvReadingStop().semantics(mergeDescendants = true) { }) {
                    CinemaText(ViewingStatsMath.note(t), Modifier.padding(horizontal = 4.dp), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
                }
            }
        }
    }
}

private val DayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

internal const val YearFillsIn = "Your year fills in as you watch."

@Composable private fun StatCard(title: String, content: @Composable () -> Unit) {
    SettingsCard(title) { Column(Modifier.padding(if (LocalTelevision.current) 4.dp else 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() } }
}

private val UnitSpace = Regex("(\\d) (h|min)\\b")

@Composable private fun Figure(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // A narrow phone column may wrap "About 47 h"; never between the number and its unit.
        CinemaText(value.replace(UnitSpace, "$1\u00A0$2"), style = CinemaStyle.TitleL, tabular = true)
        CinemaText(label, muted = true, style = CinemaStyle.BodyS)
    }
}

@Composable private fun Line(label: String, value: String) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
        CinemaText(label, Modifier.weight(1f), muted = true, style = CinemaStyle.BodyM)
        CinemaText(value, Modifier.weight(1.4f), style = CinemaStyle.BodyL, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

@Composable private fun Bar(fraction: Float) {
    Box(Modifier.fillMaxWidth().height(8.dp).clip(CinemaShapes.Pill).background(CinemaColors.Surface3)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).height(8.dp).clip(CinemaShapes.Pill).background(CinemaColors.Accent))
    }
}

