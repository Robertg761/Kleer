package app.kleer.player

import app.kleer.playback.TimeDisplay
import app.kleer.playback.formatPlaybackTime

/** Every decimal digit as its own script's zero: the width a clock reaches with that many (tabular) digits. */
internal fun zeroDigits(text: String): String = buildString(text.length) {
    text.forEach { c -> append(c.digitToIntOrNull()?.let { (c.code - it).toChar() } ?: c) }
}

/**
 * The widest labels the compact time slot shows for this duration and display mode, measured instead of the live label
 * so the seek bar beside it keeps its place while the time ticks or a drag previews another position. A live stream
 * passes its label ([liveLabel]); [clocks] formats today's 10:00 and 22:00 the way the device shows times.
 */
internal fun compactTimeTemplates(display: TimeDisplay, durationMs: Long?, liveLabel: String? = null,
    clocks: () -> List<String> = { emptyList() }): List<String> {
    if (liveLabel != null) return listOf(zeroDigits(liveLabel))
    val total = zeroDigits(formatPlaybackTime(durationMs))
    return when (display) {
        // The position never has more digits than the duration; unknown durations start at 0:00 and grow the slot.
        TimeDisplay.ELAPSED_TOTAL -> listOf("${zeroDigits(formatPlaybackTime(durationMs ?: 0))} / $total")
        TimeDisplay.REMAINING -> listOf("Remaining $total")
        // Two-digit hours in both halves of the day (AM/PM markers differ), and the paused "--:--".
        TimeDisplay.FINISH_TIME -> (clocks() + "--:--").map { "Finishes ${zeroDigits(it)}" }
    }
}

/** Where the compact seek row puts its parts; [groupX] is the absolute left edge of the −/bar/+ group. */
internal data class CompactSeekGeometry(val oneLine: Boolean, val barWidth: Int, val groupX: Int)

/**
 * The −/bar/+ group is laid out left to right in every layout direction, like the seek bar it surrounds (its fill, taps
 * and D-pad all run left to right). The time sits on the leading side: before the group, or on its own line above it
 * when the bar would get narrower than [minBar]. [stepsWidth] counts each step button with its gap.
 */
internal fun compactSeekGeometry(maxWidth: Int, slot: Int, stepsWidth: Int, space: Int, minBar: Int, rtl: Boolean,
    keepOneLine: Boolean? = null): CompactSeekGeometry {
    val inline = maxWidth - slot - space - stepsWidth
    val oneLine = keepOneLine ?: (inline >= minBar)
    val barWidth = (if (oneLine) inline else maxWidth - stepsWidth).coerceAtLeast(0)
    return CompactSeekGeometry(oneLine, barWidth, if (oneLine && !rtl) slot + space else 0)
}

/**
 * Measure-time memory of the compact seek row, deliberately outside the snapshot system. The time slot never shrinks
 * until its [key] (source, templates, density) changes, and a held seek gesture keeps both the slot and the one-line
 * choice: otherwise a wider label moves the bar under the finger, which maps the same finger to another time, which
 * narrows the label again, and the thumb flickers between the two.
 */
internal class CompactSeekSlot {
    private var key: Any? = null
    private var width = 0
    private var oneLine: Boolean? = null
    private var lineWidth = -1

    /** The slot width for a label of [measured] pixels (the wider of the template and the live label). */
    fun width(key: Any?, measured: Int, held: Boolean): Int {
        if (key != this.key && !held) { this.key = key; width = 0 }
        width = maxOf(width, measured)
        return width
    }

    fun geometry(maxWidth: Int, slot: Int, stepsWidth: Int, space: Int, minBar: Int, rtl: Boolean, held: Boolean): CompactSeekGeometry =
        compactSeekGeometry(maxWidth, slot, stepsWidth, space, minBar, rtl,
            keepOneLine = oneLine?.takeIf { held && lineWidth == maxWidth }).also { oneLine = it.oneLine; lineWidth = maxWidth }
}
