package app.kleer

import org.junit.Assert.*
import org.junit.Test

/** Issue #23: a failed start says what went wrong, and never blames the connection (opening needs none). */
class StartupProblemTest {
    private val plenty = 2L * 1024 * 1024 * 1024

    @Test fun theFailingStepDecidesTheMessage() {
        assertEquals(StartupProblem.Library, startupProblem(StartupProblem.Library, plenty))
        assertEquals(StartupProblem.Settings, startupProblem(StartupProblem.Settings, plenty))
        assertEquals(StartupProblem.Other, startupProblem(StartupProblem.Other, plenty))
    }

    @Test fun aNearlyFullDeviceExplainsAnyFailure() {
        StartupProblem.entries.forEach { assertEquals(StartupProblem.LowStorage, startupProblem(it, 10L * 1024 * 1024)) }
        // Free space that couldn't be read says nothing about storage.
        assertEquals(StartupProblem.Library, startupProblem(StartupProblem.Library, -1L))
    }

    @Test fun messagesDifferByCauseAndNeverMentionTheConnection() {
        listOf(true, false).forEach { tv ->
            val messages = StartupProblem.entries.map { startupMessage(it, tv) }
            assertEquals(messages.size, messages.distinct().size)
            messages.forEach { assertFalse(it, it.contains("connection", ignoreCase = true) || it.contains("internet", ignoreCase = true)) }
        }
        assertTrue(startupMessage(StartupProblem.LowStorage, true).contains("TV"))
        assertTrue(startupMessage(StartupProblem.LowStorage, false).contains("phone"))
    }
}
