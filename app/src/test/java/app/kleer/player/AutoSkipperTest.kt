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

    /**
     * Plays from [fromMs] to [toMs] in ticks of [stepMs] (half a second at normal speed), jumping wherever the skipper
     * says through [AutoSkipper.skipped], as the player's Skip path does.
     */
    private fun AutoSkipper.play(fromMs: Long, toMs: Long, jumps: MutableList<SkipSegment> = mutableListOf(),
        parts: SkipSegments = episode, stepMs: Long = 500): Long {
        var at = fromMs
        while (at < toMs) {
            val jump = observe(at, parts)
            if (jump != null) { jumps += jump; skipped(jump); at = jump.endMs } else at += stepMs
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

    /**
     * Rewind when resuming meets skipping by themselves: starting a few seconds before a saved place just past the
     * intro lands in the intro's end. That is replayed on purpose, never jumped (no rewind, jump, rewind loop).
     */
    @Test fun aResumeRewoundIntoTheIntrosEndDoesNotJump() {
        val skipper = AutoSkipper()
        val jumps = mutableListOf<SkipSegment>()
        // Saved at 2:02, started at 1:57: the intro (1:00 to 2:00) was already behind the viewer.
        var at = 117_000L
        while (at < 125_000) { skipper.observe(at, episode, rewoundFromMs = 122_000)?.let { jumps += it }; at += 500 }
        assertEquals(emptyList<SkipSegment>(), jumps)
        assertTrue("The button is there if they want it", skipper.offersButton(intro))
    }

    @Test fun aResumeRewoundInsideTheIntroStillSkipsIt() {
        // Saved at 1:30, in the middle of the intro: playback starts in it, so it is skipped as any start inside it is.
        assertEquals(intro, AutoSkipper().observe(85_000, episode, rewoundFromMs = 90_000))
    }

    /** After a skip jump and a long pause: Play does not rewind (the jump is too recent), so the intro is not re-entered. */
    @Test fun aSkipJumpThenALongPauseIsStable() {
        val skipper = AutoSkipper()
        val jumps = mutableListOf<SkipSegment>()
        val end = skipper.play(50_000, 122_000, jumps)
        assertEquals(listOf(intro), jumps)
        val rewind = app.kleer.playback.ResumeRewind.afterPause(end, 5_000, pausedForMs = 10 * 60_000L, lastJumpMs = intro.endMs, live = false)
        assertNull(rewind)
        // However long the pause, a rewind never reaches back behind the jump, so it never re-enters the intro.
        for (played in 0L..60_000L step 500) for (length in app.kleer.playback.ResumeRewind.CHOICES) {
            val target = app.kleer.playback.ResumeRewind.afterPause(intro.endMs + played, length, 10 * 60_000L, intro.endMs, false)
            assertTrue("$played ms after the jump, $length ms rewind: $target", target == null || target >= intro.endMs)
        }
    }

    @Test fun aReplayMaySkipEverythingOnceMore() {
        val skipper = AutoSkipper()
        skipper.play(50_000, 130_000)
        skipper.reset()
        assertEquals(intro, skipper.observe(61_000, episode))
    }

    @Test fun aRecapStraightIntoTheIntroSkipsBoth() {
        val recap = SkipSegment(SkipKind.RECAP, 0, 45_000)
        val intro = SkipSegment(SkipKind.INTRO, 45_000, 105_000)
        val jumps = mutableListOf<SkipSegment>()
        AutoSkipper().play(0, 200_000, jumps, SkipSegments(listOf(recap, intro)))
        assertEquals("The skipper's own jump is not the viewer's seek", listOf(recap, intro), jumps)
    }

    @Test fun overlappingPartsAreBothSkipped() {
        val recap = SkipSegment(SkipKind.RECAP, 0, 50_000)
        val intro = SkipSegment(SkipKind.INTRO, 48_000, 108_000)
        val jumps = mutableListOf<SkipSegment>()
        AutoSkipper().play(10_000, 200_000, jumps, SkipSegments(listOf(recap, intro)))
        assertEquals(listOf(recap, intro), jumps)
    }

    @Test fun anIntroStraightIntoARecapSkipsBoth() {
        val intro = SkipSegment(SkipKind.INTRO, 0, 60_000)
        val recap = SkipSegment(SkipKind.RECAP, 60_000, 100_000)
        val jumps = mutableListOf<SkipSegment>()
        AutoSkipper().play(0, 200_000, jumps, SkipSegments(listOf(intro, recap)))
        assertEquals(listOf(intro, recap), jumps)
    }

    @Test fun atDoubleSpeedPlayingIntoAPartIsStillPlaying() {
        val jumps = mutableListOf<SkipSegment>()
        // Two seconds of video between looks at 2x, plus a slow frame: still a natural step.
        AutoSkipper().play(50_000, 130_000, jumps, stepMs = 1_000)
        assertEquals(listOf(intro), jumps)
        val late = AutoSkipper()
        late.observe(58_000, episode)
        assertEquals("A late look three seconds on is still playing", intro, late.observe(61_000, episode))
    }

    @Test fun switchingOnInsideAPartLeavesItToTheViewer() {
        val skipper = AutoSkipper()
        skipper.switchedOn()
        assertNull("The intro being watched is not jumped past", skipper.observe(70_000, episode))
        assertTrue(skipper.offersButton(intro))
        assertNull(skipper.observe(70_500, episode))
        assertFalse("Later parts are still skipped by themselves", skipper.offersButton(recap))
    }

    @Test fun switchingOnBeforeThePartsAreKnownWaitsForThem() {
        val skipper = AutoSkipper()
        skipper.switchedOn()
        assertNull(skipper.observe(70_000, SkipSegments.NONE))
        // The databases answer while the intro plays: still the viewer's.
        assertNull(skipper.observe(70_500, episode))
        assertTrue(skipper.offersButton(intro))
    }

    @Test fun switchingOnOutsideAPartStillSkipsTheNextOne() {
        val skipper = AutoSkipper()
        skipper.switchedOn()
        val jumps = mutableListOf<SkipSegment>()
        skipper.play(50_000, 130_000, jumps)
        assertEquals(listOf(intro), jumps)
    }

    /** Review 92-2: a chapter (or any place the viewer chose) at or just before a part leaves that part to them. */
    @Test fun aPlaceChosenJustBeforeAPartLeavesItToTheViewer() {
        val skipper = AutoSkipper()
        skipper.observe(10_000, episode.copy(segments = listOf(intro)))
        // "Opening" chapter half a second before the database's intro.
        skipper.choseToWatch(59_500, episode)
        val jumps = mutableListOf<SkipSegment>()
        skipper.play(59_500, 125_000, jumps)
        assertTrue("not jumped past", jumps.isEmpty())
        assertTrue("the Skip button is offered instead", skipper.offersButton(intro))
    }

    @Test fun aPlaceChosenInsideAPartLeavesItToTheViewer() {
        val skipper = AutoSkipper()
        skipper.choseToWatch(90_000, episode)
        assertNull(skipper.observe(90_000, episode))
        assertNull(skipper.observe(90_500, episode))
        assertTrue(skipper.offersButton(intro))
    }

    @Test fun aPlaceChosenWellBeforeAPartStillSkipsIt() {
        val skipper = AutoSkipper()
        skipper.choseToWatch(46_000, episode) // just past the recap, fourteen seconds before the intro
        assertFalse(skipper.offersButton(recap))
        assertFalse(skipper.offersButton(intro))
        val jumps = mutableListOf<SkipSegment>()
        skipper.play(46_000, 130_000, jumps)
        assertEquals(listOf(intro), jumps)
    }
}
