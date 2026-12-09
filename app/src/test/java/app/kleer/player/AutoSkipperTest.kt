package app.kleer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Skipping intros and recaps by themselves: once per part per viewing, never against the viewer's own seek. */
class AutoSkipperTest {
    private val recap = SkipSegment(SkipKind.RECAP, 0, 45_000)
    private val intro = SkipSegment(SkipKind.INTRO, 60_000, 120_000)
    private val episode = SkipSegments(listOf(recap, intro), creditsStartMs = 40 * 60_000L)

    /** Plays from [fromMs] to [toMs] in half-second ticks, jumping wherever the skipper says, as the player does. */
    private fun AutoSkipper.play(fromMs: Long, toMs: Long, jumps: MutableList<SkipSegment> = mutableListOf()): Long {
        var at = fromMs
        while (at < toMs) {
            val jump = observe(at, episode)
            if (jump != null) { jumps += jump; at = jump.endMs } else at += 500
        }
        return at
    }

    @Test fun playingIntoAnIntroSkipsItOnce() {
        val skipper = AutoSkipper()
        val jumps = mutableListOf<SkipSegment>()
        skipper.play(50_000, 130_000, jumps)
        assertEquals(listOf(intro), jumps)
        assertTrue("After its jump the button may be offered again", skipper.offersButton(intro))
    }

    @Test fun seekingBackIntoASkippedIntroDoesNotSkipItAgain() {
        val skipper = AutoSkipper()
        skipper.play(50_000, 130_000)
        // The viewer goes back to watch it: a backward jump into the intro.
        assertNull(skipper.observe(70_000, episode))
        // and it plays on through it without another jump.
        val jumps = mutableListOf<SkipSegment>()
        skipper.play(70_500, 125_000, jumps)
        assertEquals(emptyList<SkipSegment>(), jumps)
        assertTrue(skipper.offersButton(intro))
    }

    @Test fun startingOrResumingInsideAPartSkipsToItsEnd() {
        assertEquals(recap, AutoSkipper().observe(10_000, episode))
        assertEquals(intro, AutoSkipper().observe(90_000, episode))
    }

    @Test fun aRecapAndAnIntroAreEachSkippedOnce() {
        val jumps = mutableListOf<SkipSegment>()
        AutoSkipper().play(0, 200_000, jumps)
        assertEquals(listOf(recap, intro), jumps)
    }

    @Test fun seekingForwardIntoAnIntroLeavesItToTheViewer() {
        val skipper = AutoSkipper()
        skipper.observe(50_000, episode)
        assertNull("A step forward into the intro is the viewer's choice", skipper.observe(65_000, episode))
        assertTrue(skipper.offersButton(intro))
    }

    @Test fun goingBackToAnIntroNeverSeenLeavesItToTheViewer() {
        val skipper = AutoSkipper()
        skipper.observe(10 * 60_000L, episode) // resumed well past it
        assertNull("A seek into the intro is the viewer's choice", skipper.observe(65_000, episode))
        assertTrue(skipper.offersButton(intro))
        assertFalse("Not yet seen: no button for the recap, it will be skipped", skipper.offersButton(recap))
    }

    @Test fun pressingSkipCountsAsItsOneJump() {
        val skipper = AutoSkipper()
        skipper.skipped(intro)
        assertNull(skipper.observe(61_000, episode))
    }

    @Test fun theCreditsAreNeverSkippedByThemselves() {
        val skipper = AutoSkipper()
        var at = 39 * 60_000L
        while (at < 44 * 60_000L) { assertNull(skipper.observe(at, episode)); at += 500 }
    }

    @Test fun theLastMomentOfAPartIsNotWorthAJump() {
        assertNull(AutoSkipper().observe(119_000, episode))
    }

    @Test fun aReplayMaySkipEverythingOnceMore() {
        val skipper = AutoSkipper()
        skipper.play(50_000, 130_000)
        skipper.reset()
        assertEquals(intro, skipper.observe(61_000, episode))
    }
}
