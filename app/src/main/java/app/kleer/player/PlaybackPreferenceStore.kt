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
import app.kleer.playback.IntroSkipMode
import app.kleer.playback.PlaybackOptions
import app.kleer.playback.PlaybackPreferences
import app.kleer.playback.ResumeRewind
import app.kleer.playback.SubtitleSize
import app.kleer.playback.SubtitleStyle
import app.kleer.playback.TimeDisplay
import app.kleer.playback.VideoFit
import app.kleer.playback.normalizePlaybackLanguage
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
            stored[seekPreviewsKey] = preferences.seekPreviews
            stored[progressiveSeekingKey] = preferences.progressiveSeeking
            stored[timeDisplayKey] = preferences.timeDisplay.name
            stored[introSkipModeKey] = preferences.skipIntros.name
            // Still written, so a build from before the three choices reads its nearest one (a button for "by themselves").
            stored[skipIntrosKey] = preferences.skipIntros != IntroSkipMode.OFF
            stored[resumeRewindKey] = preferences.resumeRewindMs
            stored[subtitlesOnSkipBackKey] = preferences.subtitlesOnSkipBack
            normalizePlaybackLanguage(preferences.options.preferredAudioLanguage)?.let { stored[audioLanguageKey] = it }
                ?: stored.remove(audioLanguageKey)
            normalizePlaybackLanguage(preferences.options.preferredSubtitleLanguage)?.let { stored[subtitleLanguageKey] = it }
                ?: stored.remove(subtitleLanguageKey)
            stored[subtitlesEnabledKey] = preferences.options.subtitlesEnabled
            stored[subtitleSizeKey] = preferences.options.subtitleSize.name
            stored[subtitleStyleKey] = preferences.options.subtitleStyle.name
            stored[clearerVoicesKey] = preferences.options.clearerVoices
            preferences.preferredAddonKey?.let { stored[preferredAddonKey] = it } ?: stored.remove(preferredAddonKey)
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
        val options = PlaybackOptions(
            speed = (values[speedKey] as? Float)?.takeIf { it.isFinite() && it > 0f } ?: defaults.options.speed,
            videoFit = videoFit,
            preferredAudioLanguage = normalizePlaybackLanguage(values[audioLanguageKey] as? String),
            preferredSubtitleLanguage = normalizePlaybackLanguage(values[subtitleLanguageKey] as? String),
            subtitlesEnabled = values[subtitlesEnabledKey] as? Boolean ?: defaults.options.subtitlesEnabled,
            subtitleSize = SubtitleSize.entries.firstOrNull { it.name == values[subtitleSizeKey] } ?: defaults.options.subtitleSize,
            subtitleStyle = SubtitleStyle.entries.firstOrNull { it.name == values[subtitleStyleKey] } ?: defaults.options.subtitleStyle,
            clearerVoices = values[clearerVoicesKey] as? Boolean ?: defaults.options.clearerVoices,
        )
        val timeDisplay = TimeDisplay.entries.firstOrNull { it.name == values[timeDisplayKey] }
            ?: defaults.timeDisplay
        val validFields = PlaybackPreferences(
            options = options,
            seekPreviews = values[seekPreviewsKey] as? Boolean ?: defaults.seekPreviews,
            progressiveSeeking = values[progressiveSeekingKey] as? Boolean ?: defaults.progressiveSeeking,
            timeDisplay = timeDisplay,
            skipIntros = introSkipMode(values[introSkipModeKey], values[skipIntrosKey]) ?: defaults.skipIntros,
            resumeRewindMs = (values[resumeRewindKey] as? Long)?.takeIf { it in ResumeRewind.CHOICES } ?: defaults.resumeRewindMs,
            subtitlesOnSkipBack = values[subtitlesOnSkipBackKey] as? Boolean ?: defaults.subtitlesOnSkipBack,
            preferredAddonKey = (values[preferredAddonKey] as? String)?.takeIf { addonIdentity.matches(it) },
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
        val seekPreviewsKey = booleanPreferencesKey("playback_seek_previews")
        val progressiveSeekingKey = booleanPreferencesKey("playback_progressive_seeking")
        val timeDisplayKey = stringPreferencesKey("playback_time_display")
        val skipIntrosKey = booleanPreferencesKey("playback_skip_intros")
        val introSkipModeKey = stringPreferencesKey("playback_intro_skip_mode")
        val resumeRewindKey = longPreferencesKey("playback_resume_rewind_ms")
        // Older builds wrote the default On with every save, so that key cannot establish an opt-in.
        val subtitlesOnSkipBackKey = booleanPreferencesKey("playback_subtitles_on_skip_back_opt_in")
        val audioLanguageKey = stringPreferencesKey("playback_audio_language")
        val subtitleLanguageKey = stringPreferencesKey("playback_subtitle_language")
        val subtitlesEnabledKey = booleanPreferencesKey("playback_subtitles_enabled")
        val subtitleSizeKey = stringPreferencesKey("playback_subtitle_size")
        val subtitleStyleKey = stringPreferencesKey("playback_subtitle_style")
        val clearerVoicesKey = booleanPreferencesKey("playback_clearer_voices")
        val preferredAddonKey = stringPreferencesKey("playback_preferred_addon_key")
        val addonIdentity = Regex("[0-9a-f]{64}")
    }
}

/**
 * The intros and recaps choice. Before the three-way key existed the choice was a switch, whose on was the button and
 * off was off, so someone who never picks again keeps exactly what they had. This build always writes both in step, so
 * when they disagree an older build changed the switch later: the switch is the newer word and is followed (on keeps
 * the three-way choice if it was on, else the button).
 */
internal fun introSkipMode(stored: Any?, legacySwitch: Any?): IntroSkipMode? {
    val mode = IntroSkipMode.entries.firstOrNull { it.name == stored }
    val legacy = (legacySwitch as? Boolean)?.let { if (it) IntroSkipMode.BUTTON else IntroSkipMode.OFF }
    if (mode == null || legacy == null) return mode ?: legacy
    return if ((mode != IntroSkipMode.OFF) == (legacy != IntroSkipMode.OFF)) mode else legacy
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
