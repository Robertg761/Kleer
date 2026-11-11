package app.kleer.core

import java.security.MessageDigest
import kotlinx.serialization.json.*

internal fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.arr(key: String) = this[key] as? JsonArray ?: JsonArray(emptyList())
internal fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L
internal fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
internal fun opaqueKey(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal object CoreProjection {
    fun project(root: JsonObject): CoreSnapshot {
        val addons = root.obj("ctx").obj("profile").arr("addons").mapNotNull { it as? JsonObject }.map { addon ->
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
        }
        val errors = mutableListOf<CoreError>()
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
        val catalogRows = if (root.obj("discover").obj("selected").obj("request").isNotEmpty())
            listOfNotNull(row(root.obj("discover").arr("catalog").mapNotNull { it as? JsonObject }, CoreOperation.CATALOG))
        else rows("board", CoreOperation.CATALOG)
        val searchRows = rows("search", CoreOperation.SEARCH)
        val md = root.obj("metaDetails")
        val detailResources = md.arr("metaItems").mapNotNull { it as? JsonObject }
        val detailsLoading = detailResources.any { it.obj("content").str("type") == "Loading" }
        detailResources.forEach { error(it.obj("content"), CoreOperation.DETAILS, opaqueKey(it.obj("request").toString())) }
        val detail = detailResources.firstNotNullOfOrNull { (ready(it) as? JsonObject)?.let(::media) }?.let { item ->
            val saved = md.obj("libraryItem").takeIf { it.str("_id") == item.id }
            val watched = WatchedVideos.ids(saved?.obj("state")?.str("watched"), item.videos)
            if (watched.isEmpty()) item else MediaItem(item.id, item.type, item.name, item.poster, item.description,
                item.videos.map { if (it.id in watched) it.copy(watched = true) else it }, item.payload)
        }
        val streams = listOf("streams" to StreamOrigin.FETCHED, "metaStreams" to StreamOrigin.EMBEDDED).flatMap { (field, origin) ->
            md.arr(field).mapNotNull { it as? JsonObject }.map { resource ->
                val request = resource.obj("request"); val path = request.obj("path"); val key = opaqueKey(request.str("base").orEmpty())
                val content = resource.obj("content")
                val values = if (content.str("type") == "Ready" || content.obj("content").str("type") == "EmptyContent") (resource["rawStreams"] as? JsonArray ?: ready(resource) as? JsonArray) else null
                StreamGroup(key, path.str("id").orEmpty(), path.str("type").orEmpty(), values?.mapNotNull { it as? JsonObject }?.map { StreamDescriptor(key, it) } ?: emptyList(),
                    content.str("type") == "Loading", error(content, CoreOperation.STREAMS, opaqueKey(request.toString())), origin)
            }.distinctBy { it.key }
        }
        val library = root.obj("library").obj("items").values.mapNotNull { it as? JsonObject }.map { item ->
            val state = item.obj("state")
            LibraryEntry(item.str("_id").orEmpty(), item.str("type").orEmpty(), text(item, "name"), item.str("poster"),
                !item.bool("removed"), state.long("timesWatched") > 0,
                state.str("video_id"), state.long("timeOffset"), state.long("duration"),
                instant(item.str("_mtime")), instant(item.str("_ctime")))
        // The core keeps items in a hash map: order by the last change so the title watched last comes first.
        }.sortedWith(compareByDescending<LibraryEntry> { it.modifiedAt }.thenBy { it.id })
        error(root.obj("player").obj("metaItem").obj("content"), CoreOperation.PLAYBACK, "player-metadata")
        val subtitles = root.obj("player").arr("subtitles").mapNotNull { it as? JsonObject }.flatMap { resource ->
            val addonKey = opaqueKey(resource.obj("request").str("base").orEmpty())
            error(resource.obj("content"), CoreOperation.PLAYBACK, opaqueKey(resource.obj("request").toString()))
            (ready(resource) as? JsonArray)?.mapNotNull { it as? JsonObject }?.mapNotNull {
                it.str("url")?.let { url -> AddonSubtitle(addonKey, it.str("id").orEmpty(), it.str("lang").orEmpty(), url) }
            } ?: emptyList()
        }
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
        return CoreSnapshot(addons, catalogRows, searchRows, detail, streams, library, errors,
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
            catalogHasNextPage = root.obj("discover").obj("selectable")["nextPage"] is JsonObject)
    }
    private fun ready(resource: JsonObject): JsonElement? = resource.obj("content").takeIf { it.str("type") == "Ready" }?.get("content")
    private fun instant(value: String?): Long = if (value.isNullOrEmpty()) 0L else
        try { java.time.Instant.parse(value).toEpochMilli() } catch (_: java.time.DateTimeException) { 0L }
    private fun text(value: JsonObject, key: String) = SafeDiagnostics.displayText(value.str(key).orEmpty())
    internal fun media(value: JsonObject): MediaItem = MediaItem(value.str("id").orEmpty(), value.str("type").orEmpty(), text(value, "name"), value.str("poster"),
        value.str("description")?.let(SafeDiagnostics::displayText), value.arr("videos").mapNotNull { it as? JsonObject }.map {
            VideoInfo(it.str("id").orEmpty(), text(it, "title"), (it["season"] as? JsonPrimitive)?.intOrNull,
                (it["episode"] as? JsonPrimitive)?.intOrNull, it.str("released"), it.str("thumbnail")?.takeIf(String::isNotBlank),
                (it.str("overview") ?: it.str("description"))?.takeIf(String::isNotBlank)?.let(SafeDiagnostics::displayText))
        }, value)
}
