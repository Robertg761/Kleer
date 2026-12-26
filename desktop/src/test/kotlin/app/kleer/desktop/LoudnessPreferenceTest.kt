package app.kleer.desktop

import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackOptions
import app.kleer.playback.PlaybackPreferences
import app.kleer.player.DataStorePlaybackPreferenceStore
import app.kleer.player.PlaybackSettingsCoordinator
import app.kleer.player.createPlaybackPreferenceDataStore
import app.kleer.ui.toggleLoudnessEqualization
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class LoudnessPreferenceTest {
    @Test fun settingsAndTheShortcutShareTheSavedChoiceWithoutChangingOtherPreferences() = runBlocking {
        val dir = createTempDirectory().toFile()
        val file = File(dir, "playback.preferences_pb")
        suspend fun reopen(block: (PlaybackController) -> Unit) {
            val job = Job()
            val scope = CoroutineScope(coroutineContext + job)
            val controller = PlaybackController(scope, { error("no playback") }, { error("no core") })
            val store = DataStorePlaybackPreferenceStore(createPlaybackPreferenceDataStore(file, CoroutineScope(job + Dispatchers.IO)))
            val saved = MutableStateFlow<PlaybackPreferences?>(null)
            val settings = PlaybackSettingsCoordinator(scope, controller.state.map { it.preferences },
                { controller.state.value.preferences }, controller::updatePreferences, store::load,
                { value -> store.save(value).onSuccess { saved.value = value } })
            try {
                settings.initialize().await()
                val initial = controller.state.value.preferences
                block(controller)
                val expected = controller.state.value.preferences
                if (initial != expected) withTimeout(10_000) { saved.first { it == expected } }
            } finally { job.cancelAndJoin() }
        }
        try {
            val original = PlaybackPreferences(options = PlaybackOptions(speed = 1.25f, preferredAudioLanguage = "fr"))
            reopen { controller ->
                assertFalse(controller.state.value.preferences.options.clearerVoices)
                controller.updatePreferences(original)
                controller.toggleLoudnessEqualization()
            }
            reopen { controller ->
                val loaded = controller.state.value.preferences
                assertEquals(original.copy(options = original.options.copy(clearerVoices = true)), loaded)
                controller.toggleLoudnessEqualization()
                assertEquals(original, controller.state.value.preferences)
            }
            reopen { controller -> assertEquals(original, controller.state.value.preferences) }
        } finally { dir.deleteRecursively() }
    }
}
