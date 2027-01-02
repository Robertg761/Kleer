package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SkipBackSubtitlesTest {
    private val show = SkipBackSubtitles.Action.SHOW
    private val end = SkipBackSubtitles.Action.END
    private val none = SkipBackSubtitles.Action.NONE

    private fun SkipBackSubtitles.step(from: Long, to: Long, stepped: Boolean = true, enabled: Boolean = true, on: Boolean = false,
        live: Boolean = false) = seeked(from, to, if (stepped) from else null, enabled, on, live)

    @Test fun aShortStepBackShowsThemUntilPastWhereItCameFrom() {
        val rules = SkipBackSubtitles()
        assertEquals(show, rules.step(100_000, 90_000))
        assertEquals(102_000L, rules.untilMs)
        assertEquals(none, rules.position(101_999))
        assertEquals(end, rules.position(102_000))
        assertFalse(rules.active)
    }

    @Test fun onlyTheViewersOwnShortStepBackStartsIt() {
        val rules = SkipBackSubtitles()
        assertEquals("forward", none, rules.step(100_000, 110_000))
        assertEquals("scrub, Start over, intro skip, chapter jump", none, rules.step(100_000, 90_000, stepped = false))
        assertEquals("long jump back", none, rules.step(200_000, 200_000 - 60_001))
        assertEquals("subtitles already on", none, rules.step(100_000, 90_000, on = true))
        assertEquals("setting off", none, rules.step(100_000, 90_000, enabled = false))
        assertEquals("live", none, rules.step(100_000, 90_000, live = true))
        assertFalse(rules.active)
        assertEquals("a minute exactly still counts", show, rules.step(200_000, 140_000))
    }

    @Test fun steppingBackAgainKeepsThemToTheFurthestPoint() {
        val rules = SkipBackSubtitles()
        rules.step(100_000, 90_000)
        assertEquals("already showing", none, rules.step(90_000, 80_000))
        assertEquals("the first place is further", 102_000L, rules.untilMs)
        rules.position(101_000)
        assertEquals(none, rules.step(101_000, 95_000))
        assertEquals(103_000L, rules.untilMs)
    }

    @Test fun seekingForwardPastTheEndOrFarAwayEndsIt() {
        val rules = SkipBackSubtitles()
        rules.step(100_000, 90_000)
        assertEquals("a step forward inside the window keeps it", none, rules.step(90_000, 95_000))
        assertEquals(end, rules.step(95_000, 105_000))
        rules.step(100_000, 90_000)
        assertEquals("scrub far back", end, rules.step(90_000, 10_000, stepped = false))
        rules.step(100_000, 90_000)
        assertEquals("Start over", end, rules.step(90_000, 0, stepped = false))
    }

    /** Review 91-3: thirty skips of ten seconds are five minutes back, like one long jump: they end the window. */
    @Test fun manyShortStepsDoNotAddUpToMoreThanAMinute() {
        val rules = SkipBackSubtitles()
        var at = 600_000L
        val actions = (1..30).map { rules.step(at, at - 10_000).also { at -= 10_000 } }
        assertEquals(show, actions.first())
        assertEquals("six steps are a minute: still showing", listOf(none, none, none, none, none), actions.subList(1, 6))
        assertEquals("the seventh goes past a minute", end, actions[6])
        assertTrue("and the run does not start again", actions.drop(7).all { it == none })
        assertFalse(rules.active)
        assertEquals(300_000L, at)
        assertEquals("still replaying on purpose", none, rules.step(320_000, 310_000))
        assertEquals(none, rules.position(599_999))
        assertEquals(none, rules.position(600_000))
        assertEquals("back where it began: a new short step counts again", show, rules.step(610_000, 600_000))
    }

    @Test fun manualChoicesEndTheTemporaryState() {
        val rules = SkipBackSubtitles()
        rules.step(100_000, 90_000)
        rules.turnedOnByHand()
        assertFalse(rules.active)
        assertEquals("on by hand: nothing to turn off later", none, rules.position(200_000))
        rules.step(100_000, 90_000)
        rules.reset()
        assertFalse(rules.active)
    }

    @Test fun theSubtitleTurningThemOnWouldGive() {
        val tracks = listOf(
            TrackDescription(TrackKind.TEXT, language = "en", forced = true),
            TrackDescription(TrackKind.TEXT, language = "fr"),
            TrackDescription(TrackKind.TEXT, language = "en", hearingImpaired = true),
            TrackDescription(TrackKind.TEXT, language = "en"))
        assertEquals("device language, full, plain before SDH", 3, skipBackEmbeddedChoice(tracks, null, listOf("en")))
        assertEquals("remembered language first", 1, skipBackEmbeddedChoice(tracks, "fr", listOf("en")))
        assertNull("forced only is not a subtitle", skipBackEmbeddedChoice(tracks.take(1), null, listOf("en")))
        assertNull("nothing readable", skipBackEmbeddedChoice(tracks.drop(1).take(1), null, listOf("de")))
        val external = listOf(ExternalSubtitle("torrent:1", "en", "kleer-torrent:x/1"),
            ExternalSubtitle("addon:a:1", "en", "https://subs.test/1.srt"))
        assertEquals("torrent files read too slowly", "addon:a:1", skipBackExternalChoice(external, null, listOf("en"))?.id)
        assertNull(skipBackExternalChoice(external, null, listOf("de")))
    }

    @Test fun rewindPrefersThePreviousVariantOnlyWhenStillSuitable() {
        val tracks = listOf(
            TrackDescription(TrackKind.TEXT, language = "en"),
            TrackDescription(TrackKind.TEXT, language = "en", hearingImpaired = true),
            TrackDescription(TrackKind.TEXT, language = "en", forced = true),
            TrackDescription(TrackKind.TEXT, language = "en", codecs = "application/pgs"),
            TrackDescription(TrackKind.TEXT, language = "fr"))
        fun choose(index: Int, preferred: String? = "en") =
            skipBackEmbeddedChoice(tracks, preferred, listOf("en"), previousIndex = index)
        assertEquals(1, choose(1))
        assertEquals(1, choose(1, null))
        assertEquals("language changed", 4, choose(1, "fr"))
        assertEquals("forced", 0, choose(2))
        assertEquals("picture based", 0, choose(3))
        assertEquals("no longer available", 0, choose(5))
    }

    /** Review 91-6: the spoken language comes last, and picture subtitles are never chosen. */
    @Test fun theSpokenLanguageIsTheLastFallbackAndPicturesAreLeftOut() {
        val tracks = listOf(
            TrackDescription(TrackKind.TEXT, language = "en", sampleMimeType = "application/pgs"),
            TrackDescription(TrackKind.TEXT, language = "en", sampleMimeType = "application/x-media3-cues", codecs = "application/vobsub"),
            TrackDescription(TrackKind.TEXT, language = "en", sampleMimeType = "application/x-subrip"),
            TrackDescription(TrackKind.TEXT, language = "nl", sampleMimeType = "application/pgs"))
        assertEquals("Dutch device, English film: English text", 2, skipBackEmbeddedChoice(tracks, null, listOf("nl"), audioLanguage = "en"))
        assertNull("without the spoken language nothing fits", skipBackEmbeddedChoice(tracks, null, listOf("nl")))
        assertNull("only pictures", skipBackEmbeddedChoice(tracks.take(2), null, listOf("en"), "en"))
        val mixed = listOf(TrackDescription(TrackKind.TEXT, language = "en"), TrackDescription(TrackKind.TEXT, language = "de"))
        assertEquals("device languages before the spoken one", 1, skipBackEmbeddedChoice(mixed, null, listOf("de"), "en"))
        val external = listOf(ExternalSubtitle("addon:a:1", "en", "https://subs.test/1.srt"))
        assertEquals("addon:a:1", skipBackExternalChoice(external, null, listOf("nl"), "en")?.id)
    }

    // In the controller.

    private fun selection() = SelectedStream("movie", "tt1",
        StreamDescriptor("addon", Json.parseToJsonElement("""{"url":"https://media.test/v.mkv"}""").jsonObject), 0, "tt1")

    private class Engine(val canShow: Boolean = true) : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        val calls = mutableListOf<String>()
        override var positionMs = 0L
        override var durationMs = 50 * 60_000L
        var subtitles = listOf(PlaybackTrack("0:0", "English (forced)", selected = true, language = "en"), PlaybackTrack("0:1", "English", language = "en"))
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.listener = listener; positionMs = request.resumeMs
            listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE)); listener(EngineEvent.Playing)
            listener(EngineEvent.Tracks(emptyList(), subtitles))
        }
        override fun play() { listener(EngineEvent.Playing) }
        override fun pause() { listener(EngineEvent.Paused) }
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) { calls += "select:$trackId" }
        override fun showSubtitlesForAMoment(ended: () -> Unit): Boolean {
            calls += "show"
            if (!canShow) return false
            // As the real engine reports it: the full track selected, the forced one not.
            listener(EngineEvent.Tracks(emptyList(), subtitles.map { it.copy(selected = it.id == "0:1") }))
            return true
        }
        override fun endSubtitlesForAMoment() { calls += "end"; listener(EngineEvent.Tracks(emptyList(), subtitles)) }
        override fun release() {}
        fun playTo(ms: Long) { positionMs = ms; listener(EngineEvent.Playing) }
    }

    private fun TestScope.started(engine: Engine = Engine()): Pair<PlaybackController, Engine> {
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.updatePreferences(PlaybackPreferences(options = PlaybackOptions(subtitlesEnabled = false), subtitlesOnSkipBack = true))
        controller.play(selection()); runCurrent()
        engine.playTo(600_000)
        return controller to engine
    }

    @Test fun controllerShowsThemForAMomentAndKeepsTheSavedChoice() = runTest {
        val (controller, engine) = started()
        val before = controller.state.value.preferences
        controller.seekBy(-10_000)
        assertEquals(listOf("show"), engine.calls)
        assertEquals(602_000L, controller.state.value.subtitlesForAMomentUntilMs)
        assertEquals("the saved choice is untouched", before, controller.state.value.preferences)
        assertFalse(controller.state.value.preferences.options.subtitlesEnabled)
        assertEquals("the menu still shows Off as it was", listOf("0:0"), controller.state.value.subtitles.filter { it.selected }.map { it.id })
        controller.pause(); runCurrent()
        assertEquals("pausing keeps them", 602_000L, controller.state.value.subtitlesForAMomentUntilMs)
        controller.resume(); engine.playTo(601_000)
        assertNotNull(controller.state.value.subtitlesForAMomentUntilMs)
        engine.playTo(602_000)
        assertEquals(listOf("show", "end"), engine.calls)
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
        assertEquals("forced ones back", listOf("0:0"), controller.state.value.subtitles.filter { it.selected }.map { it.id })
        assertEquals(before, controller.state.value.preferences)
    }

    @Test fun controllerLeavesJumpsAndSubtitlesThatAreOnAlone() = runTest {
        val (controller, engine) = started()
        controller.seekTo(0) // Start over
        controller.seekTo(590_000) // a scrub or intro skip, not the viewer's step
        val prefs = controller.state.value.preferences
        controller.updatePreferences(prefs.copy(options = prefs.options.copy(subtitlesEnabled = true)))
        controller.seekBy(-10_000)
        controller.updatePreferences(prefs.copy(subtitlesOnSkipBack = false))
        controller.seekBy(-10_000)
        assertTrue(engine.calls.toString(), engine.calls.isEmpty())
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
    }

    @Test fun nothingToShowDoesNothing() = runTest {
        val (controller, engine) = started(Engine(canShow = false))
        controller.seekBy(-10_000)
        assertEquals(listOf("show"), engine.calls)
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
    }

    @Test fun optingOutDuringARewindHidesSubtitlesNowAndOnTheNextSkip() = runTest {
        val (controller, engine) = started()
        controller.seekBy(-10_000)
        controller.updatePreferences(controller.state.value.preferences.copy(subtitlesOnSkipBack = false))
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
        assertEquals(listOf("show", "end"), engine.calls)
        controller.seekBy(-10_000)
        assertEquals(listOf("show", "end"), engine.calls)
        assertFalse(controller.state.value.preferences.options.subtitlesEnabled)
    }

    @Test fun manualOnStaysOnAndManualOffEndsAtOnce() = runTest {
        val (controller, engine) = started()
        controller.seekBy(-10_000)
        controller.selectSubtitle("0:1")
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
        engine.playTo(700_000)
        assertFalse("not turned off later", "end" in engine.calls)
        assertTrue(controller.state.value.preferences.options.subtitlesEnabled)

        val (other, second) = started()
        other.seekBy(-10_000)
        other.selectSubtitle(null)
        assertNull(other.state.value.subtitlesForAMomentUntilMs)
        assertEquals(listOf("show", "select:null"), second.calls)
        assertFalse(other.state.value.preferences.options.subtitlesEnabled)
    }

    /** Review 91-2 (the reviewer's probe): a player let go inside the window does not leave it published. */
    @Test fun lettingThePlayerGoInsideTheWindowEndsIt() = runTest {
        val (controller, _) = started()
        controller.seekBy(-10_000)
        assertEquals(602_000L, controller.state.value.subtitlesForAMomentUntilMs)
        controller.park()
        assertTrue(controller.state.value.parked)
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
        assertEquals("the menu shows the viewer's own Off", listOf("0:0"), controller.state.value.subtitles.filter { it.selected }.map { it.id })
    }

    @Test fun failureOrEndInsideTheWindowEndsIt() = runTest {
        val (controller, engine) = started()
        controller.seekBy(-10_000)
        engine.listener(EngineEvent.Failed(PlaybackFailure.SOURCE))
        runCurrent()
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
        val (other, second) = started()
        other.seekBy(-10_000)
        second.listener(EngineEvent.Ended)
        runCurrent()
        assertNull(other.state.value.subtitlesForAMomentUntilMs)
    }

    /** Review 91-3 in the controller: the reviewer's probe (30 steps of 10 s from 10:00). */
    @Test fun thirtyDoubleTapsBackDoNotKeepThemOnForFiveMinutes() = runTest {
        val (controller, engine) = started()
        repeat(30) { controller.seekBy(-10_000) }
        assertEquals(300_000L, engine.positionMs)
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
        assertEquals(listOf("show", "end"), engine.calls)
    }

    @Test fun ordinaryTicksPublishNothing() = runTest {
        val (controller, engine) = started()
        controller.seekBy(-10_000)
        val before = controller.state.value
        engine.playTo(591_000)
        assertSame("the subtitle list is not rebuilt on a tick", before.subtitles, controller.state.value.subtitles)
    }

    @Test fun offStaysOffThroughForwardAndBackwardStepsByDefault() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.playTo(600_000)
        controller.selectSubtitle(null)
        val off = controller.state.value.preferences
        controller.seekBy(10_000)
        controller.seekBy(-10_000)
        controller.seekBy(-10_000)
        controller.seekBy(10_000)
        assertEquals(600_000L, engine.positionMs)
        assertEquals(listOf("select:null"), engine.calls)
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
        assertFalse(off.options.subtitlesEnabled)
        assertEquals(off, controller.state.value.preferences)
    }

    /** Rewind when resuming starts a few seconds back, and an automatic skip jumps: neither is the viewer's skip back. */
    @Test fun aRewindOnResumeOrAnAutomaticJumpDoesNotShowThem() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.updatePreferences(PlaybackPreferences(options = PlaybackOptions(subtitlesEnabled = false), subtitlesOnSkipBack = true))
        controller.play(selection().withResume(1_200_000), resuming = true); runCurrent()
        assertEquals(1_195_000L, engine.positionMs)
        engine.playTo(1_196_000)
        controller.seekTo(1_300_000) // the Skip intro path (not stepped)
        controller.seekTo(1_290_000)
        assertTrue(engine.calls.none { it == "show" })
        assertNull(controller.state.value.subtitlesForAMomentUntilMs)
    }
}
