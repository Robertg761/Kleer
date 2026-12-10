package app.kleer.platform

import android.app.SearchManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import app.kleer.core.CatalogRow
import app.kleer.core.MediaItem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What the TV's search and the remote's microphone send Kleer, and how each is read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchIntentsTest {
    @After fun clearInbox() { PlatformInbox.pending.value?.let(PlatformInbox::consume) }

    @Test fun aChosenResultOpensThatTitle() {
        assertEquals(PlatformRequest.OpenTitle("movie", "tt0133093"),
            SearchIntents.read(Intent(Intent.ACTION_VIEW, Uri.parse("kleer://title/movie/tt0133093"))))
        // As the search framework joins the suggestion's link and its id.
        assertEquals(PlatformRequest.OpenTitle("series", "tt0903747"),
            SearchIntents.read(Intent(Intent.ACTION_VIEW, Uri.parse("kleer://title/series%3Att0903747"))))
        assertEquals(PlatformRequest.OpenTitle("movie", "tt1"),
            SearchIntents.read(Intent(Intent.ACTION_VIEW, Uri.parse(SearchIntents.titleUri("movie", "tt1")))))
        // A suggestion delivered with the search action keeps its link.
        assertEquals(PlatformRequest.OpenTitle("movie", "tt2"),
            SearchIntents.read(Intent(Intent.ACTION_SEARCH, Uri.parse("kleer://title/movie:tt2"))))
    }

    @Test fun anythingElseInALinkIsIgnored() {
        listOf("kleer://title/channel/x", "kleer://title/movie", "kleer://title/movie/tt1/extra", "kleer://other/movie/tt1",
            "https://title/movie/tt1", "kleer://title/movie/bad%20id", "kleer://title/movie/" + "a".repeat(300)).forEach {
            assertNull(it, SearchIntents.read(Intent(Intent.ACTION_VIEW, Uri.parse(it))))
        }
        assertNull(SearchIntents.read(Intent(Intent.ACTION_VIEW)))
        assertNull(SearchIntents.read(Intent(Intent.ACTION_MAIN)))
        assertNull(SearchIntents.read(null))
    }

    @Test fun searchForXOpensSearch() {
        assertEquals(PlatformRequest.Search("the matrix"),
            SearchIntents.read(Intent(Intent.ACTION_SEARCH).putExtra(SearchManager.QUERY, "  the   matrix ")))
        assertEquals(PlatformRequest.Search("dune"),
            SearchIntents.read(Intent(SearchIntents.GMS_SEARCH_ACTION).putExtra(SearchManager.QUERY, "dune")))
        assertNull(SearchIntents.read(Intent(Intent.ACTION_SEARCH).putExtra(SearchManager.QUERY, "   ")))
        assertNull(SearchIntents.read(Intent(Intent.ACTION_SEARCH)))
        assertEquals(200, (SearchIntents.read(Intent(Intent.ACTION_SEARCH).putExtra(SearchManager.QUERY, "x".repeat(500)))
            as PlatformRequest.Search).query.length)
    }

    @Test fun playXFindsX() {
        assertEquals(PlatformRequest.PlayBest("breaking bad"), SearchIntents.read(
            Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, "breaking bad")))
        assertEquals(PlatformRequest.PlayBest("Dune"), SearchIntents.read(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(SearchManager.QUERY, "").putExtra(MediaStore.EXTRA_MEDIA_TITLE, "Dune")))
        // "Play something on Kleer": nothing to find, Kleer just opens.
        assertNull(SearchIntents.read(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, "")))
    }

    @Test fun theEntryPassesTheRequestOnAndBringsKleerForward() {
        val controller = Robolectric.buildActivity(PlatformEntryActivity::class.java,
            Intent(Intent.ACTION_SEARCH).putExtra(SearchManager.QUERY, "dune")).create()
        val activity = controller.get()
        assertEquals(PlatformRequest.Search("dune"), PlatformInbox.pending.value?.request)
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(ComponentName(activity, "app.kleer.MainActivity"), started.component)
        assertNull("nothing of the request rides on the intent", started.action)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(activity.isFinishing)
    }

    @Test fun anUnreadableRequestStillOpensKleer() {
        val activity = Robolectric.buildActivity(PlatformEntryActivity::class.java, Intent(Intent.ACTION_SEARCH)).create().get()
        assertNull(PlatformInbox.pending.value)
        assertEquals(ComponentName(activity, "app.kleer.MainActivity"), shadowOf(activity).nextStartedActivity.component)
    }

    @Test fun theNewestRequestWins() {
        PlatformInbox.post(PlatformRequest.Search("one"))
        val first = PlatformInbox.pending.value!!
        PlatformInbox.post(PlatformRequest.Search("one"))
        val second = PlatformInbox.pending.value!!
        assertTrue(first !== second)
        PlatformInbox.consume(first)
        assertEquals(second, PlatformInbox.pending.value)
        PlatformInbox.consume(second)
        assertNull(PlatformInbox.pending.value)
    }

    private fun item(id: String, name: String, year: String? = null, type: String = "movie") =
        MediaItem(id, type, name, payload = buildJsonObject { put("id", id); put("type", type); put("name", name); year?.let { put("releaseInfo", it) } })
    private fun rows(vararg items: MediaItem) = listOf(CatalogRow("k", "a", "movie", "top", "Popular", items.toList(), false))

    @Test fun playPicksTheTitleItselfAndNeverAGuess() {
        val found = rows(item("1", "The Matrix Reloaded"), item("2", "The Matrix"), item("3", "Matrix", type = "series"))
        assertEquals("2", PlayMatch.best("the matrix", found)?.id)
        // Without the article, the same title.
        assertEquals("2", PlayMatch.best("matrix", found)?.id)
        // Only near titles: no guess.
        assertNull(PlayMatch.best("the matr", found))
        assertNull(PlayMatch.best("matrix reloaded 2", found))
        val dunes = rows(item("a", "Dune", "1984"), item("b", "Dune", "2021"), item("c", "Dune: Part Two", "2024"))
        assertEquals("a", PlayMatch.best("dune", dunes)?.id)
        assertEquals("b", PlayMatch.best("dune 2021", dunes)?.id)
        assertNull(PlayMatch.best("dune 1999", dunes))
        assertEquals("x", PlayMatch.best("blade runner 2049", rows(item("y", "Blade Runner", "1982"), item("x", "Blade Runner 2049", "2017")))?.id)
    }
}
