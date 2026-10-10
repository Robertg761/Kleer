package app.kleer.player

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.playback.PlaybackOptions
import app.kleer.playback.PlaybackPreferences
import app.kleer.playback.TimeDisplay
import app.kleer.playback.VideoFit
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

class DataStorePlaybackPreferenceStore(private val dataStore: DataStore<Preferences>) {
    suspend fun load(): Result<PlaybackPreferences> = try {
        Result.success(decode(dataStore.data.first()))
    } catch (failure: IOException) {
        Result.failure(failure)
    }

    suspend fun save(preferences: PlaybackPreferences): Result<Unit> = try {
        dataStore.edit { stored ->
            stored[speedKey] = preferences.options.speed
            stored[videoFitKey] = preferences.options.videoFit.name
            stored[seekStepKey] = preferences.seekStepMs
            stored[progressiveSeekingKey] = preferences.progressiveSeeking
            stored[timeDisplayKey] = preferences.timeDisplay.name
        }
        Result.success(Unit)
    } catch (failure: IOException) {
        Result.failure(failure)
    }

    private fun decode(stored: Preferences): PlaybackPreferences {
        val defaults = PlaybackPreferences()
        // Read untyped values before safe casts: a key's persisted type may differ from today's
        // schema. Typed operator-get would throw before a corrupt field could use its default.
        val values = stored.asMap()
        val videoFit = VideoFit.entries.firstOrNull { it.name == values[videoFitKey] }
            ?: defaults.options.videoFit
        val options = try {
            PlaybackOptions(values[speedKey] as? Float ?: defaults.options.speed, videoFit)
        } catch (_: IllegalArgumentException) {
            PlaybackOptions(videoFit = videoFit)
        }
        val timeDisplay = TimeDisplay.entries.firstOrNull { it.name == values[timeDisplayKey] }
            ?: defaults.timeDisplay
        val validFields = PlaybackPreferences(
            options = options,
            progressiveSeeking = values[progressiveSeekingKey] as? Boolean ?: defaults.progressiveSeeking,
            timeDisplay = timeDisplay,
        )
        return try {
            validFields.copy(seekStepMs = values[seekStepKey] as? Long ?: defaults.seekStepMs)
        } catch (_: IllegalArgumentException) {
            validFields
        }
    }

    private companion object {
        val speedKey = floatPreferencesKey("playback_speed")
        val videoFitKey = stringPreferencesKey("playback_video_fit")
        val seekStepKey = longPreferencesKey("playback_seek_step_ms")
        val progressiveSeekingKey = booleanPreferencesKey("playback_progressive_seeking")
        val timeDisplayKey = stringPreferencesKey("playback_time_display")
    }
}

/** The application owns a single instance per file and keeps its scope alive while in use. */
internal fun createPlaybackPreferenceDataStore(
    file: File,
    scope: CoroutineScope,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    scope = scope,
    produceFile = { file },
)
