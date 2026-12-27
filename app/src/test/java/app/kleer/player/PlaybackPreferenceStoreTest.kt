package app.kleer.player

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import app.kleer.playback.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackPreferenceStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun languagesSubtitleAppearanceAndOpaqueProviderSurviveReopenedDataStore() = runBlocking<Unit> {
        val file = File(temporary.root, "language-appearance.preferences_pb")
        val expected = PlaybackPreferences(seekPreviews = false, options = PlaybackOptions(speed = 1.25f,
            preferredAudioLanguage = "pt-br", preferredSubtitleLanguage = "en", subtitlesEnabled = false,
            subtitleSize = SubtitleSize.LARGE, subtitleStyle = SubtitleStyle.HIGH_CONTRAST),
            preferredAddonKey = "0123456789abcdef".repeat(4))
        withDataStore(file) { DataStorePlaybackPreferenceStore(it).save(expected).getOrThrow() }
        withDataStore(file) { assertEquals(expected, DataStorePlaybackPreferenceStore(it).load().getOrThrow()) }
    }

    @Test fun loudnessEqualizationIsOffByDefaultAndKeepsTheOriginalSwitch() = runBlocking<Unit> {
        val file = File(temporary.root, "clearer-voices.preferences_pb")
        withDataStore(file) { assertEquals(false, DataStorePlaybackPreferenceStore(it).load().getOrThrow().options.clearerVoices) }
        val on = PlaybackPreferences(options = PlaybackOptions(clearerVoices = true))
        val originalKey = booleanPreferencesKey("playback_clearer_voices")
        withDataStore(file) { store -> store.edit { it[originalKey] = true } }
        withDataStore(file) { assertEquals(on, DataStorePlaybackPreferenceStore(it).load().getOrThrow()) }
        val off = on.copy(options = on.options.copy(clearerVoices = false))
        withDataStore(file) { DataStorePlaybackPreferenceStore(it).save(off).getOrThrow() }
        withDataStore(file) {
            assertEquals(false, it.data.first()[originalKey])
            assertEquals(off, DataStorePlaybackPreferenceStore(it).load().getOrThrow())
        }
    }

    @Test fun automaticLanguageAndProviderChoicesRemoveOldStoredValues() = runBlocking<Unit> {
        withDataStore { dataStore ->
            val store = DataStorePlaybackPreferenceStore(dataStore)
            store.save(PlaybackPreferences(options = PlaybackOptions(preferredAudioLanguage = "fr", preferredSubtitleLanguage = "en"),
                preferredAddonKey = "a".repeat(64))).getOrThrow()
            assertEquals("fr", dataStore.data.first()[stringPreferencesKey("playback_audio_language")])
            store.save(PlaybackPreferences()).getOrThrow()
            val raw = dataStore.data.first()
            assertNull(raw[stringPreferencesKey("playback_audio_language")])
            assertNull(raw[stringPreferencesKey("playback_subtitle_language")])
            assertNull(raw[stringPreferencesKey("playback_preferred_addon_key")])
            assertEquals(PlaybackPreferences(), store.load().getOrThrow())
        }
    }

    @Test fun invalidNewFieldsDefaultIndividuallyWithoutDroppingValidChoices() = runBlocking<Unit> {
        withDataStore { dataStore ->
            dataStore.edit {
                it[floatPreferencesKey("playback_speed")] = 1.5f
                it[stringPreferencesKey("playback_audio_language")] = "https://private.test/token"
                it[stringPreferencesKey("playback_subtitle_language")] = "pt_BR"
                it[booleanPreferencesKey("playback_subtitles_enabled")] = false
                it[stringPreferencesKey("playback_subtitle_size")] = "UNKNOWN"
                it[stringPreferencesKey("playback_subtitle_style")] = "HIGH_CONTRAST"
                it[stringPreferencesKey("playback_preferred_addon_key")] = "https://private.test/token/manifest.json"
            }
            assertEquals(PlaybackPreferences(options = PlaybackOptions(speed = 1.5f,
                preferredSubtitleLanguage = "pt-br", subtitlesEnabled = false, subtitleStyle = SubtitleStyle.HIGH_CONTRAST)),
                DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow())
        }
    }

    @Test fun wrongNewFieldTypesAndUnknownAppearanceValuesUseDefaults() = runBlocking<Unit> {
        withDataStore { dataStore ->
            dataStore.edit {
                it[intPreferencesKey("playback_audio_language")] = 1
                it[booleanPreferencesKey("playback_subtitle_language")] = true
                it[stringPreferencesKey("playback_subtitles_enabled")] = "false"
                it[intPreferencesKey("playback_subtitle_size")] = 2
                it[stringPreferencesKey("playback_subtitle_style")] = "UNKNOWN"
                it[longPreferencesKey("playback_preferred_addon_key")] = 1L
            }
            assertEquals(PlaybackPreferences(), DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow())
        }
    }

    /** The intros and recaps switch became three choices: what someone had stored before keeps meaning the same. */
    @Test fun anOldSkipIntroSwitchKeepsItsMeaning() = runBlocking<Unit> {
        withDataStore(File(temporary.root, "old-off.preferences_pb")) { dataStore ->
            dataStore.edit { it[booleanPreferencesKey("playback_skip_intros")] = false }
            assertEquals(IntroSkipMode.OFF, DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow().skipIntros)
        }
        withDataStore(File(temporary.root, "old-on.preferences_pb")) { dataStore ->
            dataStore.edit { it[booleanPreferencesKey("playback_skip_intros")] = true }
            assertEquals(IntroSkipMode.BUTTON, DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow().skipIntros)
        }
        withDataStore(File(temporary.root, "never.preferences_pb")) { dataStore ->
            assertEquals(IntroSkipMode.BUTTON, DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow().skipIntros)
        }
    }

    @Test fun theIntroChoiceRoundTripsAndAnOlderBuildsLaterSwitchWins() = runBlocking<Unit> {
        val file = File(temporary.root, "intro-mode.preferences_pb")
        withDataStore(file) { dataStore ->
            val store = DataStorePlaybackPreferenceStore(dataStore)
            store.save(PlaybackPreferences(skipIntros = IntroSkipMode.AUTOMATIC)).getOrThrow()
            val raw = dataStore.data.first()
            assertEquals("AUTOMATIC", raw[stringPreferencesKey("playback_intro_skip_mode")])
            // An older build reads the switch: on, so it shows the button it knows.
            assertEquals(true, raw[booleanPreferencesKey("playback_skip_intros")])
        }
        withDataStore(file) { assertEquals(IntroSkipMode.AUTOMATIC, DataStorePlaybackPreferenceStore(it).load().getOrThrow().skipIntros) }
        withDataStore(file) { dataStore ->
            val store = DataStorePlaybackPreferenceStore(dataStore)
            store.save(PlaybackPreferences(skipIntros = IntroSkipMode.OFF)).getOrThrow()
            assertEquals(false, dataStore.data.first()[booleanPreferencesKey("playback_skip_intros")])
            // An older build switched it back on after this one chose: the switch is the newer word.
            dataStore.edit { it[booleanPreferencesKey("playback_skip_intros")] = true }
            assertEquals(IntroSkipMode.BUTTON, store.load().getOrThrow().skipIntros)
        }
        withDataStore(file) { dataStore ->
            val store = DataStorePlaybackPreferenceStore(dataStore)
            store.save(PlaybackPreferences(skipIntros = IntroSkipMode.AUTOMATIC)).getOrThrow()
            // An older build turned the switch off ("nothing is looked up"): it stays off when this build comes back.
            dataStore.edit { it[booleanPreferencesKey("playback_skip_intros")] = false }
            assertEquals(IntroSkipMode.OFF, store.load().getOrThrow().skipIntros)
            // Agreeing keys keep the three-way choice.
            store.save(PlaybackPreferences(skipIntros = IntroSkipMode.AUTOMATIC)).getOrThrow()
            assertEquals(IntroSkipMode.AUTOMATIC, store.load().getOrThrow().skipIntros)
        }
    }

    @Test fun rewindWhenResumingRoundTripsAndDefaultsToFiveSeconds() = runBlocking<Unit> {
        val file = File(temporary.root, "rewind.preferences_pb")
        withDataStore(file) { assertEquals(5_000L, DataStorePlaybackPreferenceStore(it).load().getOrThrow().resumeRewindMs) }
        withDataStore(file) { DataStorePlaybackPreferenceStore(it).save(PlaybackPreferences(resumeRewindMs = 0)).getOrThrow() }
        withDataStore(file) { assertEquals(0L, DataStorePlaybackPreferenceStore(it).load().getOrThrow().resumeRewindMs) }
        withDataStore(file) { DataStorePlaybackPreferenceStore(it).save(PlaybackPreferences(resumeRewindMs = 30_000)).getOrThrow() }
        withDataStore(file) { assertEquals(30_000L, DataStorePlaybackPreferenceStore(it).load().getOrThrow().resumeRewindMs) }
        withDataStore(file) { dataStore ->
            dataStore.edit { it[longPreferencesKey("playback_resume_rewind_ms")] = 7_000L }
            assertEquals("A length not offered is the default", 5_000L, DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow().resumeRewindMs)
        }
    }

    @Test fun subtitlesAfterSkippingBackRequireOptInEvenAfterAnUpgrade() = runBlocking<Unit> {
        val file = File(temporary.root, "skipback.preferences_pb")
        withDataStore(file) { assertFalse(DataStorePlaybackPreferenceStore(it).load().getOrThrow().subtitlesOnSkipBack) }
        val off = PlaybackPreferences(options = PlaybackOptions(subtitlesEnabled = false, preferredSubtitleLanguage = "fr"),
            subtitlesOnSkipBack = false)
        for (legacy in listOf(false, true)) {
            withDataStore(file) { store ->
                store.edit {
                    it[booleanPreferencesKey("playback_subtitles_on_skip_back")] = legacy
                    it[booleanPreferencesKey("playback_subtitles_enabled")] = false
                    it[stringPreferencesKey("playback_subtitle_language")] = "fr"
                }
            }
            withDataStore(file) { assertEquals(off, DataStorePlaybackPreferenceStore(it).load().getOrThrow()) }
        }
        val optedIn = off.copy(subtitlesOnSkipBack = true)
        withDataStore(file) { DataStorePlaybackPreferenceStore(it).save(optedIn).getOrThrow() }
        withDataStore(file) { assertEquals(optedIn, DataStorePlaybackPreferenceStore(it).load().getOrThrow()) }
        withDataStore(file) { DataStorePlaybackPreferenceStore(it).save(off).getOrThrow() }
        withDataStore(file) { assertEquals(off, DataStorePlaybackPreferenceStore(it).load().getOrThrow()) }
    }

    @Test fun anUnknownIntroChoiceFallsBackToTheOldSwitch() {
        assertEquals(IntroSkipMode.OFF, introSkipMode("SOMETHING_NEW", false))
        assertEquals(IntroSkipMode.BUTTON, introSkipMode(3, true))
        assertNull(introSkipMode(null, "true"))
    }

    private suspend fun <T> withDataStore(file: File = File(temporary.root, "playback.preferences_pb"),
        block: suspend (DataStore<Preferences>) -> T): T {
        val job = SupervisorJob()
        val dataStore = createPlaybackPreferenceDataStore(file, CoroutineScope(job + Dispatchers.IO))
        return try { block(dataStore) } finally { job.cancelAndJoin() }
    }

    @Test fun missingFileLoadsDefaultsWithoutNeedingNativeHistory() = runBlocking<Unit> {
        withDataStore { dataStore ->
            assertEquals(PlaybackPreferences(), DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow())
        }
    }

    @Test fun everyMenuChoiceRoundTripsThroughAClosedAndReopenedRealDataStore() = runBlocking<Unit> {
        var index = 0
        for (speed in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)) {
            for (step in listOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)) {
                val fits = listOf(VideoFit.FIT, VideoFit.CROP, VideoFit.STRETCH)
                val displays = listOf(TimeDisplay.ELAPSED_TOTAL, TimeDisplay.REMAINING, TimeDisplay.FINISH_TIME)
                val expected = PlaybackPreferences(PlaybackOptions(speed, fits[index % 3]), step, index % 2 == 0, displays[index % 3])
                val file = File(temporary.root, "roundtrip-${index++}.preferences_pb")
                withDataStore(file) { dataStore ->
                    DataStorePlaybackPreferenceStore(dataStore).save(expected).getOrThrow()
                }
                withDataStore(file) { dataStore ->
                    assertEquals(expected, DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow())
                }
            }
        }
    }

    @Test fun externalNonmenuSpeedSurvivesClosedAndReopenedDataStore() = runBlocking<Unit> {
        val file = File(temporary.root, "external-speed.preferences_pb")
        withDataStore(file) { dataStore ->
            DataStorePlaybackPreferenceStore(dataStore).save(
                PlaybackPreferences(options = PlaybackOptions(speed = 1.1f)),
            ).getOrThrow()
        }
        withDataStore(file) { dataStore ->
            assertEquals(1.1f, DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow().options.speed, 0f)
        }
    }

    @Test fun storedScalarsUseStableNamesAndPreserveUnrelatedDeviceSettings() = runBlocking<Unit> {
        withDataStore { dataStore ->
            dataStore.edit { it[stringPreferencesKey("unrelated_device_preference")] = "keep" }
            val expected = PlaybackPreferences(PlaybackOptions(1.75f, VideoFit.CROP), 30_000, false, TimeDisplay.FINISH_TIME)
            DataStorePlaybackPreferenceStore(dataStore).save(expected).getOrThrow()
            val raw = dataStore.data.first()
            assertEquals(1.75f, raw[floatPreferencesKey("playback_speed")]!!, 0f)
            assertEquals("CROP", raw[stringPreferencesKey("playback_video_fit")])
            assertEquals(30_000L, raw[longPreferencesKey("playback_seek_step_ms")])
            assertEquals(false, raw[booleanPreferencesKey("playback_progressive_seeking")])
            assertEquals("FINISH_TIME", raw[stringPreferencesKey("playback_time_display")])
            assertEquals("keep", raw[stringPreferencesKey("unrelated_device_preference")])
        }
    }

    @Test fun unknownScalarValuesDefaultIndividuallyWithoutDiscardingValidFields() = runBlocking<Unit> {
        withDataStore { dataStore ->
            dataStore.edit {
                it[floatPreferencesKey("playback_speed")] = 0f
                it[stringPreferencesKey("playback_video_fit")] = "UNKNOWN_FUTURE_FIT"
                it[longPreferencesKey("playback_seek_step_ms")] = -10_000
                it[booleanPreferencesKey("playback_progressive_seeking")] = false
                it[stringPreferencesKey("playback_time_display")] = "REMAINING"
            }
            assertEquals(PlaybackPreferences(progressiveSeeking = false, timeDisplay = TimeDisplay.REMAINING),
                DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow())
        }
    }

    @Test fun nonfiniteStoredSpeedsDefaultWithoutPoisoningOtherOptions() = runBlocking<Unit> {
        withDataStore { dataStore ->
            for (speed in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                dataStore.edit {
                    it[floatPreferencesKey("playback_speed")] = speed
                    it[stringPreferencesKey("playback_video_fit")] = "STRETCH"
                }
                assertEquals(PlaybackPreferences(options = PlaybackOptions(videoFit = VideoFit.STRETCH)),
                    DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow())
            }
        }
    }

    @Test fun wrongStoredTypesAndUnknownDisplayAreSafeDefaults() = runBlocking<Unit> {
        withDataStore { dataStore ->
            dataStore.edit {
                it[stringPreferencesKey("playback_speed")] = "1.5"
                it[intPreferencesKey("playback_video_fit")] = 1
                it[stringPreferencesKey("playback_seek_step_ms")] = "30000"
                it[stringPreferencesKey("playback_progressive_seeking")] = "false"
                it[stringPreferencesKey("playback_time_display")] = "UNKNOWN_FUTURE_DISPLAY"
            }
            assertEquals(PlaybackPreferences(), DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow())
        }
    }

    @Test fun corruptPreferenceFileRecoversToDefaultsAndCanPersistNewChoices() = runBlocking<Unit> {
        val file = File(temporary.root, "corrupt.preferences_pb")
        file.writeBytes(byteArrayOf(0x0a, 0x7f, 0x01)) // Truncated protobuf length-delimited value.
        withDataStore(file) { dataStore ->
            val store = DataStorePlaybackPreferenceStore(dataStore)
            assertEquals(PlaybackPreferences(), store.load().getOrThrow())
            store.save(PlaybackPreferences(seekStepMs = 60_000)).getOrThrow()
        }
        withDataStore(file) { dataStore ->
            assertEquals(60_000L, DataStorePlaybackPreferenceStore(dataStore).load().getOrThrow().seekStepMs)
        }
    }

    @Test fun preferenceWriteFailureIsReturnedWithItsCauseAndLeavesPreviousSettingsIntact() = runBlocking<Unit> {
        withDataStore { real ->
            val original = PlaybackPreferences(seekStepMs = 5_000)
            DataStorePlaybackPreferenceStore(real).save(original).getOrThrow()
            val failure = IOException("fixture settings write failure")
            val failing = object : DataStore<Preferences> by real {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw failure
            }
            val result = DataStorePlaybackPreferenceStore(failing).save(PlaybackPreferences(seekStepMs = 60_000))
            assertTrue(result.isFailure)
            assertSame(failure, result.exceptionOrNull())
            assertEquals(original, DataStorePlaybackPreferenceStore(real).load().getOrThrow())
        }
    }

    @Test fun preferenceReadIoFailureIsReportedInsteadOfPretendingDefaultsLoaded() = runBlocking<Unit> {
        val failure = IOException("fixture settings read failure")
        val failing = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw failure }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = error("Unexpected write")
        }
        assertSame(failure, DataStorePlaybackPreferenceStore(failing).load().exceptionOrNull())
    }

    @Test fun saveDoesNotReportSuccessBeforeThePersistenceBoundaryCompletes() = runBlocking<Unit> {
        withDataStore { real ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val gated = object : DataStore<Preferences> by real {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    entered.complete(Unit)
                    release.await()
                    return real.updateData(transform)
                }
            }
            val pending = async { DataStorePlaybackPreferenceStore(gated).save(PlaybackPreferences(seekStepMs = 30_000)) }
            try {
                entered.await()
                assertFalse(pending.isCompleted)
            } finally { release.complete(Unit) }
            pending.await().getOrThrow()
            assertEquals(30_000L, DataStorePlaybackPreferenceStore(real).load().getOrThrow().seekStepMs)
        }
    }

    @Test fun cancellationFromReadingOrWritingIsRethrown() = runBlocking<Unit> {
        val cancellation = CancellationException("fixture cancellation")
        val cancelled = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw cancellation }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw cancellation
        }
        val store = DataStorePlaybackPreferenceStore(cancelled)
        try { store.load(); fail("Read cancellation swallowed") } catch (actual: CancellationException) { assertSame(cancellation, actual) }
        try { store.save(PlaybackPreferences()); fail("Write cancellation swallowed") } catch (actual: CancellationException) { assertSame(cancellation, actual) }
    }
}
