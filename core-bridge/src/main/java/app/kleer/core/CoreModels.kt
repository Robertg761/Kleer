package app.kleer.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** UI identities never contain transport credentials. Raw payloads are for transport consumers only. */
class StreamDescriptor(val addonKey: String, val payload: JsonObject) {
    override fun toString() = "StreamDescriptor([private])"
}
class SelectedStream internal constructor(val type: String, val videoId: String, val stream: StreamDescriptor,
    val resumeMs: Long, val metaId: String?, val importedMedia: ImportedMedia?) {
    constructor(type: String, videoId: String, stream: StreamDescriptor, resumeMs: Long, metaId: String? = null)
        : this(type, videoId, stream, resumeMs, metaId, null)
    fun withResume(positionMs: Long) = SelectedStream(type, videoId, stream, positionMs.coerceAtLeast(0), metaId, importedMedia)
    override fun toString() = "SelectedStream([private])"
}

sealed class CoreCommand {
    final override fun toString(): String = "CoreCommand(${javaClass.simpleName})"
    class InstallAddon(val manifestUrl: String) : CoreCommand()
    class InstallPreview(val preview: AddonPreview) : CoreCommand()
    class RemoveAddon(val addonKey: String) : CoreCommand()
    class SetAddonEnabled(val addonKey: String, val enabled: Boolean) : CoreCommand()
    class SetAddonLabel(val addonKey: String, val label: String) : CoreCommand()
    class ReorderAddons(val addonKeys: List<String>) : CoreCommand()
    class LoadCatalog(val addonKey: String? = null, val type: String? = null,
        val catalogId: String? = null, val extras: Map<String, String> = emptyMap(),
        val nextPage: Boolean = false, val forceReload: Boolean = false,
        val extraSelections: Map<String, List<String>> = emptyMap()) : CoreCommand()
    class RetryCatalog(val rowKey: String) : CoreCommand()
    class Search(val query: String, val type: String? = null, val forceReload: Boolean = false) : CoreCommand()
    class LoadDetails(val type: String, val id: String, val forceReload: Boolean = false) : CoreCommand()
    class LoadStreams(val type: String, val metaId: String, val videoId: String, val forceReload: Boolean = false) : CoreCommand()
    class SetLibraryMembership(val type: String, val id: String, val inLibrary: Boolean) : CoreCommand()
    /** Clear the resume position only; callers must first stop playback of this title. */
    class ClearProgress(val type: String, val id: String) : CoreCommand()
    class SetWatched(val type: String, val id: String, val watched: Boolean, val videoId: String? = null) : CoreCommand()
    class StartPlayback(val selection: SelectedStream, val metaId: String) : CoreCommand()
    class SetVideoParameters(val videoHash: String? = null, val videoSize: Long? = null, val filename: String? = null) : CoreCommand()
    class ReportPlayback(val positionMs: Long, val durationMs: Long, val paused: Boolean = false,
        val seek: Boolean = false, val ended: Boolean = false) : CoreCommand()
    data object RetryLibraryPersistence : CoreCommand()
    data object RetryProfilePersistence : CoreCommand()
    data object StopPlayback : CoreCommand()
}

/** A synchronous command-boundary outcome; asynchronous native effects are reported separately. */
sealed interface CoreCommandResult {
    data object Success : CoreCommandResult
    data class Failure(val error: CoreError) : CoreCommandResult
}

enum class CoreOperation { INSTALL, ADDONS, CATALOG, SEARCH, DETAILS, STREAMS, LIBRARY, PLAYBACK, STORAGE, RUNTIME }
enum class CoreErrorCategory { NETWORK, INVALID_RESPONSE, INVALID_INPUT, STORAGE, UNSUPPORTED, UNAVAILABLE, TIMEOUT, CANCELLED }
data class CoreError(val operation: CoreOperation, val requestKey: String, val category: CoreErrorCategory) {
    val message: String get() = when (category) {
        CoreErrorCategory.NETWORK -> "The addon could not be reached."
        CoreErrorCategory.INVALID_RESPONSE -> "The addon returned an unreadable response."
        CoreErrorCategory.INVALID_INPUT -> if (operation == CoreOperation.LIBRARY) "The saved title could not be updated. Try again." else "Check the requested item or addon address."
        CoreErrorCategory.STORAGE -> "Private storage is unavailable."
        CoreErrorCategory.UNSUPPORTED -> "This operation is not supported."
        CoreErrorCategory.UNAVAILABLE -> "The requested item is unavailable."
        CoreErrorCategory.TIMEOUT -> "The request took too long."
        CoreErrorCategory.CANCELLED -> "The request was cancelled."
    }
}
data class AddonExtra(val name: String, val required: Boolean = false, val options: List<String> = emptyList(),
    val optionsLimit: Int = 1) { override fun toString() = "AddonExtra([private])" }
data class AddonCatalog(val id: String, val type: String, val name: String,
    val extraNames: List<String> = emptyList(), val requiredExtras: List<String> = emptyList(),
    val extra: List<AddonExtra> = emptyList()) { override fun toString() = "AddonCatalog([private])" }
/** [logo] is the manifest's own artwork, HTTPS only; null when the addon declares none. */
data class AddonInfo(val key: String, val manifestId: String, val name: String, val types: List<String>,
    val catalogs: List<AddonCatalog>, val enabled: Boolean = true, val supportsConfiguration: Boolean = false,
    val localLabel: String? = null, val logo: String? = null) {
    val displayName: String get() = localLabel?.takeIf { it.isNotBlank() } ?: name
    override fun toString() = "AddonInfo([private])"
}
class MediaItem(val id: String, val type: String, val name: String, val poster: String? = null,
    val description: String? = null, val videos: List<VideoInfo> = emptyList(), internal val payload: JsonObject) {
    val summary: String get() = listOfNotNull(
        (payload["releaseInfo"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
        (payload["runtime"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
        rating?.let { "$it IMDb" }
    ).joinToString(" · ")
    val background: String? get() = (payload["background"] as? JsonPrimitive)?.contentOrNull
    /** Title treatment artwork (transparent PNG); shown in place of the plain title when it loads. */
    val logo: String? get() = (payload["logo"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val releaseInfo: String? get() = displayField("releaseInfo")
    val runtime: String? get() = displayField("runtime")
    /**
     * The native core re-serializes metadata: upstream `genres`, `cast`, `director` and `imdbRating` survive only as
     * `links` entries (categories Genres, Cast, Directors, imdb). Legacy top-level fields stay as a fallback for
     * payloads that never went through the core.
     */
    val rating: Float? get() = ((payload["imdbRating"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
        ?: linkNames("imdb").firstOrNull()?.toFloatOrNull())?.takeIf { it in 0f..10f && it > 0f }
    val alternateTitles: List<String> get() = (displayList("aliases") + displayList("alternativeTitles") +
        listOfNotNull(displayField("originalTitle"))).take(12)
    val genres: List<String> get() = linkNames("Genres").ifEmpty { displayList("genres").ifEmpty { displayList("genre") } }
    val cast: List<String> get() = linkNames("Cast").ifEmpty { displayList("cast") }
    val directors: List<String> get() = linkNames("Directors").ifEmpty { displayList("director") }
    val writers: List<String> get() = linkNames("Writers").ifEmpty { displayList("writer") }
    /** Production countries as one display string ("United States, United Kingdom"), when the addon supplies it. */
    val country: String? get() = displayField("country")
    /** Original release date (ISO-8601 text) when supplied. */
    val released: String? get() = (payload["released"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    /**
     * The title's trailers as YouTube video ids, in the addon's order (the core keeps legacy `trailers` of type Trailer
     * as `trailerStreams`). Only well-formed ids (11 letters, digits, `-` or `_`); empty when the addon gives none.
     */
    val trailers: List<TrailerInfo> get() = (payload["trailerStreams"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
        .mapNotNull { stream ->
            val id = (stream["ytId"] as? JsonPrimitive)?.contentOrNull?.takeIf { YouTubeId.matches(it) } ?: return@mapNotNull null
            val label = listOf("title", "name", "description").firstNotNullOfOrNull { key ->
                (stream[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let(SafeDiagnostics::displayText) }
            TrailerInfo(id, label)
        }.distinctBy { it.youTubeId }
    private fun linkNames(category: String): List<String> = (payload["links"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
        .filter { (it["category"] as? JsonPrimitive)?.contentOrNull.equals(category, ignoreCase = true) }
        .mapNotNull { (it["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        .map(SafeDiagnostics::displayText).distinct()
    private fun displayField(key: String): String? =
        (payload[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let(SafeDiagnostics::displayText)
    private fun displayList(key: String): List<String> = (payload[key] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        .map(SafeDiagnostics::displayText).distinct()
    override fun toString() = "MediaItem([private])"
}
/** One trailer of a title: a YouTube video id and the addon's label for it ("Trailer", "Teaser"), if any. */
data class TrailerInfo(val youTubeId: String, val label: String? = null)
private val YouTubeId = Regex("[A-Za-z0-9_-]{11}")
data class VideoInfo(val id: String, val title: String, val season: Int?, val episode: Int?, val released: String?,
    val thumbnail: String? = null, val overview: String? = null,
    /** True when the account's library marks this episode watched; only filled in for the open title. */
    val watched: Boolean = false) { override fun toString() = "VideoInfo([private])" }
data class CatalogRow(val key: String, val addonKey: String, val type: String, val catalogId: String,
    val name: String, val items: List<MediaItem>, val loading: Boolean, val error: CoreError? = null) { override fun toString() = "CatalogRow([private])" }
enum class StreamOrigin { FETCHED, EMBEDDED }
data class StreamGroup(val addonKey: String, val videoId: String, val type: String,
    val streams: List<StreamDescriptor>, val loading: Boolean, val error: CoreError? = null,
    val origin: StreamOrigin = StreamOrigin.FETCHED) {
    val key: String get() = "$addonKey:${origin.name}:" + opaqueKey("$type:$videoId")
    override fun toString() = "StreamGroup([private])"
}
data class LibraryEntry(val id: String, val type: String, val name: String, val poster: String?,
    val inLibrary: Boolean, val watched: Boolean, val videoId: String?, val positionMs: Long, val durationMs: Long,
    /** Epoch milliseconds of the last change (progress, watched, saved) and of creation; 0 when unknown. */
    val modifiedAt: Long = 0, val addedAt: Long = 0,
    /**
     * The synced viewing history of this title, copied as the core keeps it (nothing is parsed or decoded here: the
     * library is projected again on every progress push during playback):
     * - [lastWatched]: when it was last watched, the core's raw ISO time (null when never);
     * - [overallWatchedMs]: the core's overall time watched. Upstream adds a video's time again when the next video
     *   starts, so for a series it runs close to double; never show it as a fact;
     * - [timeWatchedMs]: the core's time watched of the current video;
     * - [timesWatched]: how many times a video of it was finished;
     * - [watchedField]: the core's raw Watched-marks bitfield; count it with [watchedVideoCount], off the main thread.
     */
    val lastWatched: String? = null, val overallWatchedMs: Long = 0, val timeWatchedMs: Long = 0, val timesWatched: Int = 0,
    val watchedField: String? = null) {
    // Watched is title history; a later episode or a repeat viewing can still have progress.
    // The native core clears/advances the offset when a video has finished.
    val canResume: Boolean get() = positionMs > 0 && (durationMs <= 0 || positionMs < durationMs)
    /**
     * False while the title waits at the start of a video nothing has been played of. The core parks a series at the
     * first millisecond of the episode that follows a finished one and keeps the finished episode's length, so
     * [durationMs] is not that episode's and there is no "time left" to speak of.
     */
    val begun: Boolean get() = positionMs > 1
    /** Length of the video [positionMs] is in; 0 when it is not known, which includes an episode not [begun]. */
    val currentDurationMs: Long get() = if (begun) durationMs.coerceAtLeast(0) else 0
    override fun toString() = "LibraryEntry([private])"
}
/**
 * The source a video was last started on, as the native core keeps it (encrypted, across restarts). [stream] is the
 * core's own copy of what the addon listed then: it carries what is needed to play the release again, not every field
 * of the original.
 */
class RememberedStream(val type: String, val metaId: String, val videoId: String, val stream: StreamDescriptor) {
    override fun toString() = "RememberedStream([private])"
}
class CoreSnapshot(val addons: List<AddonInfo> = emptyList(), val catalogRows: List<CatalogRow> = emptyList(),
    val searchRows: List<CatalogRow> = emptyList(), val details: MediaItem? = null,
    val streams: List<StreamGroup> = emptyList(), val library: List<LibraryEntry> = emptyList(),
    val errors: List<CoreError> = emptyList(), val loading: Boolean = false,
    val searchQuery: String? = null, val selectedMetaId: String? = null, val selectedVideoId: String? = null,
    val selectedCatalog: CatalogSelection? = null, val subtitles: List<AddonSubtitle> = emptyList(),
    val subtitlesLoading: Boolean = false, val subtitlesVideoId: String? = null,
    val detailsLoading: Boolean = false, val streamsLoading: Boolean = false,
    val searchLoading: Boolean = false, val catalogHasNextPage: Boolean = false,
    val rememberedStreams: List<RememberedStream> = emptyList()) {
    override fun toString() = "CoreSnapshot(addons=${addons.size}, rows=${catalogRows.size}, errors=${errors.size})"
}

/** A reviewed upstream descriptor. Transport data stays private to core-bridge. */
class AddonPreview internal constructor(val manifestId: String, val name: String, val description: String,
    val catalogs: List<AddonCatalog>, val supportsConfiguration: Boolean, val requiresConfiguration: Boolean,
    val types: List<String>, val resources: List<String>,
    internal val descriptor: JsonObject) {
    override fun toString() = "AddonPreview([private])"
}

data class CatalogSelection(val addonKey: String, val type: String, val catalogId: String,
    val extras: Map<String, String>, val extraSelections: Map<String, List<String>> = emptyMap()) {
    override fun toString() = "CatalogSelection([private])"
}

class AddonSubtitle(val addonKey: String, val id: String, val language: String, val url: String) {
    override fun toString() = "AddonSubtitle([private])"
}
