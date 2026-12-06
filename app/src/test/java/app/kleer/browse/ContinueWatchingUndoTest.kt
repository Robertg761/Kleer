package app.kleer.browse

import app.kleer.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

/** Removing a title from Continue Watching can be undone, like removing it from the library (issue #8). */
class ContinueWatchingUndoTest {
    private val entry = LibraryEntry("kitsu:123", "series", "Fixture", null, true, false, "kitsu:123:7", 90_000, 125_000)
    private val other = LibraryEntry("tt1", "movie", "Other", null, true, false, null, 30_000, 100_000)
    private val source = MutableStateFlow(CoreSnapshot(library = listOf(entry, other)))
    private val commands = mutableListOf<CoreCommand>()
    // Like the core: a cleared place is gone from the next snapshot.
    private val model = BrowseViewModel(source, { command ->
        commands += command
        if (command is CoreCommand.ClearProgress) source.value = CoreSnapshot(library = source.value.library.map {
            if (it.type == command.type && it.id == command.id) it.copy(positionMs = 0) else it })
    }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
    private fun shown(id: String) = model.state.value.library.first { it.id == id }

    @Test fun removingHidesTheTitleAtOnceButKeepsItsPlaceUntilTheUndoChanceEnds() {
        model.clearProgress(entry)
        assertEquals(entry, model.state.value.clearedProgress)
        assertFalse("hidden from Continue Watching", shown("kitsu:123").canResume)
        assertTrue("nothing reaches the core while Undo is offered", commands.none { it is CoreCommand.ClearProgress })
        // A later snapshot from the core still shows the place; the title stays hidden.
        source.value = CoreSnapshot(library = listOf(entry, other.copy(positionMs = 40_000)))
        assertFalse(shown("kitsu:123").canResume)
        model.commitClearProgress()
        val sent = commands.filterIsInstance<CoreCommand.ClearProgress>().single()
        assertEquals("series" to "kitsu:123", sent.type to sent.id)
        assertNull(model.state.value.clearedProgress)
    }

    @Test fun undoPutsTheTitleBackAndNeverClearsIt() {
        model.clearProgress(entry)
        model.undoClearProgress()
        assertNull(model.state.value.clearedProgress)
        assertTrue(shown("kitsu:123").canResume)
        assertEquals(90_000, shown("kitsu:123").positionMs)
        model.commitClearProgress()
        assertTrue(commands.none { it is CoreCommand.ClearProgress })
    }

    @Test fun removingASecondTitleCommitsTheFirst() {
        model.clearProgress(entry)
        model.clearProgress(other)
        assertEquals(listOf("kitsu:123"), commands.filterIsInstance<CoreCommand.ClearProgress>().map { it.id })
        assertEquals(other, model.state.value.clearedProgress)
        assertFalse(shown("kitsu:123").canResume)
        assertFalse(shown("tt1").canResume)
    }

    @Test fun onlyOneUndoIsOfferedAtATime() {
        model.setLibrary("movie", "tt1", false)
        assertNotNull(model.state.value.removedFromLibrary)
        model.clearProgress(entry)
        assertNull("the library Undo gives way", model.state.value.removedFromLibrary)
        model.setLibrary("movie", "tt1", false)
        assertEquals("the pending clear is kept, not lost", listOf("kitsu:123"),
            commands.filterIsInstance<CoreCommand.ClearProgress>().map { it.id })
        assertNull(model.state.value.clearedProgress)
    }
}
