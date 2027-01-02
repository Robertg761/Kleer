package app.kleer.playback

/**
 * "Subtitles after skipping back": with subtitles Off, a short skip back by the viewer (remote Left or rewind key,
 * double tap, the skip-back control) shows subtitles until playback passes the place they skipped back from, plus
 * [TAIL_MS]. Nothing about the viewer's saved subtitle choice changes. Pure rules; [PlaybackController] applies them.
 */
class SkipBackSubtitles {
    enum class Action { NONE, SHOW, END }

    /** Shown until playback reaches this; null when nothing temporary is showing. */
    var untilMs: Long? = null
        private set

    val active: Boolean get() = untilMs != null

    /**
     * Where the viewer's current run of short skips back started, until playback gets back there. Many short steps
     * add up: once the run reaches more than [MAX_BACK_MS] behind this place, it counts as one long jump back (nothing
     * shows) until playback passes it again.
     */
    private var originMs: Long? = null

    /** Whether [position] needs to be told where playback is (a window is open, or a run of skips back is going on). */
    val watching: Boolean get() = untilMs != null || originMs != null

    /**
     * A seek from [fromMs] to [toMs]. [stepFromMs] is the start of the viewer's skip, null for scrubs or jumps.
     * Only a backward step counts, even if playback passed a forward preview before the viewer confirmed it.
     * [subtitlesOn] is the viewer's saved choice. Returns SHOW to start showing (or keep showing) and END to stop.
     */
    fun seeked(fromMs: Long, toMs: Long, stepFromMs: Long?, enabled: Boolean, subtitlesOn: Boolean, live: Boolean): Action {
        val until = untilMs
        val back = fromMs - toMs
        if (stepFromMs != null && toMs < stepFromMs && enabled && !subtitlesOn && !live && back in 1..MAX_BACK_MS) {
            val origin = maxOf(originMs ?: fromMs, fromMs)
            originMs = origin
            // Short steps that add up to more than a minute back are a long jump back: no subtitles for it.
            if (origin - toMs > MAX_BACK_MS) return if (until != null) end() else Action.NONE
            // Skipping back again while they show keeps them to the furthest point.
            val end = maxOf(fromMs + TAIL_MS, until ?: 0)
            untilMs = end
            return if (until == null) Action.SHOW else Action.NONE
        }
        // A scrub or jump, a long step back, or a step forward past where the run started: the run is over.
        val origin = originMs
        if (stepFromMs == null || back > MAX_BACK_MS || origin == null || toMs >= origin) originMs = null
        if (until == null) return Action.NONE
        // A small step back inside the window (or a seek that stays inside it) keeps it; far away or past the end ends it.
        // A scrub or jump back (Start over, a chapter) ends it too.
        if (toMs >= until || toMs < until - MAX_BACK_MS - TAIL_MS || (stepFromMs == null && toMs < fromMs)) return end()
        return Action.NONE
    }

    /** Playback reached [positionMs]. */
    fun position(positionMs: Long): Action {
        originMs?.let { if (positionMs >= it) originMs = null }
        val until = untilMs ?: return Action.NONE
        return if (positionMs >= until) end() else Action.NONE
    }

    /** The viewer turned subtitles on by hand: they stay on, the temporary state just ends. Nothing to undo. */
    fun turnedOnByHand() { untilMs = null; originMs = null }

    /** The viewer chose Off by hand (their choice already hides them), a new source started, or the setting went Off. */
    fun reset() { untilMs = null; originMs = null }

    private fun end(): Action { untilMs = null; return Action.END }

    companion object {
        /** A longer jump back is a scrub, not "what did they say?". */
        const val MAX_BACK_MS = 60_000L
        /** Kept a little past the place the viewer skipped back from, so the line they missed finishes. */
        const val TAIL_MS = 2_000L
        /** An addon or source subtitle not ready this soon is not worth showing for a few seconds. */
        const val LOAD_LIMIT_MS = 2_000L
    }
}

/**
 * Prefer the full track the viewer just turned off for this file. Otherwise choose a full track in the remembered
 * subtitle language, else in a device language, else in the language being spoken ([audioLanguage]); plain before SDH.
 * Picture-based tracks (PGS, VobSub, DVB) are left out: told apart by their mime type. Null when there is none (then
 * nothing is shown).
 */
internal fun skipBackEmbeddedChoice(tracks: List<TrackDescription>, preferred: String?, deviceLanguages: List<String>,
    audioLanguage: String? = null, previousIndex: Int = -1): Int? {
    val previous = tracks.getOrNull(previousIndex)
    if (previous != null && !previous.forced && !previous.pictureBased &&
        (preferred == null || sameLanguage(previous.language, preferred))) return previousIndex
    for (language in skipBackLanguages(preferred, deviceLanguages, audioLanguage)) {
        val matches = tracks.indices.filter { !tracks[it].forced && !tracks[it].pictureBased && sameLanguage(tracks[it].language, language) }
        matches.minByOrNull { if (tracks[it].hearingImpaired) 1 else 0 }?.let { return it }
    }
    return null
}

/** The source or addon subtitle to show for a moment, when no embedded one fits; torrent files read too slowly. */
internal fun skipBackExternalChoice(subtitles: List<ExternalSubtitle>, preferred: String?, deviceLanguages: List<String>,
    audioLanguage: String? = null): ExternalSubtitle? {
    val usable = subtitles.filter { it.tier != SubtitleTier.TORRENT }
    return skipBackLanguages(preferred, deviceLanguages, audioLanguage).firstNotNullOfOrNull { language ->
        automaticExternalCandidate(usable, language, emptySet())
    }
}

private fun skipBackLanguages(preferred: String?, deviceLanguages: List<String>, audioLanguage: String?): List<String> =
    (listOfNotNull(preferred) + deviceLanguages + listOfNotNull(audioLanguage)).mapNotNull(::normalizePlaybackLanguage).distinct()

internal val PICTURE_SUBTITLE_TYPES = setOf("application/pgs", "application/vobsub", "application/dvbsubs")

/**
 * Drawn as pictures rather than text. Media3 may report the parsed form ("application/x-media3-cues") as the sample
 * type and keep the original type in codecs, so both are checked.
 */
private val TrackDescription.pictureBased: Boolean
    get() = sampleMimeType in PICTURE_SUBTITLE_TYPES || codecs in PICTURE_SUBTITLE_TYPES
