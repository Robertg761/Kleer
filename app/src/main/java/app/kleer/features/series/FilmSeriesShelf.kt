package app.kleer.features.series

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import app.kleer.features.FeatureEnv
import app.kleer.features.FeatureShelf
import app.kleer.features.ShelfCard
import app.kleer.features.TitleShelf
import app.kleer.features.TitleTarget
import app.kleer.features.keys.Service
import app.kleer.features.kids.KidsGate
import app.kleer.features.keys.serviceKeys
import app.kleer.features.ratings.TitleFacts

/**
 * "The Dark Knight Collection": the rest of a film's series, in watching order, on its page. Films only, and only with
 * a usable TMDB key: otherwise nothing is drawn and nothing is asked.
 */
internal object FilmSeriesShelf : TitleShelf {
    override val key = "film-series"

    @Composable override fun shelf(target: TitleTarget, env: FeatureEnv): FeatureShelf? {
        val media = target.media
        if (media.type != "movie") return null
        val imdb = TitleFacts.imdbId(media.id) ?: return null
        val keys = env.serviceKeys
        val usable by remember(keys) { keys.state(Service.Tmdb) }.collectAsState()
        if (usable?.usable != true) return null
        val answer = remember(imdb) { mutableStateOf(FilmSeries.peek(imdb)) }
        LaunchedEffect(imdb) { if (answer.value == null) answer.value = FilmSeries.lookup(imdb, keys) }
        val found = answer.value ?: return null
        // A kids profile sees only the films of the series it may open (their certifications are asked for here).
        var lookups by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { KidsGate.lookupChanges.collect { lookups++ } }
        LaunchedEffect(found) { KidsGate.want(found.films.mapNotNull { it.imdbId }.map { "movie" to it }) }
        return remember(found, media.id, lookups) { shelfOf(found, imdb, media.id) { id -> KidsGate.shows("movie", id) }.takeIf { it.cards.size > 1 } }
    }

    /**
     * The row for [answer] on the page of [currentImdb]; the page's own id is kept for its card. [shows]: whether another
     * film of the series may show in the profile watching now (the page's own film always does).
     */
    internal fun shelfOf(answer: FilmSeriesAnswer, currentImdb: String, pageId: String, shows: (String) -> Boolean = { true }) = FeatureShelf(key, answer.name,
        answer.films.filter { it.imdbId == currentImdb || shows(it.imdbId!!) }.map { part ->
            val id = part.imdbId!!
            val current = id == currentImdb
            ShelfCard("movie", if (current) pageId else id, part.title, posterFor(id), part.year?.toString(), current)
        })

    /** The metadata addon's (Cinemeta's) poster by IMDb id, the same picture Kleer shows for the film elsewhere. */
    internal fun posterFor(imdb: String) = "https://images.metahub.space/poster/medium/$imdb/img"
}
