package app.kleer.playback

import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** How Media3 must interpret a direct URL. PROGRESSIVE lets the extractors sniff the container. */
internal enum class StreamContainer(val mimeType: String?) {
    HLS("application/x-mpegURL"),
    DASH("application/dash+xml"),
    SMOOTH("application/vnd.ms-sstr+xml"),
    PROGRESSIVE(null),
}

private val adaptiveExtensions = mapOf(
    "m3u8" to StreamContainer.HLS, "m3u" to StreamContainer.HLS,
    "mpd" to StreamContainer.DASH,
    "ism" to StreamContainer.SMOOTH, "isml" to StreamContainer.SMOOTH,
)
/** Extensions Media3's progressive extractors recognise; probing such URLs only costs time. */
private val progressiveExtensions = setOf("mkv", "mk3d", "mka", "webm", "mp4", "m4v", "m4a", "mov", "3gp", "3g2",
    "avi", "divx", "ts", "m2ts", "mts", "m2t", "tsv", "mpg", "mpeg", "vob", "ps", "flv", "f4v", "ogg", "ogv", "oga",
    "mp3", "aac", "ac3", "ec3", "eac3", "ac4", "flac", "wav", "amr", "opus", "mjpeg", "mjpg", "heic", "avif", "jpg")

/** Classify from explicit hints and the URL alone; null means the URL is ambiguous. */
internal fun containerFromHints(url: String, mimeType: String?, filename: String?): StreamContainer? {
    containerFromMime(mimeType)?.let { return it }
    val path = url.toHttpUrlOrNull()?.encodedPath ?: url.substringBefore('?').substringBefore('#')
    val lastSegment = path.trimEnd('/').substringAfterLast('/').lowercase(Locale.ROOT)
    val extension = lastSegment.substringAfterLast('.', "")
    adaptiveExtensions[extension]?.let { return it }
    if (lastSegment == "manifest" && path.lowercase(Locale.ROOT).let { it.contains(".ism/") || it.contains(".isml/") }) return StreamContainer.SMOOTH
    val query = url.substringAfter('?', "").lowercase(Locale.ROOT)
    if ("format=m3u8" in query || "type=m3u8" in query || "ext=m3u8" in query) return StreamContainer.HLS
    if ("format=mpd" in query) return StreamContainer.DASH
    if (extension in progressiveExtensions) return StreamContainer.PROGRESSIVE
    // A filename hint names the payload when the URL is an opaque redirector token.
    filename?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)?.let { hinted ->
        adaptiveExtensions[hinted]?.let { return it }
        if (hinted in progressiveExtensions) return StreamContainer.PROGRESSIVE
    }
    return null
}

internal fun containerFromMime(mimeType: String?): StreamContainer? {
    return when (mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
        null, "" -> null
        "application/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl", "audio/x-mpegurl",
        "application/mpegurl", "video/mpegurl", "video/x-mpegurl" -> StreamContainer.HLS
        "application/dash+xml", "video/vnd.mpeg.dash.mpd" -> StreamContainer.DASH
        "application/vnd.ms-sstr+xml" -> StreamContainer.SMOOTH
        else -> null
    }
}

/** Decide from a response's content type and first bytes. Unknown content stays progressive. */
internal fun containerFromResponse(contentType: String?, head: ByteArray): StreamContainer {
    containerFromMime(contentType)?.let { return it }
    val text = String(head, 0, minOf(head.size, 2048), Charsets.ISO_8859_1).trimStart('﻿', 'ï', '»', '¿', ' ', '\r', '\n', '\t')
    return when {
        text.startsWith("#EXTM3U") -> StreamContainer.HLS
        text.startsWith("<?xml") || text.startsWith("<MPD") -> when {
            Regex("<MPD[\\s>]").containsMatchIn(text) -> StreamContainer.DASH
            Regex("<SmoothStreamingMedia[\\s>]").containsMatchIn(text) -> StreamContainer.SMOOTH
            else -> StreamContainer.PROGRESSIVE
        }
        else -> StreamContainer.PROGRESSIVE
    }
}

/**
 * Fetch only the first bytes of an ambiguous URL to learn whether it is a playlist/manifest.
 * Errors and timeouts fall back to progressive playback so the real request reports the failure.
 */
internal suspend fun probeContainer(client: OkHttpClient, url: String, timeoutMs: Long = 6_000): StreamContainer =
    withTimeoutOrNull(timeoutMs) {
        withContext(Dispatchers.IO) {
            val probeClient = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
            val call = probeClient.newCall(Request.Builder().url(url).header("Range", "bytes=0-2047").get().build())
            val job = currentCoroutineContext()[Job]
            val registration = job?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { response ->
                    currentCoroutineContext().ensureActive()
                    if (!response.isSuccessful) return@withContext StreamContainer.PROGRESSIVE
                    val body = response.body ?: return@withContext containerFromResponse(response.header("Content-Type"), ByteArray(0))
                    val source = body.source()
                    source.request(2048)
                    val head = source.buffer.let { buffer -> buffer.readByteArray(minOf(buffer.size, 2048)) }
                    containerFromResponse(response.header("Content-Type"), head)
                }
            } catch (_: IOException) {
                StreamContainer.PROGRESSIVE
            } finally {
                registration?.dispose()
            }
        }
    } ?: StreamContainer.PROGRESSIVE
