package app.kleer.features.ratings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import app.kleer.features.FeatureEnv
import app.kleer.features.TitleFactLine
import app.kleer.features.TitleTarget
import app.kleer.features.keys.Service
import app.kleer.features.keys.serviceKeys
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import java.util.Locale

/** What the scores line says, part by part: ("Rotten Tomatoes", "97%"). IMDb is left out when the page already shows it. */
internal fun ratingParts(ratings: Ratings, imdbShown: Boolean): List<Pair<String, String>> = buildList {
    if (!imdbShown) ratings.imdb?.let { add("IMDb" to String.format(Locale.US, "%.1f", it)) }
    ratings.tomatoes?.let { add("Rotten Tomatoes" to "$it%") }
    ratings.audience?.let { add("Audience" to "$it%") }
    ratings.metacritic?.let { add("Metacritic" to "$it") }
}

internal fun ratingsText(parts: List<Pair<String, String>>) = parts.joinToString("  ·  ") { (label, value) -> "$label $value" }

internal fun ratingsSpoken(parts: List<Pair<String, String>>) = parts.joinToString(", ") { (label, value) ->
    val name = if (label == "Rotten Tomatoes") "Rotten Tomatoes critics" else if (label == "Audience") "Rotten Tomatoes audience" else label
    "$name ${value.replace("%", " percent")}"
}

private sealed interface Shown {
    data object Waiting : Shown
    class Ready(val entry: TitleFactsEntry?) : Shown
}

/**
 * Feature 9: IMDb, Rotten Tomatoes and Metacritic scores under a title's metadata line, from MDBList with the viewer's
 * key. Without a usable key it draws nothing at all (the page is as it was). With one it holds one line of the page's
 * caption type while the answer comes (a cached answer is there at once), so the buttons below never move; if no
 * score comes, the held line stays empty for this visit rather than closing under the remote's focus.
 */
internal object RatingsLine : TitleFactLine {
    override val key = "ratings"

    @Composable override fun Content(target: TitleTarget, env: FeatureEnv) {
        val keys = env.serviceKeys
        val state by keys.state(Service.MdbList).collectAsState()
        if (state?.usable != true) return
        val media = target.media
        if (TitleFacts.imdbId(media.id) == null) return
        val memory = remember(media.type, media.id) { TitleFacts.peek(media.type, media.id) }
        val shown by produceState<Shown>(memory?.let { Shown.Ready(it.entry) } ?: Shown.Waiting, media.type, media.id) {
            if (value is Shown.Ready && memory != null && TitleFacts.isFresh(memory)) return@produceState
            val entry = runCatching { TitleFacts.lookup(media.type, media.id, keys) }.getOrNull()
            value = Shown.Ready(entry)
        }
        val parts = (shown as? Shown.Ready)?.entry?.let { ratingParts(it.ratings, imdbShown = media.rating != null) }.orEmpty()
        when {
            parts.isNotEmpty() -> CinemaText(ratingsText(parts),
                Modifier.clearAndSetSemantics { contentDescription = ratingsSpoken(parts) },
                style = CinemaStyle.LabelM, color = CinemaColors.TextSecondary, tabular = true)
            // Held: one line of the same type, empty, so nothing below moves when the scores arrive (or don't).
            shown is Shown.Waiting || memory == null -> CinemaText(" ", Modifier.clearAndSetSemantics { },
                style = CinemaStyle.LabelM, maxLines = 1)
        }
    }
}
