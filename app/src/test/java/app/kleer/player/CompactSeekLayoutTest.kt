package app.kleer.player

import app.kleer.playback.TimeDisplay
import app.kleer.playback.formatPlaybackTime
import app.kleer.playback.remainingTimeMs
import org.junit.Assert.*
import org.junit.Test

class CompactSeekLayoutTest {
    private val hour = 3_600_000L
    private val film = hour + 42 * 60_000L // 1:42:00

    @Test fun digitsBecomeTheirOwnScriptsZero() {
        assertEquals("0:00:00 / 0:00", zeroDigits("1:42:07 / 9:59"))
        assertEquals("00:00 PM", zeroDigits("10:59 PM"))
        assertEquals("--:--", zeroDigits("--:--"))
        assertEquals("٠٠:٠٠", zeroDigits("١٠:٢٩")) // Arabic-Indic digits stay Arabic-Indic
        assertEquals("", zeroDigits(""))
    }

    @Test fun templatesCoverEveryLabelOfTheSource() {
        assertEquals(listOf("0:00:00 / 0:00:00"), compactTimeTemplates(TimeDisplay.ELAPSED_TOTAL, film))
        assertEquals(listOf("0:00 / 0:00"), compactTimeTemplates(TimeDisplay.ELAPSED_TOTAL, 120_000L))
        assertEquals(listOf("0:00 / --:--"), compactTimeTemplates(TimeDisplay.ELAPSED_TOTAL, null))
        assertEquals(listOf("Remaining 0:00:00"), compactTimeTemplates(TimeDisplay.REMAINING, film))
        assertEquals(listOf("Remaining --:--"), compactTimeTemplates(TimeDisplay.REMAINING, null))
        // With tabular digits a label is as wide as its zeroed form: none is longer than the template.
        val elapsed = compactTimeTemplates(TimeDisplay.ELAPSED_TOTAL, film).single()
        val remaining = compactTimeTemplates(TimeDisplay.REMAINING, film).single()
        for (position in listOf(0L, 9 * 60_000L + 59_000, 10 * 60_000L, hour - 1_000, hour, film)) {
            assertTrue(zeroDigits("${formatPlaybackTime(position)} / ${formatPlaybackTime(film)}").length <= elapsed.length)
            assertTrue(zeroDigits("Remaining ${formatPlaybackTime(remainingTimeMs(position, film))}").length <= remaining.length)
        }
        assertEquals(elapsed, zeroDigits("${formatPlaybackTime(film)} / ${formatPlaybackTime(film)}"))
    }

    @Test fun finishTimeTemplatesCoverBothHalvesOfTheDayAndThePausedLabel() {
        assertEquals(listOf("Finishes 00:00 AM", "Finishes 00:00 PM", "Finishes --:--"),
            compactTimeTemplates(TimeDisplay.FINISH_TIME, film) { listOf("10:00 AM", "10:00 PM") })
        assertEquals(listOf("Finishes 00:00", "Finishes 00:00", "Finishes --:--"),
            compactTimeTemplates(TimeDisplay.FINISH_TIME, null) { listOf("10:00", "22:00") })
        // Live streams size the slot from their own label, whatever the display mode.
        assertEquals(listOf("LIVE"), compactTimeTemplates(TimeDisplay.FINISH_TIME, null, "LIVE") { error("not asked") })
        assertEquals(listOf("LIVE · 0:00 behind"), compactTimeTemplates(TimeDisplay.ELAPSED_TOTAL, null, "LIVE · 1:23 behind"))
    }

    @Test fun oneLineLeftToRight() {
        // [slot 200][8][− 100][8][bar][8][+ 100] in 1000 px.
        val geometry = compactSeekGeometry(1000, 200, 2 * (100 + 8), 8, 160, rtl = false)
        assertEquals(CompactSeekGeometry(oneLine = true, barWidth = 576, groupX = 208), geometry)
        assertEquals(1000, geometry.groupX + 100 + 8 + geometry.barWidth + 8 + 100)
    }

    @Test fun rightToLeftKeepsTheGroupLeftToRightWithTheTimeOnTheLeadingSide() {
        val geometry = compactSeekGeometry(1000, 200, 2 * (100 + 8), 8, 160, rtl = true)
        assertEquals(CompactSeekGeometry(oneLine = true, barWidth = 576, groupX = 0), geometry)
        // The group ends one gap before the time's slot at the right edge: [−][bar][+] [time].
        assertEquals(1000 - 200 - 8, geometry.groupX + 100 + 8 + geometry.barWidth + 8 + 100)
    }

    @Test fun aNarrowBarMovesTheTimeToItsOwnLine() {
        for (rtl in listOf(false, true)) {
            val geometry = compactSeekGeometry(1000, 700, 2 * (100 + 8), 8, 160, rtl)
            assertEquals(CompactSeekGeometry(oneLine = false, barWidth = 1000 - 216, groupX = 0), geometry)
        }
        // Exactly the minimum still fits on one line.
        assertTrue(compactSeekGeometry(1000, 1000 - 8 - 216 - 160, 216, 8, 160, rtl = false).oneLine)
        assertFalse(compactSeekGeometry(1000, 1000 - 8 - 216 - 159, 216, 8, 160, rtl = false).oneLine)
        // Ended or failed playback has no step buttons; a tiny window never gets a negative bar.
        assertEquals(CompactSeekGeometry(true, 792, 208), compactSeekGeometry(1000, 200, 0, 8, 160, rtl = false))
        assertEquals(0, compactSeekGeometry(100, 200, 216, 8, 160, rtl = false).barWidth)
        // A kept choice wins over the arithmetic.
        assertTrue(compactSeekGeometry(1000, 700, 216, 8, 160, rtl = false, keepOneLine = true).oneLine)
        assertFalse(compactSeekGeometry(1000, 200, 216, 8, 160, rtl = false, keepOneLine = false).oneLine)
    }

    @Test fun theSlotNeverShrinksForTheSameSource() {
        val slot = CompactSeekSlot()
        assertEquals(100, slot.width("a", 100, held = false))
        assertEquals(100, slot.width("a", 90, held = false))
        assertEquals(120, slot.width("a", 120, held = false))
        // A new source, template or density starts over.
        assertEquals(90, slot.width("b", 90, held = false))
        // ...but not in the middle of a gesture; it waits for the release.
        assertEquals(90, slot.width("c", 80, held = true))
        assertEquals(80, slot.width("c", 80, held = false))
    }

    @Test fun aDragAcrossADigitBoundaryNeverMovesTheBar() {
        // 9:59 -> 10:00 widens the label; the bar's next mapping narrows it again. Template or not, the bar stays put.
        for (template in listOf(300, 0)) {
            val slot = CompactSeekSlot()
            val first = slot.geometry(1000, slot.width("film", maxOf(template, 250), held = false), 216, 8, 160, rtl = false, held = false)
            val seen = (1..20).map { step ->
                val label = if (step % 2 == 0) 259 else 250
                slot.geometry(1000, slot.width("film", maxOf(template, label), held = true), 216, 8, 160, rtl = false, held = true)
            }
            if (template > 0) assertTrue(seen.all { it == first })
            // Without a template the label may grow the slot once, but it never flips back.
            assertTrue(seen.zipWithNext().count { (a, b) -> a != b } <= 1)
            assertEquals(seen.last(), seen[1])
        }
    }

    @Test fun aHeldGestureKeepsTheLineChoiceUntilReleaseOrResize() {
        val slot = CompactSeekSlot()
        assertTrue(slot.geometry(1000, 400, 216, 8, 160, rtl = false, held = false).oneLine)
        // A much wider label mid-drag (large font scale): the row does not jump to two lines under the finger.
        assertTrue(slot.geometry(1000, 700, 216, 8, 160, rtl = false, held = true).oneLine)
        // Released: the arithmetic decides again.
        assertFalse(slot.geometry(1000, 700, 216, 8, 160, rtl = false, held = false).oneLine)
        assertFalse(slot.geometry(1000, 400, 216, 8, 160, rtl = false, held = true).oneLine)
        // A new width (rotation, window resize) is not frozen.
        assertTrue(slot.geometry(1400, 400, 216, 8, 160, rtl = false, held = true).oneLine)
    }
}
