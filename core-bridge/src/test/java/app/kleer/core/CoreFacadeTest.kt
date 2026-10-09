package app.kleer.core
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
class CoreFacadeTest {
    @Test fun twoConfiguredInstancesKeepSeparateIdentityAndSafeErrors() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "ctx":{"profile":{"addons":[
            {"transportUrl":"https://host/config-one/manifest.json","manifest":{"id":"same","name":"One","types":["series"],"catalogs":[]}},
            {"transportUrl":"https://host/s/fixture-secret-token/config-two/manifest.json","manifest":{"id":"same","name":"Two","types":["series"],"catalogs":[]}}
          ]}},"library":{"items":{}},
          "metaDetails":{"streams":[{"request":{"base":"https://host/s/fixture-secret-token/config-two/manifest.json","path":{"resource":"stream","type":"series","id":"kitsu:123:7","extra":[]}},"content":{"type":"Err","content":"https://host/s/fixture-secret-token"}}]}
        }""").jsonObject)
        assertEquals(2, snapshot.addons.size)
        assertNotEquals(snapshot.addons[0].key, snapshot.addons[1].key)
        assertEquals("same", snapshot.addons[1].manifestId)
        assertFalse(snapshot.toString().contains("fixture-secret-token"))
        assertEquals(1, snapshot.errors.size)
    }
    @Test fun streamsKeepOriginalOrderDuplicateUrlsAndUnknownFields() {
        val json = Json.parseToJsonElement("""{"ctx":{"profile":{"addons":[]}},"library":{"items":{}},"metaDetails":{"streams":[{"request":{"base":"https://host/manifest.json","path":{"resource":"stream","type":"series","id":"kitsu:123:7","extra":[]}},"content":{"type":"Ready","content":[]},"rawStreams":[{"name":"A","url":"https://same","futureField":1},{"name":"B","url":"https://same"},{"name":"Notice"}]}]}}""").jsonObject
        val streams = CoreProjection.project(json).streams.single().streams
        assertEquals(listOf("A", "B", "Notice"), streams.map { it.payload["name"]!!.jsonPrimitive.content })
        assertEquals(1, streams[0].payload["futureField"]!!.jsonPrimitive.int)
    }
    @Test fun commandOutcomeCapturesSanitizedFailureAndSuccessfulRecovery() = kotlinx.coroutines.runBlocking {
        var fail = true
        val driver = object : CoreDriver {
            override fun snapshot() = "{}"
            override fun dispatch(field: String, action: JsonObject) { if (fail) throw CoreStorageException() }
            override fun close() {}
        }
        val core = CoreFacade(driver)
        try {
            val result = core.dispatchWithResult(CoreCommand.ReportPlayback(90_000, 125_000, paused = true))
            assertTrue(result is CoreCommandResult.Failure)
            assertEquals(CoreErrorCategory.STORAGE, (result as CoreCommandResult.Failure).error.category)
            fail = false
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StopPlayback))
            assertEquals(CoreErrorCategory.STORAGE, result.error.category)
        } finally { fail = false; core.close() }
    }

}
