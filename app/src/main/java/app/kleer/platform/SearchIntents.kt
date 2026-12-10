package app.kleer.platform

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Something asked of Kleer from outside the app: the TV's own search, or the remote's microphone. */
sealed interface PlatformRequest {
    /** A result chosen in the TV's search: that title's page. */
    data class OpenTitle(val type: String, val id: String) : PlatformRequest
    /** "Search for X on Kleer": Kleer's Search with X typed and its results showing. */
    data class Search(val query: String) : PlatformRequest
    /** "Play X on Kleer": the page of the title that best matches X; nothing starts playing by itself. */
    data class PlayBest(val query: String) : PlatformRequest
}

object SearchIntents {
    /** `com.google.android.gms.actions.SEARCH_ACTION`: the Google app's "search for X on <app>". */
    const val GMS_SEARCH_ACTION = "com.google.android.gms.actions.SEARCH_ACTION"
    /** The scheme of a search result's link back into Kleer: kleer://title/<type>/<id>. */
    const val SCHEME = "kleer"
    const val TITLE_HOST = "title"
    private const val MAX_QUERY = 200
    private val IDS = Regex("[A-Za-z0-9:._-]{1,256}")

    fun titleUri(type: String, id: String): String = "$SCHEME://$TITLE_HOST/$type/${Uri.encode(id, ":")}"

    fun read(intent: Intent?): PlatformRequest? {
        intent ?: return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> readTitle(intent.data)
            Intent.ACTION_SEARCH, GMS_SEARCH_ACTION -> query(intent)?.let { PlatformRequest.Search(it) }
                // A suggestion picked without the VIEW action still carries its link as data.
                ?: readTitle(intent.data)
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> (query(intent)
                ?: intent.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE)?.let(::clean))?.let { PlatformRequest.PlayBest(it) }
            else -> null
        }
    }

    /**
     * kleer://title/movie/tt0133093, or the same with "type:id" as one segment (how the search framework joins
     * a suggestion's link and its id).
     */
    fun readTitle(uri: Uri?): PlatformRequest.OpenTitle? {
        if (uri == null || uri.scheme != SCHEME || uri.host != TITLE_HOST) return null
        val segments = uri.pathSegments.orEmpty()
        val (type, id) = when (segments.size) {
            1 -> segments[0].substringBefore(':', "") to segments[0].substringAfter(':', "")
            2 -> segments[0] to segments[1]
            else -> return null
        }
        if (type != "movie" && type != "series" || !IDS.matches(id)) return null
        return PlatformRequest.OpenTitle(type, id)
    }

    private fun query(intent: Intent): String? = runCatching { intent.getStringExtra(SearchManager.QUERY) }.getOrNull()?.let(::clean)

    private fun clean(text: String): String? = text.replace(Regex("\\s+"), " ").trim().take(MAX_QUERY).trim().takeIf { it.isNotEmpty() }
}

/**
 * Hands a [PlatformRequest] from [PlatformEntryActivity] to the shell, which takes it once it is showing (after a cold
 * start, once the library has opened). Process-wide like the TV sign-in link: the entry activity and the shell run in
 * the same process, a moment apart.
 */
object PlatformInbox {
    class Pending(val request: PlatformRequest, val serial: Long)
    private var serial = 0L
    private val mutable = MutableStateFlow<Pending?>(null)
    val pending: StateFlow<Pending?> get() = mutable

    @Synchronized fun post(request: PlatformRequest) { mutable.value = Pending(request, ++serial) }

    /** Takes [taken] if it is still the newest request. */
    fun consume(taken: Pending) { mutable.compareAndSet(taken, null) }
}
