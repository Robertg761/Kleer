@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package app.kleer.player

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.playback.PlaybackOptions
import app.kleer.playback.PlaybackPreferences
import app.kleer.playback.TimeDisplay
import app.kleer.playback.VideoFit
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackPreferenceAndroidTest {
    @Test fun preferencesSurviveClosingAndReopeningTheProductionDataStore() = runBlocking<Unit> {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "playback-preferences-${UUID.randomUUID()}")
        val file = File(root, "playback.preferences_pb")
        val ownerJob = SupervisorJob()
        var reopenedOwnerJob: Job? = null
        var ownsRoot = false
        try {
            ownsRoot = root.mkdir()
            assertTrue("Could not create owned preference fixture directory", ownsRoot)
            val expected = PlaybackPreferences(
                options = PlaybackOptions(speed = 1.1f, videoFit = VideoFit.CROP),
                seekStepMs = 20_000,
                progressiveSeeking = false,
                subtitlesOnSkipBack = true,
                timeDisplay = TimeDisplay.FINISH_TIME,
            )
            val store = DataStorePlaybackPreferenceStore(createPlaybackPreferenceDataStore(
                file, CoroutineScope(ownerJob + Dispatchers.IO),
            ))
            assertEquals(PlaybackPreferences(), store.load().getOrThrow())
            store.save(expected).getOrThrow()
            assertEquals(expected, store.load().getOrThrow())

            // Release the first file owner before constructing a fresh DataStore for the same file.
            ownerJob.cancelAndJoin()
            val reopenJob = SupervisorJob()
            reopenedOwnerJob = reopenJob
            val reopened = DataStorePlaybackPreferenceStore(createPlaybackPreferenceDataStore(
                file, CoroutineScope(reopenJob + Dispatchers.IO),
            ))
            assertEquals(expected, reopened.load().getOrThrow())
        } finally {
            withContext(NonCancellable) {
                ownerJob.cancelAndJoin()
                reopenedOwnerJob?.cancelAndJoin()
                if (ownsRoot) assertTrue("Could not delete owned preference fixture directory", root.deleteRecursively())
            }
        }
    }
}
