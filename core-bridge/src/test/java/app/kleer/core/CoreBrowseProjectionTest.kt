package app.kleer.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CoreBrowseProjectionTest {
    @Test fun repeatedCatalogPagesKeepEachTypeAndIdOnceEvenWhenTheyContainColons() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "discover":{"selected":{"request":{"base":"https://provider.test"}}, "catalog":[
            {"request":{"base":"https://provider.test","path":{"type":"tv","id":"top"}},
             "content":{"type":"Ready","content":[
               {"type":"tv","id":"sport:1","name":"First"},
               {"type":"tv:sport","id":"1","name":"Second"}]}},
            {"content":{"type":"Ready","content":[
               {"type":"tv","id":"sport:1","name":"Repeated"},
               {"type":"movie","id":"1","name":"Third"}]}}
          ]}
        }""").jsonObject)
        assertEquals(listOf("First", "Second", "Third"), snapshot.catalogRows.single().items.map { it.name })
    }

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
    @Test fun libraryIsOrderedByLastChangeNewestFirst() {
        fun item(id: String, modified: String, created: String) = """"$id":{"_id":"$id","type":"movie","name":"$id","removed":false,
            "_mtime":"$modified","_ctime":"$created","state":{"timeOffset":1000,"duration":5000,"timesWatched":0}}"""
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{"library":{"items":{
            ${item("old", "2026-11-01T10:00:00Z", "2026-10-01T00:00:00Z")},
            ${item("latest", "2026-11-09T22:15:30.250Z", "2026-09-01T00:00:00Z")},
            ${item("middle", "2026-11-09T22:15:30Z", "2026-11-05T00:00:00Z")},
            "undated":{"_id":"undated","type":"movie","name":"undated","removed":false,"state":{}}
        }}}""").jsonObject)
        assertEquals(listOf("latest", "middle", "old", "undated"), snapshot.library.map { it.id })
        assertTrue(snapshot.library.first { it.id == "middle" }.addedAt > snapshot.library.first { it.id == "old" }.addedAt)
        assertEquals(0L, snapshot.library.last().modifiedAt)
    }

    private fun episodes(vararg ids: String) = ids.mapIndexed { i, id -> VideoInfo(id, "T", 1, i + 1, null) }

    @Test fun watchedFieldMarksTheEpisodesTheCoreRecorded() {
        // Bits 1,1,0,1 over four episodes; the anchor is the last watched one (index 3, length 4).
        val videos = episodes("tt1:1:1", "tt1:1:2", "tt1:1:3", "tt1:1:4", "tt1:1:5")
        assertEquals(setOf("tt1:1:1", "tt1:1:2", "tt1:1:4"), WatchedVideos.ids("tt1:1:4:4:eJzjBgAADAAM", videos))
        // The core's own sample: five watched, anchored on the fifth.
        val nine = episodes(*(1..9).map { "tt2934286:1:$it" }.toTypedArray())
        assertEquals((1..5).map { "tt2934286:1:$it" }.toSet(), WatchedVideos.ids("tt2934286:1:5:5:eJyTZwAAAEAAIA==", nine))
    }

    @Test fun watchedFieldFollowsItsAnchorWhenEpisodesShiftAndIgnoresDamage() {
        // An addon later lists a special ahead of the season: the anchor moves one place and the bits follow.
        val shifted = listOf(VideoInfo("sp", "Special", 0, 1, null)) + episodes("tt1:1:1", "tt1:1:2", "tt1:1:3", "tt1:1:4")
        assertEquals(setOf("tt1:1:1", "tt1:1:2", "tt1:1:4"), WatchedVideos.ids("tt1:1:4:4:eJzjBgAADAAM", shifted))
        // The projection sorts by season then episode whatever order the addon sent.
        assertEquals(setOf("tt1:1:1", "tt1:1:2", "tt1:1:4"), WatchedVideos.ids("tt1:1:4:4:eJzjBgAADAAM", shifted.reversed()))
        val videos = episodes("tt1:1:1", "tt1:1:2")
        assertTrue(WatchedVideos.ids("gone:1:9:4:eJzjBgAADAAM", videos).isEmpty())
        assertTrue(WatchedVideos.ids("tt1:1:1:1:not-base64!", videos).isEmpty())
        assertTrue(WatchedVideos.ids("tt1:1:1:1:AAAA", videos).isEmpty())
        assertTrue(WatchedVideos.ids("nonsense", videos).isEmpty())
        assertTrue(WatchedVideos.ids(null, videos).isEmpty())
    }

    @Test fun openTitleCarriesWatchedEpisodesFromItsLibraryItem() {
        fun root(libraryId: String) = Json.parseToJsonElement("""{
          "metaDetails":{"metaItems":[{"request":{"base":"https://provider.test","path":{"type":"series","id":"tt1"}},
            "content":{"type":"Ready","content":{"id":"tt1","type":"series","name":"Show","videos":[
              {"id":"tt1:1:1","title":"One","season":1,"episode":1},{"id":"tt1:1:2","title":"Two","season":1,"episode":2},
              {"id":"tt1:1:3","title":"Three","season":1,"episode":3},{"id":"tt1:1:4","title":"Four","season":1,"episode":4}]}}}],
            "libraryItem":{"_id":"$libraryId","state":{"watched":"tt1:1:4:4:eJzjBgAADAAM"}}},
          "library":{"items":{}}
        }""").jsonObject
        assertEquals(listOf(true, true, false, true), CoreProjection.project(root("tt1")).details!!.videos.map { it.watched })
        assertEquals(listOf(false, false, false, false), CoreProjection.project(root("other")).details!!.videos.map { it.watched })
    }
}
