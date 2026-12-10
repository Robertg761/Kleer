package app.kleer.features

import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The TV's answers to phone commands: refused at once while the player is open, the gate, and held requests. */
class TvLinkCommandsTest {
    private val playback = MutableStateFlow(PlaybackState())
    private val commands = TvLinkCommands(playback, "Living room TV", waitMs = 100)

    @After fun reset() { FeatureInbox.clear(); TvLinkCommands.commandGate = { null }; TvLink.resetForTests() }

    @Test fun whileThePlayerIsOpenEveryCommandIsRefusedAtOnceAndNothingIsQueued() = runBlocking {
        // Final review: also an ended video (Up next) or a failed one, which still show the player; a request held until the
        // viewer leaves it would start a minute later over what they chose next.
        for (phase in listOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING, PlaybackPhase.RESOLVING,
            PlaybackPhase.ENDED, PlaybackPhase.FAILED)) {
            playback.value = PlaybackState(phase = phase)
            assertEquals(TvReply(false, "Living room TV is playing something."), commands.handle(TvCommand.Search("bear", false)))
            assertEquals(TvReply(false, "Stop what is playing on Living room TV first."), commands.handle(TvCommand.Play("movie", "tt1", null)))
            assertFalse(commands.handle(TvCommand.Open("movie", "tt1")).ok)
            assertNull(FeatureInbox.pending.value)
            assertNull(TvLink.search.value)
        }
        assertTrue(commands.handle(TvCommand.Ping).ok)
    }

    @Test fun aRequestNobodyTakesIsHeldAMinuteAtMostAndDroppedOnAProfileSwitch() = runBlocking {
        val reply = commands.handle(TvCommand.Play("movie", "tt1", null))
        assertFalse(reply.ok)
        assertTrue(reply.message, reply.message.startsWith("Choose who's watching"))
        val held = FeatureInbox.pending.value!!
        assertEquals(TvCommandPaneId, held.id)
        assertFalse(held.expired(FeatureInbox.now() + 59_000))
        assertTrue(held.expired(FeatureInbox.now() + 61_000))
        TvLink.dropHeld()
        assertNull(FeatureInbox.pending.value)
        // Another feature's request is left alone.
        FeatureInbox.open("someone-else")
        TvLink.dropHeld()
        assertEquals("someone-else", FeatureInbox.pending.value?.id)
    }

    @Test fun theGateRunsBeforeAnythingOpens() = runBlocking {
        TvLinkCommands.commandGate = { if (it is TvCommand.Play) TvReply(false, "Not for this profile") else null }
        assertEquals(TvReply(false, "Not for this profile"), commands.handle(TvCommand.Play("movie", "tt1", null)))
        assertNull(FeatureInbox.pending.value)
        assertTrue(commands.handle(TvCommand.Ping).ok)
    }
}
