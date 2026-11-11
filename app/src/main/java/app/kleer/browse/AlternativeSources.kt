package app.kleer.browse

import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import app.kleer.playback.AlternativeRequest
import app.kleer.playback.PlaybackFailure
import app.kleer.playback.SourceChoice
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** How a source the viewer picked from the list may be treated when it does not work ([SourceChoice]). */
internal fun pickedChoice(stream: StreamDescriptor): SourceChoice {
    val display = describeStream(stream)
    // A download or a torrent was chosen knowing it may take its time: it is waited for and never swapped.
    return if (sourceTier(display) == 0 || display.kind == "Torrent") SourceChoice.PICKED_SLOW else SourceChoice.PICKED
}

/** The file a stream stands for, when the addon names it: the same file listed twice fails twice. */
private fun fileKey(stream: StreamDescriptor): String? {
    val hints = stream.payload["behaviorHints"] as? JsonObject ?: return null
    val name = (hints["filename"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    return name + "\n" + (hints["videoSize"] as? JsonPrimitive)?.contentOrNull.orEmpty()
}

private fun same(a: StreamDescriptor, b: StreamDescriptor) = a === b || a.addonKey == b.addonKey && a.payload == b.payload

/**
 * The source to start in place of [current], which could not be played, or null when nothing suitable is left.
 * Candidates are taken in ranked order starting just below [current] and wrapping round, so a source Play chose (the
 * top one) is followed by the next best, and a source the viewer picked further down is followed by ones like it rather
 * than by the largest file on offer. Left out: [tried] sources and other listings of their files, anything that has to
 * be downloaded first, torrents (unless [current] is one), cinema recordings (unless [current] is one), files too small
 * for [runtimeMs], and what this device cannot decode. After a Dolby Vision failure a source without it goes first.
 */
internal fun alternativeSource(groups: List<StreamGroup>, current: StreamDescriptor, tried: List<StreamDescriptor>,
    failure: PlaybackFailure?, runtimeMs: Long? = null, compatible: (StreamDescriptor) -> Boolean = { true }): RankedSource? {
    val ranked = rankedSources(groups)
    if (ranked.isEmpty()) return null
    val at = ranked.indexOfFirst { same(it.stream, current) }
    val ordered = if (at < 0) ranked else ranked.drop(at + 1) + ranked.take(at)
    val currentDisplay = describeStream(current)
    val failed = tried + current
    val failedFiles = failed.mapNotNullTo(HashSet(), ::fileKey)
    val candidates = ordered.filter { source ->
        val quality = source.display.quality
        failed.none { same(it, source.stream) } && fileKey(source.stream).let { it == null || it !in failedFiles } &&
            sourceTier(source.display) > 0 && (source.display.kind != "Torrent" || currentDisplay.kind == "Torrent") &&
            (!quality.lowQuality || currentDisplay.quality.lowQuality) && !quality.tiny &&
            !tooSmallFor(quality.sizeBytes, runtimeMs) && compatible(source.stream)
    }.sortedByDescending { sourceTier(it.display) } // Stable: the order above stands within a tier, and instant sources lead.
    if (failure == PlaybackFailure.DOLBY_VISION) candidates.firstOrNull { !it.display.quality.dolbyVision }?.let { return it }
    return candidates.firstOrNull()
}

/** [alternativeSource] for what is playing, from the sources the title's page holds for the same video. */
internal fun nextSource(state: BrowseUiState, request: AlternativeRequest,
    compatible: (StreamDescriptor) -> Boolean = { true }): SelectedStream? {
    val current = request.current
    if (current.importedMedia != null || state.videoId != current.videoId) return null
    // A film's length, or an episode's (specials vary too much to judge by).
    val runtime = state.details?.takeIf { it.id == current.metaId }?.let { details ->
        val numbered = current.type != "series" || (details.videos.firstOrNull { it.id == current.videoId }?.season ?: 0) > 0
        if (numbered) app.kleer.ui.runtimeMs(details.runtime) else null
    }
    val next = alternativeSource(state.streams.filter { it.videoId == current.videoId && it.type == current.type },
        current.stream, request.tried.map { it.stream }, request.failure, runtime, compatible) ?: return null
    return SelectedStream(current.type, current.videoId, next.stream, current.resumeMs, current.metaId)
}
