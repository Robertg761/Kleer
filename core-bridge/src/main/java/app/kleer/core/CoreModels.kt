package app.kleer.core

import kotlinx.serialization.json.JsonObject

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
    class ReorderAddons(val addonKeys: List<String>) : CoreCommand()
    class LoadCatalog(val addonKey: String? = null, val type: String? = null,
        val catalogId: String? = null, val extras: Map<String, String> = emptyMap(),
        val nextPage: Boolean = false, val forceReload: Boolean = false) : CoreCommand()
    class RetryCatalog(val rowKey: String) : CoreCommand()
    class Search(val query: String, val type: String? = null, val forceReload: Boolean = false) : CoreCommand()
    class LoadDetails(val type: String, val id: String, val forceReload: Boolean = false) : CoreCommand()
    class LoadStreams(val type: String, val metaId: String, val videoId: String, val forceReload: Boolean = false) : CoreCommand()
    class SetLibraryMembership(val type: String, val id: String, val inLibrary: Boolean) : CoreCommand()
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
        CoreErrorCategory.INVALID_INPUT -> "Check the requested item or addon address."
        CoreErrorCategory.STORAGE -> "Private storage is unavailable."
        CoreErrorCategory.UNSUPPORTED -> "This operation is not supported."
        CoreErrorCategory.UNAVAILABLE -> "The requested item is unavailable."
        CoreErrorCategory.TIMEOUT -> "The request took too long."
        CoreErrorCategory.CANCELLED -> "The request was cancelled."
    }
}
data class AddonCatalog(val id: String, val type: String, val name: String,
    val extraNames: List<String> = emptyList(), val requiredExtras: List<String> = emptyList()) { override fun toString() = "AddonCatalog([private])" }
data class AddonInfo(val key: String, val manifestId: String, val name: String, val types: List<String>,
    val catalogs: List<AddonCatalog>, val enabled: Boolean = true, val supportsConfiguration: Boolean = false) { override fun toString() = "AddonInfo([private])" }
class MediaItem(val id: String, val type: String, val name: String, val poster: String? = null,
    val description: String? = null, val videos: List<VideoInfo> = emptyList(), internal val payload: JsonObject) {
    override fun toString() = "MediaItem([private])"
}
data class VideoInfo(val id: String, val title: String, val season: Int?, val episode: Int?, val released: String?) { override fun toString() = "VideoInfo([private])" }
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
    val inLibrary: Boolean, val watched: Boolean, val videoId: String?, val positionMs: Long, val durationMs: Long) { override fun toString() = "LibraryEntry([private])" }
class CoreSnapshot(val addons: List<AddonInfo> = emptyList(), val catalogRows: List<CatalogRow> = emptyList(),
    val searchRows: List<CatalogRow> = emptyList(), val details: MediaItem? = null,
    val streams: List<StreamGroup> = emptyList(), val library: List<LibraryEntry> = emptyList(),
    val errors: List<CoreError> = emptyList(), val loading: Boolean = false,
    val searchQuery: String? = null, val selectedMetaId: String? = null, val selectedVideoId: String? = null,
    val selectedCatalog: CatalogSelection? = null, val subtitles: List<AddonSubtitle> = emptyList(),
    val subtitlesLoading: Boolean = false, val subtitlesVideoId: String? = null) {
    override fun toString() = "CoreSnapshot(addons=${addons.size}, rows=${catalogRows.size}, errors=${errors.size})"
}

/** A reviewed upstream descriptor. Transport data stays private to core-bridge. */
class AddonPreview internal constructor(val manifestId: String, val name: String, val description: String,
    val catalogs: List<AddonCatalog>, val supportsConfiguration: Boolean, val requiresConfiguration: Boolean,
    val types: List<String>, val resources: List<String>,
    internal val descriptor: JsonObject) {
    override fun toString() = "AddonPreview([private])"
}

data class CatalogSelection(val addonKey: String, val type: String, val catalogId: String, val extras: Map<String, String>) { override fun toString() = "CatalogSelection([private])" }

class AddonSubtitle(val addonKey: String, val id: String, val language: String, val url: String) {
    override fun toString() = "AddonSubtitle([private])"
}
