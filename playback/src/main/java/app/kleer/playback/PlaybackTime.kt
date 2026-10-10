package app.kleer.playback

import java.math.BigDecimal
import java.math.RoundingMode

fun seekTarget(positionMs: Long, deltaMs: Long, durationMs: Long?): Long {
    val target = saturatedAdd(positionMs.coerceAtLeast(0), deltaMs).coerceAtLeast(0)
    return if (durationMs != null && durationMs >= 0) target.coerceAtMost(durationMs) else target
}

fun formatPlaybackTime(durationMs: Long?): String {
    if (durationMs == null || durationMs < 0) return "--:--"
    val seconds = durationMs / 1_000
    val minutes = seconds / 60
    val secondGroup = (seconds % 60).toString().padStart(2, '0')
    return if (minutes < 60) "$minutes:$secondGroup" else {
        val minuteGroup = (minutes % 60).toString().padStart(2, '0')
        "${minutes / 60}:$minuteGroup:$secondGroup"
    }
}

fun remainingTimeMs(positionMs: Long, durationMs: Long?): Long? {
    if (durationMs == null || durationMs < 0) return null
    return durationMs - positionMs.coerceIn(0, durationMs)
}

fun finishTimeEpochMs(
    positionMs: Long,
    durationMs: Long?,
    effectiveSpeed: Float,
    isPlaying: Boolean,
    wallClockMs: () -> Long,
): Long? {
    if (!isPlaying || !effectiveSpeed.isFinite() || effectiveSpeed <= 0f) return null
    val remainingMs = remainingTimeMs(positionMs, durationMs) ?: return null
    // Preserve integer milliseconds even above Double's exact-integer range. The Float speed
    // converts exactly to Double, and this constructor retains that exact binary value.
    val wallRemainingMs = BigDecimal.valueOf(remainingMs)
        .divide(BigDecimal(effectiveSpeed.toDouble()), 0, RoundingMode.CEILING)
    val finish = BigDecimal.valueOf(wallClockMs()).add(wallRemainingMs)
    // Remaining time is nonnegative, so only the upper Long endpoint can overflow.
    return finish.min(BigDecimal.valueOf(Long.MAX_VALUE)).longValueExact()
}

private fun saturatedAdd(left: Long, right: Long): Long = when {
    right > 0 && left > Long.MAX_VALUE - right -> Long.MAX_VALUE
    right < 0 && left < Long.MIN_VALUE - right -> Long.MIN_VALUE
    else -> left + right
}
