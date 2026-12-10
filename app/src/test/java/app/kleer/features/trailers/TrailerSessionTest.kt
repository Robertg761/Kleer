package app.kleer.features.trailers

import app.kleer.core.TrailerInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrailerSessionTest {
    private val a = "aaaaaaaaaaa"; private val b = "bbbbbbbbbbb"; private val c = "ccccccccccc"
    private val player = FakeTrailerPlayer()

    @Test fun trailersComeBeforeTeasersAndClipsInTheAddonsOrder() {
        val order = trailerOrder(listOf(TrailerInfo(a, "Teaser"), TrailerInfo(b, "Official Trailer"), TrailerInfo(c, null), TrailerInfo(b, "Trailer")))
        assertEquals(listOf(b, c, a), order)
    }

    @Test fun theArgumentCarriesOnlyWellFormedIds() {
        assertEquals(listOf(a, b), trailerIds(trailerArgument(listOf(a, b))))
        assertEquals(listOf(a), trailerIds("$a,not-an-id,../x,$a"))
        assertEquals(emptyList<String>(), trailerIds(null))
        assertEquals(5, trailerIds(trailerArgument(List(8) { "abcdefghij$it" })).size)
    }

    @Test fun loadsPlaysPausesAndSeeks() {
        val session = TrailerSession(listOf(a, b), player)
        session.start(0)
        assertEquals(Phase.Loading, session.phase)
        session.press(TrailerKey.Ok) // nothing to pause while loading
        session.on(PlayerEvent.State(1), 500)
        session.on(PlayerEvent.Time(30_000, 120_000), 600)
        session.press(TrailerKey.Ok); assertEquals(Phase.Paused, session.phase)
        session.press(TrailerKey.Ok); assertEquals(Phase.Playing, session.phase)
        session.press(TrailerKey.Right); session.press(TrailerKey.Left); session.press(TrailerKey.Left); session.press(TrailerKey.Left); session.press(TrailerKey.Left)
        assertEquals(listOf("load $a", "pause", "play", "seek 40000", "seek 30000", "seek 20000", "seek 10000", "seek 0"), player.calls)
        assertNull(session.closed)
    }

    @Test fun aRefusedEmbedMovesToTheNextTrailerAndTheLastOneCloses() {
        val session = TrailerSession(listOf(a, b), player)
        session.start(0)
        session.on(PlayerEvent.Error(150), 100)
        assertEquals(b, session.currentId); assertEquals(Phase.Loading, session.phase)
        session.on(PlayerEvent.Error(153), 200)
        assertEquals(TrailerSession.Close.NothingPlayed, session.closed)
        assertEquals(listOf("load $a", "load $b"), player.calls)
    }

    @Test fun nothingPlayingWithinEightSecondsCountsAsFailed() {
        val session = TrailerSession(listOf(a, b), player)
        session.start(0)
        session.tick(7_999); assertEquals(a, session.currentId)
        session.tick(8_000); assertEquals(b, session.currentId)
        session.on(PlayerEvent.State(1), 9_000)
        session.tick(60_000); assertEquals(Phase.Playing, session.phase)
    }

    @Test fun theEndBackAndTheBackground() {
        val session = TrailerSession(listOf(a), player)
        session.start(0); session.on(PlayerEvent.State(1), 1)
        session.background(); assertEquals(Phase.Paused, session.phase)
        session.on(PlayerEvent.State(0), 2); assertEquals(TrailerSession.Close.Ended, session.closed)
        val other = TrailerSession(listOf(a), FakeTrailerPlayer()); other.start(0); other.press(TrailerKey.Back)
        assertEquals(TrailerSession.Close.Back, other.closed)
        assertEquals(TrailerSession.Close.NothingPlayed, TrailerSession(emptyList(), FakeTrailerPlayer()).also { it.start(0) }.closed)
    }

    @Test fun leavingTheAppWhileATrailerLoadsKeepsItSilentWhenItStarts() {
        val session = TrailerSession(listOf(a, b), player)
        session.start(0)
        session.background() // Home pressed before YouTube's player was ready: it would start on its own, unheard of
        session.on(PlayerEvent.State(1), 2_000)
        assertEquals(Phase.Paused, session.phase)
        assertEquals(listOf("load $a", "pause"), player.calls)
        session.press(TrailerKey.Ok); assertEquals(Phase.Playing, session.phase) // back in front, OK plays it
    }

    @Test fun aTrailerTriedNextWhileInTheBackgroundIsPausedTooWhenItStarts() {
        val session = TrailerSession(listOf(a, b), player)
        session.start(0)
        session.background()
        session.tick(8_000) // the first never started: the next one is loaded
        session.on(PlayerEvent.State(1), 9_000)
        assertEquals(Phase.Paused, session.phase)
        assertEquals(listOf("load $a", "load $b", "pause"), player.calls)
    }
}
