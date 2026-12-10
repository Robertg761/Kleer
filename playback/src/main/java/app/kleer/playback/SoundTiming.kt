package app.kleer.playback

import kotlin.math.abs

/**
 * Sound timing: the viewer's per-video correction for a source whose sound is out of step with its picture.
 * Positive values play the sound later, negative values earlier. Plain maths here (no Media3), so the desktop
 * build and the tests share it; the Android audio path that applies it is [SoundDelaySink].
 */
const val MAX_SOUND_DELAY_MS = 2_000L
/** One press of "Sound earlier" or "Sound later". */
const val SOUND_DELAY_STEP_MS = 50L

/** [delayMs] held to the allowed range. */
fun clampSoundDelayMs(delayMs: Long): Long = delayMs.coerceIn(-MAX_SOUND_DELAY_MS, MAX_SOUND_DELAY_MS)

/** Whole audio frames closest to [durationUs] at [sampleRate]; never negative. */
internal fun soundFramesFor(durationUs: Long, sampleRate: Int): Long =
    if (sampleRate <= 0 || durationUs <= 0) 0L else (durationUs * sampleRate + 500_000L) / 1_000_000L

/** The duration of [frames] audio frames at [sampleRate], in microseconds. */
internal fun soundFramesToUs(frames: Long, sampleRate: Int): Long =
    if (sampleRate <= 0) 0L else frames * 1_000_000L / sampleRate

/**
 * What a change of the applied sound offset from [appliedUs] to [targetUs] asks of the audio about to be written:
 * silence to insert first (the sound moves later) or frames to leave out (it moves earlier), in frames at [sampleRate].
 * The picture's clock follows the audio actually played, so it never jumps: only the sound moves against it.
 */
internal data class SoundShift(val silenceFrames: Long, val trimFrames: Long)

internal fun soundShift(appliedUs: Long, targetUs: Long, sampleRate: Int): SoundShift {
    val delta = targetUs - appliedUs
    val frames = soundFramesFor(abs(delta), sampleRate)
    return if (delta > 0) SoundShift(frames, 0) else SoundShift(0, frames)
}

/**
 * With the sound played later, the player reaches its end up to the timing after the picture's last frame and its
 * position runs past the duration meanwhile: the reported position stops at [durationMs] when that is known
 * (Media3's unset time is negative).
 */
fun positionWithinDuration(positionMs: Long, durationMs: Long): Long =
    if (durationMs > 0 && positionMs > durationMs) durationMs else positionMs
