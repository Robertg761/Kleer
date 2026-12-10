package app.kleer.features.trailers

import app.kleer.core.TrailerInfo

/**
 * Feature 10: a title's trailer played inside Kleer, through YouTube's own embedded player in a WebView. This file is
 * the part that needs no WebView: which trailers to try and in what order, the player's states, and the remote keys.
 */

/** The trailers to try, best first: those labelled as a trailer, then the rest (teasers, clips), each in the addon's order. */
internal fun trailerOrder(trailers: List<TrailerInfo>): List<String> {
    val (named, other) = trailers.partition { it.label?.contains("trailer", ignoreCase = true) ?: true }
    return (named + other).map { it.youTubeId }.distinct()
}

/** The trailer page's argument: the ids in order, comma separated (short: a few 11-character ids). */
internal fun trailerArgument(ids: List<String>): String = ids.take(MaxTrailers).joinToString(",")
internal fun trailerIds(argument: String?): List<String> =
    argument.orEmpty().split(',').map { it.trim() }.filter { it.matches(Regex("[A-Za-z0-9_-]{11}")) }.distinct()
private const val MaxTrailers = 5

/** What the embedded player reports through the page's bridge. */
internal sealed interface PlayerEvent {
    data object Ready : PlayerEvent
    /** YouTube's player state: -1 unstarted, 0 ended, 1 playing, 2 paused, 3 buffering, 5 cued. */
    data class State(val code: Int) : PlayerEvent
    data class Time(val positionMs: Long, val durationMs: Long) : PlayerEvent
    /** YouTube's error code: 2 bad id, 5 HTML5 error, 100 not found, 101/150 not embeddable, 153 no referrer. */
    data class Error(val code: Int) : PlayerEvent
}

/** The player behind the page. The real one is a WebView with YouTube's IFrame player; tests use a fake. */
internal interface TrailerPlayer {
    fun load(youTubeId: String)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    /** Stops sound and frees the WebView; the player is not used again. */
    fun release()
}

internal enum class Phase { Loading, Playing, Paused, Ended, Failed }

/**
 * The page's state machine: loading → playing ⇄ paused → ended; a refused embed, an error or nothing playing within
 * [StartTimeoutMs] moves to the next trailer, and when none is left the page closes with a message.
 */
internal class TrailerSession(private val ids: List<String>, private val player: TrailerPlayer) {
    var index = 0; private set
    var phase = Phase.Loading; private set
    var positionMs = 0L; private set
    var durationMs = 0L; private set
    /** Set once: the page should close (Back, the end of the trailer, or nothing left to try). */
    var closed: Close? = null; private set
    private var loadedAt = 0L
    /**
     * The app went to the background before a trailer started: the next one to start (this one, or the one after it if
     * this one fails) is paused the moment it starts, so it is never heard behind the viewer. OK plays it on return.
     */
    private var held = false

    enum class Close { Back, Ended, NothingPlayed }

    val currentId: String? get() = ids.getOrNull(index)

    fun start(now: Long) {
        if (ids.isEmpty()) { closed = Close.NothingPlayed; phase = Phase.Failed; return }
        load(0, now)
    }

    private fun load(at: Int, now: Long) {
        index = at; phase = Phase.Loading; positionMs = 0; durationMs = 0; loadedAt = now
        player.load(ids[at])
    }

    /** The current trailer cannot play here: try the next one, else close. */
    private fun next(now: Long) {
        if (index + 1 < ids.size) load(index + 1, now) else { phase = Phase.Failed; closed = Close.NothingPlayed }
    }

    fun on(event: PlayerEvent, now: Long) {
        if (closed != null) return
        when (event) {
            PlayerEvent.Ready -> Unit
            is PlayerEvent.State -> when (event.code) {
                1 -> if (held) { held = false; player.pause(); phase = Phase.Paused } else phase = Phase.Playing
                2 -> if (phase != Phase.Loading) phase = Phase.Paused
                0 -> if (phase != Phase.Loading) { phase = Phase.Ended; closed = Close.Ended }
            }
            is PlayerEvent.Time -> { positionMs = event.positionMs.coerceAtLeast(0); durationMs = event.durationMs.coerceAtLeast(0) }
            is PlayerEvent.Error -> next(now)
        }
    }

    /** Called now and then: a trailer that has not started playing within [StartTimeoutMs] is given up. */
    fun tick(now: Long) {
        if (closed == null && phase == Phase.Loading && now - loadedAt >= StartTimeoutMs) next(now)
    }

    fun playPause() {
        when (phase) {
            Phase.Playing -> { player.pause(); phase = Phase.Paused }
            Phase.Paused -> { player.play(); phase = Phase.Playing }
            else -> Unit
        }
    }

    fun seekBy(deltaMs: Long) {
        if (phase != Phase.Playing && phase != Phase.Paused) return
        val limit = if (durationMs > 0) durationMs - 1_000 else Long.MAX_VALUE
        positionMs = (positionMs + deltaMs).coerceIn(0, limit.coerceAtLeast(0))
        player.seekTo(positionMs)
    }

    fun back() { closed = Close.Back }

    /** The app went to the background: pause, never play on behind the viewer. */
    fun background() {
        when (phase) {
            Phase.Playing -> { player.pause(); phase = Phase.Paused }
            // Still loading: YouTube's player starts on its own once ready, so hold it to be paused when it does.
            Phase.Loading -> held = true
            else -> Unit
        }
    }

    companion object { const val StartTimeoutMs = 8_000L }
}

/** The keys a remote sends to the page, and what they do. */
internal enum class TrailerKey { Ok, Left, Right, Back, Other }

internal fun TrailerSession.press(key: TrailerKey) = when (key) {
    TrailerKey.Ok -> playPause()
    TrailerKey.Left -> seekBy(-SeekStepMs)
    TrailerKey.Right -> seekBy(SeekStepMs)
    TrailerKey.Back -> back()
    TrailerKey.Other -> Unit
}
internal const val SeekStepMs = 10_000L
