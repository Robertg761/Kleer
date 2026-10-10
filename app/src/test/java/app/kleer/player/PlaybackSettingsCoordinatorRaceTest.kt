package app.kleer.player

import app.kleer.playback.PlaybackOptions
import app.kleer.playback.PlaybackPreferences
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

/** Distinguish the synchronous controller snapshot from its delayed flow notification.
 * The queue models a completed read continuation running before the already-queued mapper. */
class PlaybackSettingsCoordinatorRaceTest {
    @Test fun queuedInitialReadCannotOverwriteAnActualDecisionBeforeItsNotificationArrives() {
        withFixture { fixture ->
            val gate = CompletableDeferred<Unit>()
            fixture.readGate = gate
            val initial = fixture.coordinator.initialize()
            fixture.dispatcher.runNext() // Initial read captures the old disk snapshot and suspends.
            assertFalse(initial.isCompleted)
            gate.complete(Unit) // Queue the read continuation first.
            val chosen = PlaybackPreferences(options = PlaybackOptions(speed = 1.1f))
            fixture.actual = chosen
            fixture.queueCurrentNotification() // Its mapper must run after the read continuation.
            assertEquals(chosen, fixture.actual)
            assertEquals("Precondition: mapper has not observed the choice", PlaybackPreferences(), fixture.notifications.value)
            fixture.dispatcher.runNext()
            assertEquals("The synchronous controller decision must survive", chosen, fixture.actual)
            assertTrue(initial.isCompleted)
            fixture.dispatcher.runUntilIdle()
            assertEquals(chosen, fixture.persisted)
            assertTrue(fixture.applied.isEmpty())
        }
    }

    @Test fun queuedReadRetryCannotOverwriteAnActualDecisionBeforeItsNotificationArrives() {
        withFixture { fixture ->
            fixture.readFailure = IOException("initial read unavailable")
            fixture.coordinator.initialize()
            fixture.dispatcher.runUntilIdle()
            assertTrue(fixture.coordinator.state.value.ready)
            assertNotNull(fixture.coordinator.state.value.readFailure)
            fixture.readFailure = null
            val gate = CompletableDeferred<Unit>()
            fixture.readGate = gate
            val retry = fixture.coordinator.retryRead()
            fixture.dispatcher.runNext() // Retry captures the old snapshot and suspends.
            assertTrue(fixture.coordinator.state.value.reading)
            gate.complete(Unit)
            val chosen = PlaybackPreferences(seekStepMs = 60_000)
            fixture.actual = chosen
            fixture.queueCurrentNotification()
            assertEquals(chosen, fixture.actual)
            assertEquals("Precondition: retry notification still lags", PlaybackPreferences(), fixture.notifications.value)
            fixture.dispatcher.runNext()
            assertEquals("Retry must consult the actual controller snapshot", chosen, fixture.actual)
            assertTrue(retry!!.isCompleted)
            fixture.dispatcher.runUntilIdle()
            assertEquals(chosen, fixture.persisted)
            assertNull(fixture.coordinator.state.value.readFailure)
            assertTrue(fixture.applied.isEmpty())
        }
    }

    @Test fun lateStaleNotificationCannotReacceptAnOlderChoiceAfterTheLatestWasSaved() {
        withFixture { fixture ->
            fixture.coordinator.initialize()
            fixture.dispatcher.runUntilIdle()
            val earlier = PlaybackPreferences(options = PlaybackOptions(speed = 1.1f))
            fixture.actual = earlier
            fixture.queueCurrentNotification()
            fixture.dispatcher.runUntilIdle()
            assertEquals(earlier, fixture.persisted)
            val latest = PlaybackPreferences(options = PlaybackOptions(speed = 1.25f), seekStepMs = 30_000)
            fixture.actual = latest
            fixture.queueCurrentNotification()
            fixture.dispatcher.runUntilIdle()
            assertEquals(latest, fixture.persisted)
            val writes = fixture.writes.size
            // Deliver an older observed payload after the authoritative latest value was accepted.
            fixture.scope.launch { fixture.notifications.value = earlier }
            fixture.dispatcher.runUntilIdle()
            assertEquals("A delayed notification is not an authoritative snapshot", latest, fixture.persisted)
            assertEquals(latest, fixture.actual)
            assertEquals(writes, fixture.writes.size)
        }
    }

    @Test fun synchronousCorrectionBackToInitialValueIsSavedEvenWithoutANotification() {
        withFixture { fixture ->
            val initial = PlaybackPreferences()
            val loaded = PlaybackPreferences(options = PlaybackOptions(speed = 1.75f))
            fixture.persisted = loaded
            fixture.afterApply = {
                fixture.actual = initial
                assertEquals("Precondition: notification still contains the original snapshot", initial, fixture.notifications.value)
            }
            fixture.coordinator.initialize()
            fixture.dispatcher.runUntilIdle()
            assertEquals(initial, fixture.actual)
            assertEquals("Equal notification value produces no flow emission", initial, fixture.notifications.value)
            assertEquals("The synchronous correction must survive restart", initial, fixture.persisted)
            assertEquals(listOf(loaded), fixture.applied)
            assertTrue(fixture.coordinator.state.value.ready)
        }
    }

    private fun withFixture(block: (Fixture) -> Unit) {
        val fixture = Fixture()
        try { block(fixture) } finally {
            fixture.scope.cancel()
            fixture.dispatcher.runUntilIdle()
        }
    }

    private class Fixture {
        val dispatcher = QueueDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var actual = PlaybackPreferences()
        val notifications = MutableStateFlow(PlaybackPreferences())
        var persisted = PlaybackPreferences(options = PlaybackOptions(speed = 1.75f), seekStepMs = 5_000)
        var readGate: CompletableDeferred<Unit>? = null
        var readFailure: Throwable? = null
        val applied = mutableListOf<PlaybackPreferences>()
        var afterApply: (PlaybackPreferences) -> Unit = {}
        val writes = mutableListOf<PlaybackPreferences>()
        val coordinator = PlaybackSettingsCoordinator(
            scope, notifications, { actual }, { loaded ->
                applied += loaded
                actual = loaded
                afterApply(loaded)
                queueCurrentNotification()
            }, {
                val captured = readFailure?.let { Result.failure<PlaybackPreferences>(it) }
                    ?: Result.success(persisted)
                readGate?.await()
                captured
            }, { saved ->
                writes += saved
                persisted = saved
                Result.success(Unit)
            },
        )

        fun queueCurrentNotification() {
            scope.launch { notifications.value = actual }
        }
    }

    /** FIFO scheduling only, without clocks, sleeps, Android or coroutines-test dependencies. */
    private class QueueDispatcher : CoroutineDispatcher() {
        private val pending = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        fun runNext() {
            check(pending.isNotEmpty()) { "Expected a queued continuation" }
            pending.removeFirst().run()
        }
        fun runUntilIdle() {
            var turns = 0
            while (pending.isNotEmpty()) {
                check(++turns <= 100) { "Coroutine queue did not become idle" }
                runNext()
            }
        }
    }
}
