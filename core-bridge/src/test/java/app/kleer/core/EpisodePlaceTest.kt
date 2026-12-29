package app.kleer.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The native player holds the saved place until a TimeChanged adopts the selected episode. A Seek only
 * changes the position. CoreEpisodeProgressIntegrationTest exercises this contract against the real core.
 */
class EpisodePlaceTest {
    private val addonUrl = "https://addon.test/manifest.json"
    private val stream = StreamDescriptor(opaqueKey(addonUrl), JsonObject(mapOf("url" to JsonPrimitive("https://media.test/video.mkv"))))

    private inner class StandInCore(videoId: String, timeOffset: Long, duration: Long) : CoreDriver {
        val sent = mutableListOf<String>()
        private var state = buildJsonObject { put("video_id", videoId); put("timeOffset", timeOffset); put("duration", duration) }
        private var selected: JsonObject? = null
        private fun item() = buildJsonObject { put("_id", "tt1"); put("type", "series"); put("name", "Series"); put("removed", false); put("state", state) }
        override fun snapshot(): String = buildJsonObject {
            put("ctx", Json.parseToJsonElement("""{"profile":{"addons":[{"transportUrl":"$addonUrl","manifest":{"id":"addon","name":"Addon"}}]}}"""))
            put("metaDetails", Json.parseToJsonElement("""{"selected":{"metaPath":{"type":"series","id":"tt1"}},"metaItems":[
                {"request":{"base":"https://meta.test/manifest.json","path":{"resource":"meta","type":"series","id":"tt1","extra":[]}},
                 "content":{"type":"Ready","content":{"id":"tt1","type":"series","name":"Series"}}}]}"""))
            put("library", buildJsonObject { put("items", buildJsonObject { put("tt1", item()) }) })
            put("player", buildJsonObject { selected?.let { put("selected", it); put("libraryItem", item()) } })
        }.toString()
        override fun dispatch(field: String, action: JsonObject) {
            if (field != "Player") return
            val args = action.obj("args")
            when (action.str("action")) {
                "Load" -> {
                    val loaded = args.obj("args")
                    selected = buildJsonObject { put("metaRequest", loaded.getValue("metaRequest")); put("streamRequest", loaded.getValue("streamRequest")) }
                    val playing = loaded.obj("streamRequest").obj("path").str("id")
                    sent += "Load $playing"
                }
                "Unload" -> { selected = null; sent += "Unload" }
                else -> {
                    val values = args.obj("args")
                    when (args.str("action")) {
                        "TimeChanged" -> {
                            val playing = selected?.obj("streamRequest")?.obj("path")?.str("id")
                            if (state.str("video_id") != playing) {
                                val marker = if (state.long("timeOffset") > state.long("duration") * 0.9) 1 else 0
                                state = JsonObject(state + mapOf("video_id" to JsonPrimitive(playing), "timeOffset" to JsonPrimitive(marker)))
                            }
                            if (values.long("time") > state.long("timeOffset")) state = JsonObject(state + mapOf<String, JsonElement>(
                                "timeOffset" to values.getValue("time"), "duration" to values.getValue("duration")))
                            sent += "TimeChanged ${values.long("time")}/${values.long("duration")}"
                        }
                        "Seek" -> {
                            state = JsonObject(state + mapOf<String, JsonElement>("timeOffset" to values.getValue("time"), "duration" to values.getValue("duration")))
                            sent += "Seek ${values.long("time")}/${values.long("duration")}"
                        }
                    }
                }
            }
        }
        override fun close() {}
        fun place() = Triple(state.str("video_id"), state.long("timeOffset"), state.long("duration"))
    }

    private fun with(videoId: String, timeOffset: Long, duration: Long, block: suspend (CoreFacade, StandInCore) -> Unit) = runBlocking {
        val native = StandInCore(videoId, timeOffset, duration)
        val core = CoreFacade(native)
        try { block(core, native) } finally { core.close() }
    }
    private suspend fun CoreFacade.start(videoId: String) = assertEquals(CoreCommandResult.Success,
        dispatchWithResult(CoreCommand.StartPlayback(SelectedStream("series", videoId, stream, 0, "tt1"), "tt1")))
    private suspend fun CoreFacade.send(command: CoreCommand) = assertEquals(CoreCommandResult.Success, dispatchWithResult(command))

    @Test fun theFirstReportOfAnotherEpisodeNamesItBeforeItsPlaceIsSet() = with("tt1:1:2", 1, 600_000) { core, native ->
        core.start("tt1:1:3")
        core.send(CoreCommand.ReportPlayback(4_000, 420_000, seek = true))
        assertEquals(listOf("Load tt1:1:3", "TimeChanged 0/0", "Seek 4000/420000"), native.sent)
        assertEquals(Triple("tt1:1:3", 4_000L, 420_000L), native.place())
        // Once the place names the playing episode nothing more is added.
        core.send(CoreCommand.ReportPlayback(9_000, 420_000))
        core.send(CoreCommand.StopPlayback)
        assertEquals(listOf("TimeChanged 9000/420000", "Unload"), native.sent.drop(3))
    }

    @Test fun theSameEpisodeIsReportedAsBefore() = with("tt1:1:2", 300_000, 600_000) { core, native ->
        core.start("tt1:1:2")
        core.send(CoreCommand.ReportPlayback(300_000, 600_000, seek = true))
        core.send(CoreCommand.StopPlayback)
        assertEquals(listOf("Load tt1:1:2", "Seek 300000/600000", "Unload"), native.sent)
    }

    @Test fun anEpisodeNothingWasReportedOfGivesThePlaceBack() = with("tt1:1:2", 300_000, 600_000) { core, native ->
        core.start("tt1:1:3")
        assertEquals(Triple("tt1:1:2", 300_000L, 600_000L), native.place())
        core.send(CoreCommand.StopPlayback)
        assertEquals(listOf("Load tt1:1:3", "Unload"), native.sent)
        assertEquals(Triple("tt1:1:2", 300_000L, 600_000L), native.place())
        // A second Stop (the player is stopped again before the next title is prepared) adds nothing.
        core.send(CoreCommand.StopPlayback)
        assertEquals("Unload", native.sent.last())
        assertEquals(3, native.sent.size)
    }

    @Test fun aPlaceAlreadyInTheCreditsMovesOnToTheEpisodeThatWasOpened() = with("tt1:1:2", 590_000, 600_000) { core, native ->
        core.start("tt1:1:3")
        core.send(CoreCommand.StopPlayback)
        assertEquals(listOf("Load tt1:1:3", "TimeChanged 0/0", "Unload"), native.sent)
        assertEquals("tt1:1:3", native.place().first)
        assertEquals(1L, native.place().second)
    }

    @Test fun anEpisodeNotBegunHasNoLengthOfItsOwn() {
        fun entry(positionMs: Long, durationMs: Long) = LibraryEntry("tt1", "series", "Series", null, inLibrary = true, watched = false,
            videoId = "tt1:1:2", positionMs = positionMs, durationMs = durationMs)
        val waiting = entry(1, 600_000)
        assertTrue(waiting.canResume)
        assertFalse(waiting.begun)
        assertEquals(0L, waiting.currentDurationMs)
        val playing = entry(4_000, 420_000)
        assertTrue(playing.begun)
        assertEquals(420_000L, playing.currentDurationMs)
        assertFalse(entry(0, 600_000).begun)
    }
}
