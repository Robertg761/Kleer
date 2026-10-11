package app.kleer.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CoreBrowseProjectionTest {
    @Test fun catalogManifestChoicesAndLimitsAreProjected() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "ctx":{"profile":{"addons":[{"transportUrl":"https://provider.test/manifest.json","manifest":{
            "id":"provider","name":"Provider","types":["movie"],"catalogs":[{
              "type":"movie","id":"featured","name":"Featured","extra":[
                {"name":"genre","isRequired":true,"options":["Drama","Comedy","Action"],"optionsLimit":2},
                {"name":"year","options":[],"optionsLimit":1}, {"name":"skip"}
              ]}]}}]}},"library":{"items":{}}
        }""").jsonObject)
        val catalog = snapshot.addons.single().catalogs.single()
        assertEquals(listOf("Drama", "Comedy", "Action"), catalog.extra.first { it.name == "genre" }.options)
        assertEquals(2, catalog.extra.first { it.name == "genre" }.optionsLimit)
        assertTrue(catalog.extra.first { it.name == "genre" }.required)
        assertTrue(catalog.extra.first { it.name == "year" }.options.isEmpty())
        assertEquals(1, catalog.extra.first { it.name == "year" }.optionsLimit)
    }

    @Test fun exhaustedCatalogHasNoNextPageEvenWhenSkipIsSupported() {
        val root = Json.parseToJsonElement("""{
          "discover":{"selected":{"request":{"base":"https://provider.test/manifest.json","path":{"type":"movie","id":"featured"}}},
            "catalog":[{"request":{"base":"https://provider.test/manifest.json","path":{"type":"movie","id":"featured"}},
              "content":{"type":"Ready","content":[]}}],"selectable":{"nextPage":null}},
          "library":{"items":{}}
        }""").jsonObject
        assertFalse(CoreProjection.project(root).catalogHasNextPage)
        val withPage = Json.parseToJsonElement(root.toString().replace("\"nextPage\":null", "\"nextPage\":{\"request\":{}}" )).jsonObject
        assertTrue(CoreProjection.project(withPage).catalogHasNextPage)
    }

    @Test fun streamsLoadingExcludesUnrelatedCatalogWork() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "board":{"catalogs":[[{"request":{"base":"https://provider.test","path":{"type":"movie","id":"featured"}},
            "content":{"type":"Loading"}}]]},
          "metaDetails":{"streams":[{"request":{"base":"https://provider.test","path":{"type":"movie","id":"movie"}},
            "content":{"type":"Ready","content":[]}}]},"library":{"items":{}}
        }""").jsonObject)
        assertTrue(snapshot.loading)
        assertFalse(snapshot.streamsLoading)
    }
}
