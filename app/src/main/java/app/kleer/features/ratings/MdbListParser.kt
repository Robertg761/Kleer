package app.kleer.features.ratings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Scores for one title. IMDb is out of 10 (one decimal); the others are out of 100 (Rotten Tomatoes as a percent).
 * Null where the source has none.
 */
data class Ratings(val imdb: Float? = null, val tomatoes: Int? = null, val audience: Int? = null, val metacritic: Int? = null) {
    val isEmpty: Boolean get() = imdb == null && tomatoes == null && audience == null && metacritic == null
}

/** What MDBList knows about one title that Kleer keeps: its scores, its age certification ("PG-13", "TV-MA"), its year. */
data class TitleFactsEntry(
    val ratings: Ratings,
    /** The certification as the service gives it (for US titles the MPA or TV rating), or null. */
    val certification: String?,
    /** MDBList's suggested minimum age, or null. */
    val ageRating: Int?,
    val year: Int?,
)

/**
 * Reads MDBList's media info answer (`GET /{provider}/{type}/{id}`). Defensive: any field may be missing, null, a string
 * or on another scale; unknown sources are ignored; an answer that is not a title object reads as null.
 */
internal object MdbListParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(body: String): TitleFactsEntry? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        if (root["error"] != null && root["ratings"] == null && root["title"] == null) return null
        val ratings = (root["ratings"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        fun of(vararg sources: String) = ratings.firstOrNull { item ->
            val name = item.text("source")?.lowercase() ?: return@firstOrNull false
            name in sources && (item.number("value") != null || item.number("score") != null)
        }
        val imdb = of("imdb")?.let { item ->
            val value = item.number("value")
            when {
                value != null && value > 0 && value <= 10 -> value
                value != null && value > 10 && value <= 100 -> value / 10
                else -> item.number("score")?.takeIf { it > 0 && it <= 100 }?.div(10)
            }
        }?.let { Math.round(it * 10) / 10f }
        return TitleFactsEntry(
            ratings = Ratings(
                imdb = imdb,
                tomatoes = of("tomatoes", "tomatometer")?.percent(),
                audience = of("popcorn", "tomatoesaudience", "rtaudience", "audience")?.percent(),
                metacritic = of("metacritic")?.percent(),
            ),
            certification = root.text("certification")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 16 },
            ageRating = root.number("age_rating")?.toInt()?.takeIf { it in 0..21 },
            year = root.number("year")?.toInt()?.takeIf { it in 1870..2200 },
        )
    }

    /** A 0 to 100 score: `score` first (MDBList's normalised one), else `value` (on 10 when it is at most 10). */
    private fun JsonObject.percent(): Int? {
        val score = number("score")
        val value = number("value")
        val result = when {
            score != null && score in 0.0..100.0 -> score
            value != null && value in 0.0..10.0 && value % 1.0 != 0.0 -> value * 10
            value != null && value in 0.0..100.0 -> value
            else -> null
        } ?: return null
        return Math.round(result).toInt()
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private fun JsonObject.number(name: String): Double? {
        val primitive = this[name] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return (primitive.doubleOrNull ?: primitive.intOrNull?.toDouble()
            ?: primitive.contentOrNull?.trim()?.removeSuffix("%")?.toDoubleOrNull())?.takeIf { !it.isNaN() }
    }
}
