package app.kleer.desktop.mpv

import app.kleer.playback.ExternalSubtitle
import kotlin.test.Test
import kotlin.test.assertEquals

class AddonTracksTest {
    private val en = ExternalSubtitle("en", "en", "https://example.test/en.srt")
    private val fr = ExternalSubtitle("fr", "fr", "https://example.test/fr.srt")

    @Test fun missingPreferenceStillRegistersInitialAndLateTracksOnce() {
        val registered = mutableSetOf<String>()
        val calls = mutableListOf<Pair<String, Boolean>>()
        for (tracks in listOf(listOf(en), listOf(en, fr))) {
            registerAddonTracks(tracks, registered, null) { track, select -> calls += track.id to select }
        }
        assertEquals(listOf("en" to false, "fr" to false), calls)
    }

    @Test fun preferredTrackIsSelectedFirstOnlyOnce() {
        val registered = mutableSetOf<String>()
        val calls = mutableListOf<Pair<String, Boolean>>()
        repeat(2) { registerAddonTracks(listOf(en, fr), registered, "fr") { track, select -> calls += track.id to select } }
        assertEquals(listOf("fr" to true, "en" to false), calls)
    }
}
