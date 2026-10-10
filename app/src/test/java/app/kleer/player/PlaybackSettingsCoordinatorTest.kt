package app.kleer.player

import app.kleer.playback.PlaybackOptions
import app.kleer.playback.PlaybackPreferences
import app.kleer.playback.TimeDisplay
import app.kleer.playback.VideoFit
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

/** The real coordinator talks to a small gated persistence boundary and a controller-like flow.
 * Gates control completion; no Android, wall-clock delays, compiler, or device is required here. */
class PlaybackSettingsCoordinatorTest {
    @Test fun startupCannotPublishPlaybackReadyBeforeStoredPreferencesAreApplied() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(options = PlaybackOptions(1.5f, VideoFit.CROP))) { fixture ->
            val gate = CompletableDeferred<Unit>()
            fixture.store.readGate = gate
            val first = fixture.coordinator.initialize()
            assertFalse("Startup must await storage", first.isCompleted)
            assertTrue(fixture.coordinator.state.value.reading)
            assertFalse(fixture.coordinator.state.value.ready)
            assertEquals(PlaybackPreferences(), fixture.preferences.value)
            gate.complete(Unit)
            withTimeout(1_000) { first.await() }
            assertEquals(1.5f, fixture.preferences.value.options.speed, 0f)
            assertEquals(VideoFit.CROP, fixture.preferences.value.options.videoFit)
            assertTrue(fixture.coordinator.state.value.ready)
            assertFalse(fixture.coordinator.state.value.reading)
        }
    }

    @Test fun activityRecreationReusesOneInitializationAndCannotReloadOlderStoredValues() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(seekStepMs = 5_000)) { fixture ->
            val first = fixture.start()
            fixture.preferences.value = PlaybackPreferences(seekStepMs = 60_000)
            yield()
            assertEquals(60_000L, fixture.store.persisted.seekStepMs)
            assertSame(first, fixture.coordinator.initialize())
            assertSame(first, fixture.coordinator.initialize())
            assertEquals(1, fixture.store.reads)
            assertEquals(60_000L, fixture.preferences.value.seekStepMs)
        }
    }

    @Test fun cancellingOneActivityAwaitDoesNotCancelTheApplicationLoad() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(timeDisplay = TimeDisplay.REMAINING)) { fixture ->
            val gate = CompletableDeferred<Unit>()
            fixture.store.readGate = gate
            val shared = fixture.coordinator.initialize()
            assertFalse(shared.isCompleted)
            val activity = async { shared.await() }
            yield()
            activity.cancelAndJoin()
            assertFalse(shared.isCancelled)
            gate.complete(Unit)
            withTimeout(1_000) { fixture.coordinator.initialize().await() }
            assertTrue(fixture.coordinator.state.value.ready)
            assertEquals(TimeDisplay.REMAINING, fixture.preferences.value.timeDisplay)
            assertEquals(1, fixture.store.reads)
        }
    }

    @Test fun successfulInitialLoadDoesNotWriteItsOwnSnapshotBackToStorage() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(options = PlaybackOptions(speed = 1.75f))) { fixture ->
            fixture.start()
            yield()
            assertEquals(1.75f, fixture.preferences.value.options.speed, 0f)
            assertTrue(fixture.store.writes.isEmpty())
        }
    }

    @Test fun failedInitialReadAllowsDefaultsWithAReadWarningWithoutOverwritingStorage() = runBlocking<Unit> {
        val original = PlaybackPreferences(seekStepMs = 30_000)
        withFixture(original) { fixture ->
            val failure = IOException("read unavailable")
            fixture.store.readFailure = failure
            fixture.start()
            yield()
            assertEquals(PlaybackPreferences(), fixture.preferences.value)
            assertSame(failure, fixture.coordinator.state.value.readFailure)
            assertNull(fixture.coordinator.state.value.saveFailure)
            assertTrue(fixture.store.writes.isEmpty())
            assertEquals(original, fixture.store.persisted)
            assertSame(fixture.coordinator.initialize(), fixture.coordinator.initialize())
            assertEquals(1, fixture.store.reads)
        }
    }

    @Test fun explicitReadRetryRecoversTheStoredSnapshotWithoutAnAutomaticSave() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(options = PlaybackOptions(videoFit = VideoFit.STRETCH))) { fixture ->
            fixture.store.readFailure = IOException("read unavailable")
            fixture.start()
            assertNotNull(fixture.coordinator.state.value.readFailure)
            fixture.store.readFailure = null
            withTimeout(1_000) { fixture.coordinator.retryRead()?.join() }
            assertNull(fixture.coordinator.state.value.readFailure)
            assertEquals(VideoFit.STRETCH, fixture.preferences.value.options.videoFit)
            assertTrue(fixture.store.writes.isEmpty())
            assertEquals(2, fixture.store.reads)
        }
    }

    @Test fun retryWhileInitialReadIsPendingSharesTheExistingReadInsteadOfStartingAnother() = runBlocking<Unit> {
        withFixture() { fixture ->
            val gate = CompletableDeferred<Unit>()
            fixture.store.readGate = gate
            val initial = fixture.coordinator.initialize()
            assertFalse(initial.isCompleted)
            assertSame(initial, fixture.coordinator.retryRead())
            assertSame(initial, fixture.coordinator.retryRead())
            assertEquals(1, fixture.store.reads)
            gate.complete(Unit)
            withTimeout(1_000) { initial.await() }
            assertNull(fixture.coordinator.retryRead())
        }
    }

    @Test fun decisionDuringInitialReadWinsOverTheOlderLoadedSnapshot() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(seekStepMs = 5_000)) { fixture ->
            val gate = CompletableDeferred<Unit>()
            fixture.store.readGate = gate
            val initial = fixture.coordinator.initialize()
            assertFalse(initial.isCompleted)
            val chosen = PlaybackPreferences(seekStepMs = 60_000)
            fixture.preferences.value = chosen
            yield()
            gate.complete(Unit)
            withTimeout(1_000) { initial.await() }
            yield()
            assertEquals(chosen, fixture.preferences.value)
            assertEquals(chosen, fixture.store.persisted)
            assertTrue(fixture.applied.none { it.seekStepMs == 5_000L })
        }
    }

    @Test fun decisionAfterFailedReadWinsOverAnAlreadyRunningStaleRetry() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(seekStepMs = 5_000)) { fixture ->
            fixture.store.readFailure = IOException("read unavailable")
            fixture.start()
            fixture.store.readFailure = null
            val gate = CompletableDeferred<Unit>()
            fixture.store.readGate = gate
            val retry = fixture.coordinator.retryRead()
            assertNotNull(retry)
            assertTrue(fixture.coordinator.state.value.reading)
            val chosen = PlaybackPreferences(seekStepMs = 60_000, progressiveSeeking = false)
            fixture.preferences.value = chosen
            yield()
            gate.complete(Unit)
            withTimeout(1_000) { retry!!.join() }
            yield()
            assertEquals(chosen, fixture.preferences.value)
            assertEquals(chosen, fixture.store.persisted)
            assertNull(fixture.coordinator.state.value.readFailure)
            assertTrue(fixture.applied.none { it.seekStepMs == 5_000L })
        }
    }

    @Test fun successfulReadRetryAfterAUserDecisionCannotRestoreTheOlderStoredSnapshot() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(seekStepMs = 5_000)) { fixture ->
            fixture.store.readFailure = IOException("read unavailable")
            fixture.start()
            // A failed save leaves the old disk snapshot available to the later read retry.
            fixture.store.saveFailure = IOException("save unavailable")
            val chosen = PlaybackPreferences(seekStepMs = 60_000)
            fixture.preferences.value = chosen
            yield()
            assertNotNull(fixture.coordinator.state.value.saveFailure)
            fixture.store.readFailure = null
            withTimeout(1_000) { fixture.coordinator.retryRead()?.join() }
            assertEquals(chosen, fixture.preferences.value)
            assertEquals(5_000L, fixture.store.persisted.seekStepMs)
            assertNull(fixture.coordinator.state.value.readFailure)
            assertNotNull(fixture.coordinator.state.value.saveFailure)
        }
    }

    @Test fun acceptedExternalNonmenuSpeedIsPersistedWithoutApplyingItBackToTheController() = runBlocking<Unit> {
        withFixture() { fixture ->
            fixture.start()
            val applicationsAfterLoad = fixture.applied.size
            fixture.preferences.value = PlaybackPreferences(options = PlaybackOptions(speed = 1.1f))
            yield()
            assertEquals(1.1f, fixture.store.persisted.options.speed, 0f)
            assertEquals(applicationsAfterLoad, fixture.applied.size)
        }
    }

    @Test fun immediateExternalCorrectionDuringLoadedSnapshotApplicationIsSavedRatherThanSuppressed() = runBlocking<Unit> {
        withFixture(PlaybackPreferences(options = PlaybackOptions(speed = 1.75f))) { fixture ->
            fixture.afterApply = { loaded ->
                fixture.preferences.value = loaded.copy(options = loaded.options.copy(speed = 1.1f))
            }
            fixture.start()
            yield()
            assertEquals(1.1f, fixture.preferences.value.options.speed, 0f)
            assertEquals(1.1f, fixture.store.persisted.options.speed, 0f)
            assertEquals(listOf(1.75f), fixture.applied.map { it.options.speed })
            assertTrue(fixture.store.writes.none { it.options.speed == 1.75f })
        }
    }

    @Test fun rapidChoicesUseSerializedWritesAndTheLatestAcceptedSnapshotWins() = runBlocking<Unit> {
        withFixture() { fixture ->
            fixture.start()
            val gate = CompletableDeferred<Unit>()
            fixture.store.saveGate = gate
            fixture.preferences.value = PlaybackPreferences(options = PlaybackOptions(speed = 1.5f))
            yield()
            assertEquals(1, fixture.store.activeWrites)
            fixture.preferences.value = PlaybackPreferences(options = PlaybackOptions(1.5f, VideoFit.CROP))
            yield()
            val latest = PlaybackPreferences(options = PlaybackOptions(1.1f, VideoFit.CROP), seekStepMs = 60_000)
            fixture.preferences.value = latest
            yield()
            assertEquals(1, fixture.store.activeWrites)
            assertEquals(1, fixture.store.maximumActiveWrites)
            assertTrue(fixture.coordinator.state.value.saving)
            fixture.store.saveGate = null
            gate.complete(Unit)
            yield()
            assertEquals(latest, fixture.store.persisted)
            assertEquals(latest, fixture.store.writes.last())
            assertEquals(1, fixture.store.maximumActiveWrites)
            assertFalse(fixture.coordinator.state.value.saving)
        }
    }

    @Test fun failedSaveRetainsTheChoiceAndExplicitRetrySavesTheLatestSnapshot() = runBlocking<Unit> {
        withFixture() { fixture ->
            fixture.start()
            val failure = IOException("save unavailable")
            fixture.store.saveFailure = failure
            fixture.preferences.value = PlaybackPreferences(timeDisplay = TimeDisplay.FINISH_TIME)
            yield()
            assertSame(failure, fixture.coordinator.state.value.saveFailure)
            assertEquals(TimeDisplay.FINISH_TIME, fixture.preferences.value.timeDisplay)
            assertEquals(TimeDisplay.ELAPSED_TOTAL, fixture.store.persisted.timeDisplay)
            fixture.preferences.value = PlaybackPreferences(timeDisplay = TimeDisplay.FINISH_TIME, seekStepMs = 30_000)
            yield()
            fixture.store.saveFailure = null
            fixture.coordinator.retrySave()
            yield()
            assertNull(fixture.coordinator.state.value.saveFailure)
            assertEquals(30_000L, fixture.store.persisted.seekStepMs)
            assertEquals(TimeDisplay.FINISH_TIME, fixture.store.persisted.timeDisplay)
        }
    }

    @Test fun pendingOlderSaveSuccessCannotClearANewerReadFailure() = runBlocking<Unit> {
        withFixture() { fixture ->
            fixture.store.readFailure = IOException("initial read unavailable")
            fixture.start()
            val gate = CompletableDeferred<Unit>()
            fixture.store.saveGate = gate
            fixture.preferences.value = PlaybackPreferences(seekStepMs = 60_000)
            yield()
            assertEquals(1, fixture.store.activeWrites)
            val newerReadFailure = IOException("new read failure")
            fixture.store.readFailure = newerReadFailure
            withTimeout(1_000) { fixture.coordinator.retryRead()?.join() }
            assertSame(newerReadFailure, fixture.coordinator.state.value.readFailure)
            fixture.store.saveGate = null
            gate.complete(Unit)
            yield()
            assertSame(newerReadFailure, fixture.coordinator.state.value.readFailure)
            assertNull(fixture.coordinator.state.value.saveFailure)
            assertEquals(60_000L, fixture.store.persisted.seekStepMs)
        }
    }

    @Test fun equalPreferenceSnapshotsDoNotCreateExtraWrites() = runBlocking<Unit> {
        withFixture() { fixture ->
            fixture.start()
            fixture.preferences.value = PlaybackPreferences(seekStepMs = 30_000)
            yield()
            assertEquals(30_000L, fixture.store.persisted.seekStepMs)
            val writes = fixture.store.writes.size
            fixture.preferences.value = PlaybackPreferences(seekStepMs = 30_000)
            yield()
            assertEquals(writes, fixture.store.writes.size)
        }
    }

    private suspend fun withFixture(
        stored: PlaybackPreferences = PlaybackPreferences(),
        block: suspend (Fixture) -> Unit,
    ) {
        val fixture = Fixture(stored)
        try { block(fixture) } finally { fixture.job.cancelAndJoin() }
    }

    private class Fixture(stored: PlaybackPreferences) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        val store = GatedStore(stored)
        val preferences = MutableStateFlow(PlaybackPreferences())
        val applied = mutableListOf<PlaybackPreferences>()
        var afterApply: (PlaybackPreferences) -> Unit = {}
        val coordinator = PlaybackSettingsCoordinator(scope, preferences, { preferences.value }, { loaded ->
            applied += loaded
            preferences.value = loaded
            afterApply(loaded)
        }, store::load, store::save)

        suspend fun start() = coordinator.initialize().also { initial ->
            withTimeout(1_000) { initial.await() }
            assertTrue("Initialization must publish ready", coordinator.state.value.ready)
        }
    }

    /** Captures each read at its start, modeling a valid but stale asynchronous snapshot. */
    private class GatedStore(var persisted: PlaybackPreferences) {
        var reads = 0
        var readGate: CompletableDeferred<Unit>? = null
        var readFailure: Throwable? = null
        var saveGate: CompletableDeferred<Unit>? = null
        var saveFailure: Throwable? = null
        val writes = mutableListOf<PlaybackPreferences>()
        var activeWrites = 0
        var maximumActiveWrites = 0

        suspend fun load(): Result<PlaybackPreferences> {
            reads++
            val captured = readFailure?.let { Result.failure<PlaybackPreferences>(it) }
                ?: Result.success(persisted)
            val gate = readGate
            gate?.await()
            return captured
        }

        suspend fun save(value: PlaybackPreferences): Result<Unit> {
            writes += value
            activeWrites++
            maximumActiveWrites = maxOf(maximumActiveWrites, activeWrites)
            val failure = saveFailure
            val gate = saveGate
            return try {
                gate?.await()
                if (failure != null) Result.failure(failure)
                else { persisted = value; Result.success(Unit) }
            } finally { activeWrites-- }
        }
    }
}
