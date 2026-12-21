package app.kleer.playback

import java.util.Locale

private val supportedSeekStepsMs = setOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)
private val languageTag = Regex("[a-z]{2,3}(?:-[a-z0-9]{2,8})*")
private val addonIdentity = Regex("[0-9a-f]{64}")

enum class VideoFit { FIT, CROP, STRETCH }
enum class TimeDisplay { ELAPSED_TOTAL, REMAINING, FINISH_TIME }
enum class SubtitleSize { SYSTEM, SMALL, MEDIUM, LARGE }
enum class SubtitleStyle { SYSTEM, OUTLINED, HIGH_CONTRAST }

/** Store bounded language tags only, never arbitrary track labels or provider data. */
fun normalizePlaybackLanguage(value: String?): String? {
    if (value == null || value.length > 64 || value.any { it.isISOControl() }) return null
    val normalized = value.trim().replace('_', '-').lowercase(Locale.ROOT)
    return normalized.takeIf {
        it.length <= 35 && languageTag.matches(it) && it.substringBefore('-') !in setOf("und", "zxx", "mul")
    }
}
/** True when two tags name the same base language (en/eng/en-US, ger/deu, pob/pt-BR); false when either is unknown. */
fun samePlaybackLanguage(left: String?, right: String?): Boolean = sameLanguage(left, right)
/** Same base language and regional variant, whatever the spelling (pob/pt-BR, zh-Hant/zh-TW, en/eng); false when either is unknown. */
fun samePlaybackVariant(left: String?, right: String?): Boolean = sameVariant(left, right)

/**
 * The languages the viewer listens in, best first: the audio language picked in the player, when one was, then the
 * device's own. Kept here for the source list, which ranks releases by language and has no player at hand.
 */
object ViewerLanguages {
    /** The remembered audio language ([PlaybackOptions.preferredAudioLanguage]); the controller keeps it current. */
    @Volatile var chosenAudio: String? = null
    fun current(): List<String> =
        listOfNotNull(normalizePlaybackLanguage(chosenAudio), normalizePlaybackLanguage(Locale.getDefault().toLanguageTag())).distinct()
}

data class PlaybackOptions(
    val speed: Float = 1f,
    val videoFit: VideoFit = VideoFit.FIT,
    val preferredAudioLanguage: String? = null,
    val preferredSubtitleLanguage: String? = null,
    val subtitlesEnabled: Boolean = true,
    val subtitleSize: SubtitleSize = SubtitleSize.SYSTEM,
    val subtitleStyle: SubtitleStyle = SubtitleStyle.SYSTEM,
    /** Lift dialogue and even out loud scenes (see ClearerVoicesDsp). A preference about the room, not the video. */
    val clearerVoices: Boolean = false,
) {
    init {
        require(speed.isFinite() && speed > 0f) { "Playback speed must be positive and finite" }
        require(preferredAudioLanguage == null || normalizePlaybackLanguage(preferredAudioLanguage) != null) { "Invalid audio language" }
        require(preferredSubtitleLanguage == null || normalizePlaybackLanguage(preferredSubtitleLanguage) != null) { "Invalid subtitle language" }
    }
}

data class PlaybackPreferences(
    val options: PlaybackOptions = PlaybackOptions(),
    val seekStepMs: Long = 10_000,
    val progressiveSeeking: Boolean = true,
    val timeDisplay: TimeDisplay = TimeDisplay.ELAPSED_TOTAL,
    val preferredAddonKey: String? = null,
    /** "Skip intro" and "Skip recap" in series, from community timestamp databases: off, a button, or by themselves. */
    val skipIntros: IntroSkipMode = IntroSkipMode.BUTTON,
    /** Coming back after a long pause starts this much earlier ([ResumeRewind]); 0 is off. */
    val resumeRewindMs: Long = ResumeRewind.DEFAULT_MS,
    /** With subtitles Off, a short skip back shows them until playback passes that place ([SkipBackSubtitles]). */
    val subtitlesOnSkipBack: Boolean = true,
    val seekPreviews: Boolean = true,
) {
    init {
        require(seekStepMs in supportedSeekStepsMs) { "Unsupported playback seek step" }
        require(resumeRewindMs in ResumeRewind.CHOICES) { "Unsupported resume rewind" }
        require(preferredAddonKey == null || addonIdentity.matches(preferredAddonKey)) { "Invalid preferred provider identity" }
    }
}
