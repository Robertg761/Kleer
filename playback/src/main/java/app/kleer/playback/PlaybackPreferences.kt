package app.kleer.playback

private val supportedSeekStepsMs = setOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)

enum class VideoFit { FIT, CROP, STRETCH }
enum class TimeDisplay { ELAPSED_TOTAL, REMAINING, FINISH_TIME }

data class PlaybackOptions(
    val speed: Float = 1f,
    val videoFit: VideoFit = VideoFit.FIT,
) {
    init {
        require(speed.isFinite() && speed > 0f) { "Playback speed must be positive and finite" }
    }
}

data class PlaybackPreferences(
    val options: PlaybackOptions = PlaybackOptions(),
    val seekStepMs: Long = 10_000,
    val progressiveSeeking: Boolean = true,
    val timeDisplay: TimeDisplay = TimeDisplay.ELAPSED_TOTAL,
) {
    init {
        require(seekStepMs in supportedSeekStepsMs) { "Unsupported playback seek step" }
    }
}
