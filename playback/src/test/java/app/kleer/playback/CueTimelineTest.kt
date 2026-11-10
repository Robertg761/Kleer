package app.kleer.playback

import org.junit.Assert.*
import org.junit.Test

class CueTimelineTest {
    private fun entry(start: Long, end: Long, vararg items: String) = CueTimeline.Entry(start, end, items.toList())

    @Test fun emptyAndInvalidEntriesShowNothing() {
        val timeline = CueTimeline.build(listOf(entry(5, 5, "zero"), entry(9, 3, "negative"), entry(1, 2)))
        assertTrue(timeline.isEmpty)
        assertEquals(emptyList<String>(), timeline.at(4))
        assertNull(timeline.nextChangeAfter(0))
    }

    @Test fun halfOpenIntervalsAndGaps() {
        val timeline = CueTimeline.build(listOf(entry(1_000, 2_000, "a"), entry(3_000, 4_000, "b")))
        assertEquals(emptyList<String>(), timeline.at(999))
        assertEquals(listOf("a"), timeline.at(1_000))
        assertEquals(listOf("a"), timeline.at(1_999))
        assertEquals(emptyList<String>(), timeline.at(2_000))
        assertEquals(listOf("b"), timeline.at(3_500))
        assertEquals(1_000L, timeline.nextChangeAfter(0))
        assertEquals(2_000L, timeline.nextChangeAfter(1_500))
        assertEquals(3_000L, timeline.nextChangeAfter(2_500))
        assertNull(timeline.nextChangeAfter(4_000))
    }

    @Test fun overlappingCuesMergeInStartOrder() {
        val timeline = CueTimeline.build(listOf(entry(2_000, 6_000, "late"), entry(0, 4_000, "early", "early2")))
        assertEquals(listOf("early", "early2"), timeline.at(1_000))
        assertEquals(listOf("early", "early2", "late"), timeline.at(3_000))
        assertEquals(listOf("late"), timeline.at(5_000))
        assertEquals(3, timeline.size)
    }

    @Test fun adjacentIdenticalSegmentsCoalesce() {
        val timeline = CueTimeline.build(listOf(entry(0, 1_000, "x"), entry(1_000, 2_000, "x")))
        assertEquals(1, timeline.size)
        assertEquals(2_000L, timeline.nextChangeAfter(10))
    }

    @Test fun sameStartEntriesKeepOriginalOrder() {
        val timeline = CueTimeline.build(listOf(entry(0, 1_000, "first"), entry(0, 1_000, "second")))
        assertEquals(listOf("first", "second"), timeline.at(500))
    }

    @Test fun manyCuesQueryEfficiently() {
        val entries = (0 until 5_000).map { entry(it * 1_000L, it * 1_000L + 900, "c$it") }
        val timeline = CueTimeline.build(entries)
        assertEquals(listOf("c4321"), timeline.at(4_321_500))
        assertEquals(emptyList<String>(), timeline.at(4_321_950))
    }
}

class SubtitlePlacementTest {
    @Test fun defaultPlacementInsideAFullFrame() {
        assertEquals(0.08f, subtitleBottomFraction(1000, 0, 1000, 0)!!, 0.0001f)
    }
    @Test fun croppedVideoKeepsTextOnScreen() {
        // A zoomed frame extends 125 px below the view: text moves up by that overflow.
        val fraction = subtitleBottomFraction(1000, -125, 1125, 0)!!
        assertEquals((80f + 125f) / 1250f, fraction, 0.0001f)
    }
    @Test fun letterboxedVideoKeepsTheDefaultInsideThePicture() {
        assertEquals(0.08f, subtitleBottomFraction(1000, 200, 800, 0)!!, 0.0001f)
    }
    @Test fun visibleControlsLiftTextAboveThem() {
        val fraction = subtitleBottomFraction(1000, 0, 1000, 400)!!
        assertEquals(0.43f, fraction, 0.0001f)
        // Letterboxing already provides part of that space.
        assertEquals((430f - 200f) / 600f, subtitleBottomFraction(1000, 200, 800, 400)!!, 0.0001f)
    }
    @Test fun degenerateSizesAreIgnored() {
        assertNull(subtitleBottomFraction(0, 0, 100, 0))
        assertNull(subtitleBottomFraction(100, 50, 50, 0))
        assertEquals(0.85f, subtitleBottomFraction(1000, 0, 1000, 5000)!!, 0.0001f)
    }
}
