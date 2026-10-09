package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

fun interface SubtitleResolver {
    suspend fun resolve(type: String, videoId: String, stream: StreamDescriptor): List<ExternalSubtitle>
    companion object {
        val StreamOnly = SubtitleResolver { _, _, stream -> streamSubtitles(stream) }
    }
}
/** The core makes addon requests after StartPlayback and SetVideoParameters, with the exact video identity. */
class CoreSubtitleResolver(private val core: CoreFacade) : SubtitleResolver {
    override suspend fun resolve(type: String, videoId: String, stream: StreamDescriptor): List<ExternalSubtitle> {
        val settled = withTimeoutOrNull(35_000) {
            core.state.first { it.subtitlesVideoId == videoId && !it.subtitlesLoading }
        } ?: core.state.value
        val addon = settled.subtitles.takeIf { settled.subtitlesVideoId == videoId }.orEmpty()
        return (streamSubtitles(stream) + addon.map { ExternalSubtitle("addon:${it.addonKey}:${it.id}", it.language, it.url) }).distinctBy { it.url }
    }
}
internal fun streamSubtitles(stream: StreamDescriptor): List<ExternalSubtitle> =
    (stream.payload["subtitles"] as? JsonArray).orEmpty().mapIndexedNotNull { index, element ->
        val item = element as? JsonObject ?: return@mapIndexedNotNull null
        val url = item.text("url") ?: return@mapIndexedNotNull null
        ExternalSubtitle("stream:$index", item.text("lang") ?: "und", url)
    }
internal fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.objectValue(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())
