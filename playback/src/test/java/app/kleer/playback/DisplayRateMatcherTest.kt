package app.kleer.playback

import org.junit.Assert.*
import org.junit.Test

class DisplayRateMatcherTest {
    // The Google TV Streamer's 4K modes on the living room TV, plus one 1080p mode that must never be chosen from 4K.
    private val modes = listOf(56 to 23.976f, 57 to 24.000002f, 58 to 25f, 59 to 29.97f, 60 to 30.000002f, 61 to 60.000004f,
        62 to 50f, 65 to 59.94f).map { (id, hz) -> DisplayModeSpec(id, 3840, 2160, hz) } +
        DisplayModeSpec(52, 1920, 1080, 23.976f)
    private val at60 = modes.first { it.id == 61 }
    private fun at(id: Int) = modes.first { it.id == id }

    @Test fun filmGetsItsExactRateNot24OrSixty() {
        assertEquals(56, matchingDisplayMode(at60, modes, 23.97602f))
        assertEquals(57, matchingDisplayMode(at60, modes, 24f))
        assertEquals(65, matchingDisplayMode(at60, modes, 59.94006f))
        assertEquals(59, matchingDisplayMode(at(56), modes, 29.97003f))
    }

    @Test fun anEvenMultipleIsKeptToAvoidABlank() {
        assertNull(matchingDisplayMode(at60, modes, 30f))
        assertNull(matchingDisplayMode(at60, modes, 60f))
        assertNull(matchingDisplayMode(at(62), modes, 25f))
        assertNull(matchingDisplayMode(at(56), modes, 23.976f))
    }

    @Test fun anUnevenCurrentModeMovesToTheSmallestMultiple() {
        assertEquals(58, matchingDisplayMode(at60, modes, 25f))
        val noExact = listOf(at60, DisplayModeSpec(70, 3840, 2160, 50f), DisplayModeSpec(71, 3840, 2160, 100f))
        assertEquals(70, matchingDisplayMode(at60, noExact, 25f))
    }

    @Test fun unknownRatesAndOtherResolutionsChangeNothing() {
        assertNull(matchingDisplayMode(at60, modes, -1f))
        assertNull(matchingDisplayMode(at60, modes, Float.NaN))
        assertNull(matchingDisplayMode(at60, modes, 17f))
        assertNull(matchingDisplayMode(at60, listOf(at60, DisplayModeSpec(52, 1920, 1080, 23.976f)), 23.976f))
    }
}
