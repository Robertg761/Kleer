package app.kleer.playback

import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * A video Kleer plays in its own player outside the catalog: a file in a Real-Debrid account, a downloaded file.
 * Nothing about it reaches the core (no library or history item, nothing synced, no remembered stream), no addon is
 * asked for its subtitles or skip segments, and nothing plays after it. Where it was left is told to [onProgress], so
 * the feature that started it keeps its own resume place.
 *
 * [uri]: an https link, or a `file://` or `content://` path on this device. It is never logged, saved or printed.
 * [stableId]: the feature's own id for this video (not the link); it comes back in every [DirectProgress].
 * [fileName]: the file's name, when known; it helps tell the file's format.
 * [refresh]: asked for a fresh link when the link has expired (the server answers 401, 403, 404 or 410), at most once
 * per failure; null (or a null answer) shows the failure.
 * [catalog]: the catalog title and video this file is, when the feature knows it (a download of a film or an episode),
 * so observers of [PlaybackController.nowPlaying] (the viewing log) count it as that title; still nothing reaches the core.
 * Null: a file with no known title (a Real-Debrid file), named by [stableId] under [DIRECT_ID_PREFIX].
 */
class DirectSource(val uri: String, val title: String, val subtitle: String? = null, val resumeMs: Long = 0,
    val stableId: String, val fileName: String? = null,
    val onProgress: (DirectProgress) -> Unit = {},
    val refresh: (suspend () -> String?)? = null,
    val catalog: NowPlaying? = null) {
    /** A file on this device, read with a plain file data source rather than over the network. */
    val local: Boolean get() = isLocalUri(uri)
    override fun toString() = "DirectSource([private])"
}

/** Where a direct source is: sent on pause, seek, every few seconds while playing, and when it stops or ends. */
data class DirectProgress(val stableId: String, val positionMs: Long, val durationMs: Long, val ended: Boolean)

internal fun isLocalUri(uri: String) = uri.startsWith("file://", true) || uri.startsWith("content://", true)

/** One direct playback: the source and the stream the player was given for it (a refreshed link replaces it). */
internal class DirectPlayback(val source: DirectSource, var stream: StreamDescriptor, var uri: String) {
    /** A fresh link was asked for since this source last played: the next expiry is shown. */
    var refreshed = false
    var lastPosition: Pair<Long, Long>? = null
}

internal const val DIRECT_ADDON_KEY = "kleer-direct"

internal fun directStream(uri: String, fileName: String?): StreamDescriptor = StreamDescriptor(DIRECT_ADDON_KEY, buildJsonObject {
    put("url", uri)
    if (fileName != null) putJsonObject("behaviorHints") { put("filename", fileName) }
})

internal fun directSelectionId(source: DirectSource) = DIRECT_ID_PREFIX + source.stableId

/** What a direct source with no [DirectSource.catalog] title is named by in [PlaybackController.nowPlaying]. */
const val DIRECT_ID_PREFIX = "kleer-direct:"

internal fun directSelection(source: DirectSource, stream: StreamDescriptor, resumeMs: Long): SelectedStream =
    SelectedStream("movie", directSelectionId(source), stream, resumeMs.coerceAtLeast(0))
