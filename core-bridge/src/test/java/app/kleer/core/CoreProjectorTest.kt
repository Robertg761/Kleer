package app.kleer.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CoreProjectorTest {
    private val base = "https://provider.test/manifest.json"
    private fun root(playerType: String = "Loading", streamName: String = "One", libraryName: String = "Film",
        boardContent: String = """{"type":"Ready","content":[{"id":"tt1","type":"movie","name":"Film"}]}""") = Json.parseToJsonElement("""{
      "ctx":{"profile":{"addons":[{"transportUrl":"$base","manifest":{"id":"provider","name":"Provider","types":["movie"],
        "catalogs":[{"type":"movie","id":"featured","name":"Featured"}]}}]}},
      "board":{"catalogs":[[{"request":{"base":"$base","path":{"type":"movie","id":"featured"}},"content":$boardContent}]]},
      "metaDetails":{"selected":{"metaPath":{"id":"tt1"},"streamPath":{"id":"tt1"}},
        "metaItems":[{"request":{"base":"$base","path":{"type":"movie","id":"tt1"}},"content":{"type":"Ready","content":{"id":"tt1","type":"movie","name":"Film"}}}],
        "streams":[{"request":{"base":"$base","path":{"type":"movie","id":"tt1"}},"content":{"type":"Ready","content":[{"name":"$streamName","url":"https://media.test/a"}]}}]},
      "library":{"items":{"tt1":{"_id":"tt1","type":"movie","name":"$libraryName","state":{"timeOffset":5,"duration":10}}}},
      "player":{"metaItem":{"content":{"type":"$playerType"}},"subtitles":[]}
    }""").jsonObject

    /** CoreSnapshot has no equality of its own: compare what the screens read from it. */
    private fun summary(s: CoreSnapshot) = listOf(s.addons.map { it.key + it.name },
        s.catalogRows.map { row -> listOf(row.key, row.name, row.loading, row.error, row.items.map { it.id + it.name }) },
        s.details?.let { it.id + it.name }, s.streams.map { group -> listOf(group.addonKey, group.loading, group.error, group.streams.map { it.payload.toString() }) },
        s.library.map { listOf(it.id, it.name, it.positionMs, it.durationMs) },
        s.errors.map { listOf(it.operation, it.requestKey, it.category) }, s.subtitles.size,
        s.loading, s.detailsLoading, s.streamsLoading, s.searchLoading, s.subtitlesLoading, s.selectedMetaId, s.selectedVideoId)

    @Test fun sectionsWhoseJsonIsUnchangedKeepTheirObjects() {
        val projector = CoreProjector()
        val first = projector.project(root())
        // Only the player moved on, as it does three times while a source starts.
        val second = projector.project(root(playerType = "Ready"))
        assertSame(first.catalogRows, second.catalogRows)
        assertSame(first.streams, second.streams)
        assertSame(first.library, second.library)
        assertSame(first.details, second.details)
        assertSame(first.addons, second.addons)
        assertEquals(summary(CoreProjection.project(root(playerType = "Ready"))), summary(second))
    }

    @Test fun aChangedSectionIsProjectedAgainAndTheOthersAreNot() {
        val projector = CoreProjector()
        val first = projector.project(root())
        val renamed = projector.project(root(streamName = "Two"))
        assertNotSame(first.streams, renamed.streams)
        assertEquals("Two", renamed.streams.single().streams.single().payload["name"].toString().trim('"'))
        assertSame(first.catalogRows, renamed.catalogRows)
        assertSame(first.library, renamed.library)
        val library = projector.project(root(streamName = "Two", libraryName = "Film II"))
        assertEquals("Film II", library.library.single().name)
        assertSame(renamed.streams, library.streams)
    }

    @Test fun aKeptSectionStillReportsItsErrors() {
        val failing = """{"type":"Err","content":{"type":"UnexpectedResponse","content":"x"}}"""
        val projector = CoreProjector()
        val first = projector.project(root(boardContent = failing))
        val second = projector.project(root(boardContent = failing, playerType = "Ready"))
        assertTrue(first.errors.any { it.operation == CoreOperation.CATALOG })
        assertEquals(first.errors.map { listOf(it.operation, it.requestKey, it.category) }, second.errors.map { listOf(it.operation, it.requestKey, it.category) })
        assertSame(first.catalogRows, second.catalogRows)
        // And once the catalog loads, its error goes with it.
        assertTrue(projector.project(root()).errors.none { it.operation == CoreOperation.CATALOG })
    }

    @Test fun everySnapshotMatchesAFreshProjection() {
        val projector = CoreProjector()
        val steps = listOf(root(), root(playerType = "Ready"), root(streamName = "Two"), root(libraryName = "Other"),
            root(boardContent = """{"type":"Loading"}"""), root())
        for (step in steps) assertEquals(summary(CoreProjection.project(step)), summary(projector.project(step)))
    }
}
