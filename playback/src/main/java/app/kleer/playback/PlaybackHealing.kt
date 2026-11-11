package app.kleer.playback

import app.kleer.core.SelectedStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * How a source came to be played, which decides how far Kleer may go by itself when it does not work.
 * The engine's own retries (reconnects, decoder reopenings) happen first in every case.
 */
enum class SourceChoice {
    /** Kleer chose it (one-press Play, next episode, resume): any other source of the video will do. */
    AUTOMATIC,
    /** The viewer chose a source that should start at once: another may stand in when it turns out to be dead. */
    PICKED,
    /** The viewer chose a source known to be slow or uncertain (a download, a torrent): it is waited for and never swapped. */
    PICKED_SLOW,
}

/** Automatic recovery under way, for the status line. */
enum class PlaybackRecovery {
    /** The same source is being started again where it stopped. */
    RESTARTING,
    /** The source could not be played: another one is being started in its place. */
    SWITCHING,
}

/** Why another source is wanted: a failure the engine reported, or null for a short clip that played in place of the video. */
class AlternativeRequest(val current: SelectedStream, val tried: List<SelectedStream>, val failure: PlaybackFailure?,
    val choice: SourceChoice) {
    override fun toString() = "AlternativeRequest([private])"
}

/** Whether the network, and one server on it, can be reached right now. */
interface Connectivity {
    /** False while the device itself reports no usable network. */
    val online: Boolean
    /** True when [url]'s server accepts a connection. Addresses that are not http(s) count as reachable. */
    suspend fun reachable(url: String): Boolean
    object Always : Connectivity {
        override val online get() = true
        override suspend fun reachable(url: String) = true
    }
}

/** The step taken for a failure the engine could not recover from by itself. */
internal enum class HealStep {
    /** Start the same source again at the same place: a fresh player, connection and resolved link. */
    RESTART,
    /** The source itself cannot play: start another one. */
    ALTERNATIVE,
    /** Nothing Kleer does by itself will help: say what happened. */
    SURFACE,
}

/** Failures that mean "nothing answered", as opposed to an answer that could not be played. */
internal fun PlaybackFailure.isConnectionFailure(): Boolean =
    this == PlaybackFailure.NETWORK || this == PlaybackFailure.HOST_NOT_FOUND

/**
 * Pure mapping from a failure to the next step. [played]: this start of the source has shown playback, so the file
 * and the device's decoders are known to agree. [restartLeft]: the source may still be started again in this incident.
 */
internal fun healStep(failure: PlaybackFailure, played: Boolean, restartLeft: Boolean): HealStep = when (failure) {
    // Links expire, servers hiccup, a resolver answers with an error page once: a fresh start usually works.
    PlaybackFailure.NETWORK, PlaybackFailure.EXPIRED, PlaybackFailure.SOURCE, PlaybackFailure.NOT_MEDIA,
    PlaybackFailure.TORRENT_NATIVE, PlaybackFailure.LIVE_STOPPED -> if (restartLeft) HealStep.RESTART else HealStep.ALTERNATIVE
    // Worth another start only when it worked a moment ago; otherwise the answer is about the source.
    PlaybackFailure.HOST_NOT_FOUND, PlaybackFailure.SECURE_CONNECTION, PlaybackFailure.CODEC, PlaybackFailure.DOLBY_VISION,
    PlaybackFailure.FORMAT -> if (played && restartLeft) HealStep.RESTART else HealStep.ALTERNATIVE
    PlaybackFailure.PROTECTED, PlaybackFailure.CLEARTEXT_BLOCKED, PlaybackFailure.INSECURE_REDIRECT, PlaybackFailure.DISC_FOLDER,
    PlaybackFailure.TORRENT_NO_VIDEO, PlaybackFailure.TORRENT_FILE, PlaybackFailure.UNSUPPORTED_NZB,
    PlaybackFailure.UNSUPPORTED_SOURCE -> HealStep.ALTERNATIVE
    // About this device or this app, not the source: another source would fail the same way.
    PlaybackFailure.AUDIO_OUTPUT, PlaybackFailure.CORE_STARTUP, PlaybackFailure.MISSING_IDENTITY,
    PlaybackFailure.TORRENT_STORAGE, PlaybackFailure.TORRENT_RELEASE -> HealStep.SURFACE
}

/** Limits and waits of automatic recovery. One instance per controller; the numbers are the product behaviour. */
class HealingPolicy(
    /** Starts of the same source per incident once it has played, and when it has not. */
    val restartsAfterPlaying: Int = 2, val restartsBeforePlaying: Int = 1,
    /** Other sources tried for one video before the failure is shown. */
    val maxSwitches: Int = 3,
    /** Playing this long ends an incident: the next failure gets a full set of restarts again. */
    val healthyMs: Long = 60_000,
    /** A source that has sent nothing for this long while starting is treated as unreachable. */
    val startTimeoutMs: Long = 20_000,
    /** Starts in a row that may receive nothing before the failure is shown. */
    val maxSilentStarts: Int = 3,
    /** Buffering this long with nothing arriving, after playing, is treated as a lost connection. */
    val stallTimeoutMs: Long = 45_000,
    /** "Playing" this long without the position moving is a hung decoder or audio output. */
    val frozenTimeoutMs: Long = 15_000,
    /** Servers that re-send the whole file for every jump are slow by nature: their waits are this many times longer. */
    val slowSourceFactor: Int = 4,
    /** While a connection failure is on screen: how often the server is tried, and for how long. */
    val probeEveryMs: Long = 10_000, val probeForMs: Long = 30 * 60_000L,
    /** Automatic retries after a connection failure was shown, so a server that connects but never serves cannot loop. */
    val maxWaitingRetries: Int = 6,
) {
    internal fun restartDelayMs(attempt: Int): Long = if (attempt <= 1) 1_000 else 4_000
}

/** The address a direct source is fetched from, for reachability checks; null for torrents and imports. */
internal fun directUrlOf(selection: SelectedStream): String? =
    (selection.stream.payload["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.toHttpUrlOrNull() != null }
