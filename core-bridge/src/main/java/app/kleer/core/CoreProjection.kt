package app.kleer.core

import java.security.MessageDigest
import kotlinx.serialization.json.*

internal fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.arr(key: String) = this[key] as? JsonArray ?: JsonArray(emptyList())
internal fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L
internal fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
private const val HEX = "0123456789abcdef"
internal fun opaqueKey(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    val out = CharArray(digest.size * 2)
    for (i in digest.indices) { val b = digest[i].toInt() and 0xFF; out[i * 2] = HEX[b ushr 4]; out[i * 2 + 1] = HEX[b and 0x0F] }
    return String(out)
}

/** Stateless projection of one model snapshot. The app's own polling goes through a [CoreProjector] instead. */
internal object CoreProjection {
    fun project(root: JsonObject): CoreSnapshot = CoreProjector().project(root)
    internal fun media(value: JsonObject): MediaItem = CoreProjector.media(value)
}

/** The value a section of the model projected to last time, kept while that section's JSON is unchanged. */
private class Kept<K, V> {
    private var key: K? = null
    private var value: V? = null
    private var held = false
    fun of(next: K, compute: () -> V): V {
        @Suppress("UNCHECKED_CAST") if (held && key == next) return value as V
        return compute().also { key = next; value = it; held = true }
    }
}

/**
 * Projects the native model into [CoreSnapshot], one section at a time, and keeps each section's result while its
 * JSON has not changed. The model is one document of a megabyte or two (every catalog on Home, the library, a few
 * hundred sources), and it used to be rebuilt whole on every change: about half a second on a TV, three times over
 * between choosing a source and the player starting. A change to the player now costs the player's section only,
 * and the lists the screens hold are the same objects as before, so nothing downstream recomputes for them either.
 * One owner, one thread at a time: the facade calls it under its command lock.
 */
internal class CoreProjector {
    private val keptAddons = Kept<JsonArray, List<AddonInfo>>()
    private val keptCatalogs = Kept<List<Any>, Pair<List<CatalogRow>, List<CoreError>>>()
    private val keptSearch = Kept<List<Any>, Pair<List<CatalogRow>, List<CoreError>>>()
    private val keptDetails = Kept<List<Any>, Triple<MediaItem?, Boolean, List<CoreError>>>()
    private val keptStreams = Kept<List<Any>, Pair<List<StreamGroup>, List<CoreError>>>()
    private val keptLibrary = Kept<JsonObject, List<LibraryEntry>>()
    private val keptSubtitles = Kept<JsonArray, Pair<List<AddonSubtitle>, List<CoreError>>>()
    private val keptRemembered = Kept<JsonArray, List<RememberedStream>>()

    fun project(root: JsonObject): CoreSnapshot {
        val addonsJson = root.obj("ctx").obj("profile").arr("addons")
        val addons = keptAddons.of(addonsJson) { addonsJson.mapNotNull { it as? JsonObject }.map { addon ->
            val m = addon.obj("manifest")
            AddonInfo(opaqueKey(addon.str("transportUrl").orEmpty()), m.str("id").orEmpty(), text(m, "name"),
                m.arr("types").mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                m.arr("catalogs").mapNotNull { it as? JsonObject }.map { c ->
                    val extras = c.arr("extra").mapNotNull { it as? JsonObject }
                    AddonCatalog(c.str("id").orEmpty(), c.str("type").orEmpty(), text(c, "name"),
                        extras.mapNotNull { it.str("name") }, extras.filter { it.bool("isRequired") }.mapNotNull { it.str("name") },
                        extras.mapNotNull { extra -> extra.str("name")?.let { name ->
                            AddonExtra(name, extra.bool("isRequired"),
                                extra.arr("options").mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                                (extra["optionsLimit"] as? JsonPrimitive)?.intOrNull ?: 1)
                        } })
                }, supportsConfiguration = m.obj("behaviorHints").bool("configurable"),
                logo = m.str("logo")?.takeIf { it.startsWith("https://") })
        } }
        // Each section reports its own errors, so a kept section still contributes them; the order is the order
        // the sections are read in.
        var errors = mutableListOf<CoreError>()
        val eventKeys = setOf("profile", "library", "streams", "search-history", "notifications", "dismissed", "servers", "addon-action", "library-action", "runtime-action")
        root.arr("runtimeErrors").mapNotNull { it as? JsonObject }.forEach { event ->
            val operation = CoreOperation.entries.firstOrNull { it.name == event.str("operation") }
            val category = CoreErrorCategory.entries.firstOrNull { it.name == event.str("category") }
            val key = event.str("key")
            if (operation != null && category != null && key in eventKeys) errors += CoreError(operation, "runtime-$key", category)
        }
        fun error(content: JsonObject, operation: CoreOperation, key: String): CoreError? {
            if (content.str("type") != "Err") return null
            val error = content.obj("content")
            val code = if (error.str("type") == "Env") error.obj("content").long("code") else error.long("code")
            val category = when {
                code == 3L || error.str("type") == "UnexpectedResponse" -> CoreErrorCategory.INVALID_RESPONSE
                error.str("type") == "EmptyContent" -> CoreErrorCategory.UNAVAILABLE
                code in 4L..8L -> CoreErrorCategory.STORAGE
                else -> CoreErrorCategory.NETWORK
            }
            return CoreError(operation, key, category).also(errors::add)
        }
        fun row(pages: List<JsonObject>, operation: CoreOperation): CatalogRow? {
            val first = pages.firstOrNull() ?: return null
            val request = first.obj("request"); val path = request.obj("path")
            val addonKey = opaqueKey(request.str("base").orEmpty())
            val key = opaqueKey(request.toString())
            val items = pages.flatMap { page -> ready(page)?.let { it as? JsonArray }?.mapNotNull { it as? JsonObject }?.map(::media) ?: emptyList() }
                // Addons can repeat an id across pages or within one; list keys must be unique.
                .distinctBy { it.type + ":" + it.id }
            val rowError = pages.firstNotNullOfOrNull { error(it.obj("content"), operation, key) }
            val type = path.str("type").orEmpty(); val id = path.str("id").orEmpty()
            val name = addons.find { it.key == addonKey }?.catalogs?.find { it.type == type && it.id == id }?.name ?: "Catalog"
            return CatalogRow(key, addonKey, type, id, name, items, pages.any { it.obj("content").str("type") == "Loading" }, rowError)
        }
        fun rows(field: String, operation: CoreOperation) = root.obj(field).arr("catalogs").mapNotNull { catalog ->
            row((catalog as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList(), operation)
        }
        /** Runs [compute] with a fresh error list and returns its value with the errors it reported. */
        fun <T> section(compute: () -> T): Pair<T, List<CoreError>> {
            val outer = errors
            errors = mutableListOf()
            try { val value = compute(); return value to errors.toList() } finally { errors = outer }
        }
        val runtimeErrors = errors.toList()
        val discovering = root.obj("discover").obj("selected").obj("request").isNotEmpty()
        val catalogSource: JsonElement = if (discovering) root.obj("discover").arr("catalog") else root.obj("board").arr("catalogs")
        val (catalogRows, catalogErrors) = keptCatalogs.of(listOf(discovering, catalogSource, addons)) { section {
            if (discovering) listOfNotNull(row(root.obj("discover").arr("catalog").mapNotNull { it as? JsonObject }, CoreOperation.CATALOG))
            else rows("board", CoreOperation.CATALOG)
        } }
        val (searchRows, searchErrors) = keptSearch.of(listOf(root.obj("search").arr("catalogs"), addons)) { section { rows("search", CoreOperation.SEARCH) } }
        val md = root.obj("metaDetails")
        val (detail, detailsLoading, detailErrors) = keptDetails.of(listOf(md.arr("metaItems"), md.obj("libraryItem"))) {
            val (value, reported) = section {
                val detailResources = md.arr("metaItems").mapNotNull { it as? JsonObject }
                val loading = detailResources.any { it.obj("content").str("type") == "Loading" }
                detailResources.forEach { error(it.obj("content"), CoreOperation.DETAILS, opaqueKey(it.obj("request").toString())) }
                detailResources.firstNotNullOfOrNull { (ready(it) as? JsonObject)?.let(::media) }?.let { item ->
                    val saved = md.obj("libraryItem").takeIf { it.str("_id") == item.id }
                    val watched = WatchedVideos.ids(saved?.obj("state")?.str("watched"), item.videos)
                    if (watched.isEmpty()) item else MediaItem(item.id, item.type, item.name, item.poster, item.description,
                        item.videos.map { if (it.id in watched) it.copy(watched = true) else it }, item.payload)
                } to loading
            }
            Triple(value.first, value.second, reported)
        }
        val (streams, streamErrors) = keptStreams.of(listOf(md.arr("streams"), md.arr("metaStreams"))) { section {
            listOf("streams" to StreamOrigin.FETCHED, "metaStreams" to StreamOrigin.EMBEDDED).flatMap { (field, origin) ->
            md.arr(field).mapNotNull { it as? JsonObject }.map { resource ->
                val request = resource.obj("request"); val path = request.obj("path"); val key = opaqueKey(request.str("base").orEmpty())
                val content = resource.obj("content")
                val values = if (content.str("type") == "Ready" || content.obj("content").str("type") == "EmptyContent") (resource["rawStreams"] as? JsonArray ?: ready(resource) as? JsonArray) else null
                StreamGroup(key, path.str("id").orEmpty(), path.str("type").orEmpty(), values?.mapNotNull { it as? JsonObject }?.map { StreamDescriptor(key, it) } ?: emptyList(),
                    content.str("type") == "Loading", error(content, CoreOperation.STREAMS, opaqueKey(request.toString())), origin)
            }.distinctBy { it.key }
            }
        } }
        val libraryJson = root.obj("library").obj("items")
        val library = keptLibrary.of(libraryJson) { libraryJson.values.mapNotNull { it as? JsonObject }.map { item ->
            val state = item.obj("state")
            LibraryEntry(item.str("_id").orEmpty(), item.str("type").orEmpty(), text(item, "name"), item.str("poster"),
                !item.bool("removed"), state.long("timesWatched") > 0,
                state.str("video_id"), state.long("timeOffset"), state.long("duration"),
                instant(item.str("_mtime")), instant(item.str("_ctime")),
                // Plain copies only: no date parsing and no bitfield inflating per item on every library change.
                state.str("lastWatched"), state.long("overallTimeWatched").coerceAtLeast(0), state.long("timeWatched").coerceAtLeast(0),
                state.long("timesWatched").coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), state.str("watched"))
        // The core keeps items in a hash map: order by the last change so the title watched last comes first.
        }.sortedWith(compareByDescending<LibraryEntry> { it.modifiedAt }.thenBy { it.id }) }
        val (_, playerErrors) = section { error(root.obj("player").obj("metaItem").obj("content"), CoreOperation.PLAYBACK, "player-metadata") }
        val subtitlesJson = root.obj("player").arr("subtitles")
        val (subtitles, subtitleErrors) = keptSubtitles.of(subtitlesJson) { section {
            subtitlesJson.mapNotNull { it as? JsonObject }.flatMap { resource ->
                val addonKey = opaqueKey(resource.obj("request").str("base").orEmpty())
                error(resource.obj("content"), CoreOperation.PLAYBACK, opaqueKey(resource.obj("request").toString()))
                (ready(resource) as? JsonArray)?.mapNotNull { it as? JsonObject }?.mapNotNull {
                    it.str("url")?.let { url -> AddonSubtitle(addonKey, it.str("id").orEmpty(), it.str("lang").orEmpty(), url) }
                } ?: emptyList()
            }
        } }
        // The core's own record of the stream each video was last played from: pairs of a key and the item.
        val rememberedJson = root.obj("rememberedStreams").arr("items")
        val remembered = keptRemembered.of(rememberedJson) { rememberedJson.mapNotNull { pair ->
            val item = (pair as? JsonArray)?.getOrNull(1) as? JsonObject ?: return@mapNotNull null
            val type = item.str("type"); val metaId = item.str("metaId"); val videoId = item.str("videoId")
            val transport = item.str("streamTransportUrl")
            // An imported file is reopened from its own record, never from here.
            if (type == null || metaId == null || videoId == null || transport == null || metaId.startsWith("kleer-import:")) null
            else RememberedStream(type, metaId, videoId, StreamDescriptor(opaqueKey(transport), item.obj("stream")))
        } }
        val allErrors = runtimeErrors + catalogErrors + searchErrors + detailErrors + streamErrors + playerErrors + subtitleErrors
        val selected = root.obj("discover").obj("selected").obj("request")
        val selectedPath = selected.obj("path")
        fun listPairs(value: JsonArray) = value.mapNotNull { (it as? JsonArray)?.takeIf { it.size == 2 }?.let { pair -> pair[0].jsonPrimitive.content to pair[1].jsonPrimitive.content } }
        fun pairs(value: JsonArray) = listPairs(value).toMap()
        val selectedAddonKey = selected.str("base")?.let(::opaqueKey)
        val selectedCatalogManifest = addons.firstOrNull { it.key == selectedAddonKey }?.catalogs?.firstOrNull {
            it.type == selectedPath.str("type") && it.id == selectedPath.str("id")
        }
        val optionNames = selectedCatalogManifest?.extra?.filter { it.options.isNotEmpty() }?.map { it.name }?.toSet().orEmpty()
        val selectedExtras = listPairs(selectedPath.arr("extra")).filter { it.first != "skip" }
        return CoreSnapshot(addons, catalogRows, searchRows, detail, streams, library, allErrors,
            catalogRows.any { it.loading } || searchRows.any { it.loading } || streams.any { it.loading } || detailsLoading,
            searchQuery = pairs(root.obj("search").obj("selected").arr("extra"))["search"],
            selectedMetaId = md.obj("selected").obj("metaPath").str("id"), selectedVideoId = md.obj("selected").obj("streamPath").str("id"),
            selectedCatalog = selectedAddonKey?.let { CatalogSelection(it, selectedPath.str("type").orEmpty(), selectedPath.str("id").orEmpty(),
                selectedExtras.filter { pair -> pair.first !in optionNames }.toMap(),
                selectedExtras.filter { pair -> pair.first in optionNames }.groupBy({ it.first }, { it.second })) }, subtitles = subtitles,
            subtitlesLoading = root.obj("player").arr("subtitles").any { (it as? JsonObject)?.obj("content")?.str("type") == "Loading" },
            subtitlesVideoId = root.obj("player").obj("selected").obj("streamRequest").obj("path").str("id"),
            detailsLoading = detailsLoading,
            streamsLoading = streams.any { it.loading }, searchLoading = searchRows.any { it.loading },
            catalogHasNextPage = root.obj("discover").obj("selectable")["nextPage"] is JsonObject,
            rememberedStreams = remembered)
    }
    private fun ready(resource: JsonObject): JsonElement? = resource.obj("content").takeIf { it.str("type") == "Ready" }?.get("content")
    private fun instant(value: String?): Long = if (value.isNullOrEmpty()) 0L else
        try { java.time.Instant.parse(value).toEpochMilli() } catch (_: java.time.DateTimeException) { 0L }
    private fun media(value: JsonObject): MediaItem = Companion.media(value)
    companion object {
    private fun text(value: JsonObject, key: String) = SafeDiagnostics.displayText(value.str(key).orEmpty())
    internal fun media(value: JsonObject): MediaItem = MediaItem(value.str("id").orEmpty(), value.str("type").orEmpty(), text(value, "name"), value.str("poster"),
        value.str("description")?.let(SafeDiagnostics::displayText), value.arr("videos").mapNotNull { it as? JsonObject }.map {
            VideoInfo(it.str("id").orEmpty(), text(it, "title"), (it["season"] as? JsonPrimitive)?.intOrNull,
                (it["episode"] as? JsonPrimitive)?.intOrNull, it.str("released"), it.str("thumbnail")?.takeIf(String::isNotBlank),
                (it.str("overview") ?: it.str("description"))?.takeIf(String::isNotBlank)?.let(SafeDiagnostics::displayText))
        }, value)
}
}
