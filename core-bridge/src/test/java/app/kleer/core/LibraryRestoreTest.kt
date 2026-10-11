package app.kleer.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LibraryRestoreTest {
    @Test fun restoreUsesStoredMetadataWithoutAnyBrowseCache() = runBlocking {
        val actions = mutableListOf<JsonObject>()
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = """{"ctx":{"library":{"items":{"saved-title":{
              "_id":"saved-title","type":"series","name":"Saved series","poster":"https://art.test/poster.jpg",
              "posterShape":"square","behaviorHints":{"defaultVideoId":"episode-3"},"removed":true,
              "state":{"timeOffset":45000,"duration":120000,"timesWatched":2,"video_id":"episode-3"}
            }}}}}"""
            override fun dispatch(field: String, action: JsonObject) { if (field == "Ctx") actions += action }
            override fun close() {}
        })
        try {
            val result = core.dispatchWithResult(CoreCommand.SetLibraryMembership("series", "saved-title", true))
            assertEquals(CoreCommandResult.Success, result)
            val sent = actions.single().obj("args")
            assertEquals("AddToLibrary", sent.str("action"))
            val meta = sent.obj("args")
            assertEquals("saved-title", meta.str("id"))
            assertEquals("Saved series", meta.str("name"))
            assertEquals("series", meta.str("type"))
            assertEquals("https://art.test/poster.jpg", meta.str("poster"))
            assertEquals("square", meta.str("posterShape"))
            assertEquals("episode-3", meta.obj("behaviorHints").str("defaultVideoId"))
            assertFalse("Playback state belongs to the retained native library item", meta.containsKey("state"))
        } finally { core.close() }
    }

    @Test fun restoreRejectsMismatchedStoredType() = runBlocking {
        val actions = mutableListOf<JsonObject>()
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = """{"library":{"items":{"saved-title":{"_id":"saved-title","type":"series","name":"Saved","removed":true}}}}"""
            override fun dispatch(field: String, action: JsonObject) { if (field == "Ctx") actions += action }
            override fun close() {}
        })
        try {
            assertTrue(core.dispatchWithResult(CoreCommand.SetLibraryMembership("movie", "saved-title", true)) is CoreCommandResult.Failure)
            assertTrue(actions.isEmpty())
        } finally { core.close() }
    }
}
