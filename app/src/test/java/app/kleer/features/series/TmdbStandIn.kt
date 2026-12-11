package app.kleer.features.series

import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceHttp
import java.util.concurrent.CopyOnWriteArrayList

fun tmdbFixture(name: String): String =
    requireNotNull(TmdbStandIn::class.java.getResource("/tmdb/$name")) { name }.readText()

/**
 * TMDB as documented, for The Dark Knight (tt0468569, collection 263) and Fight Club (tt0137523, no collection).
 * [asked] holds each URL without its key; [headers] each request's headers.
 */
internal class TmdbStandIn : ServiceHttp {
    val asked = CopyOnWriteArrayList<String>()
    val headers = CopyOnWriteArrayList<Map<String, String>>()
    @Volatile var status: Int? = null
    @Volatile var gate: (suspend () -> Unit)? = null

    override suspend fun get(url: String, headers: Map<String, String>): ServiceAnswer {
        val path = url.removePrefix("https://api.themoviedb.org/3").replace(Regex("[?&]api_key=[^&]*"), "")
        asked += path; this.headers += headers
        gate?.invoke()
        status?.let { return ServiceAnswer(it, "{\"status_code\":7}", retryAfterSeconds = 30) }
        val body = when (path.substringBefore('?')) {
            "/find/tt0468569", "/find/tt0372784", "/find/tt1345836" -> "find-dark-knight.json"
            "/find/tt0137523" -> return ServiceAnswer(200, "{\"movie_results\":[{\"id\":550,\"title\":\"Fight Club\"}]}")
            "/movie/155" -> "movie-dark-knight.json"
            "/movie/550" -> "movie-no-collection.json"
            "/collection/263" -> "collection-dark-knight.json"
            "/movie/272/external_ids" -> "external-ids-272.json"
            "/movie/49026/external_ids" -> "external-ids-49026.json"
            else -> return ServiceAnswer(404, "{\"status_code\":34}")
        }
        return ServiceAnswer(200, tmdbFixture(body))
    }
}
