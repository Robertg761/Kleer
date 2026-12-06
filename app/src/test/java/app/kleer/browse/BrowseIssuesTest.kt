package app.kleer.browse

import androidx.compose.ui.unit.dp
import app.kleer.core.MediaItem
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issues #13, #16 and #33: About as the page's last stop, empty shelves, and search as you type. */
class BrowseIssuesTest {
    private fun movie() = MediaItem("tt1", "movie", "Film", payload = buildJsonObject { })

    @Test fun aboutIsAFocusStopOnlyWhenNothingFollowsIt() {
        assertTrue(aboutIsLastStop(detailRows(movie(), null, about = true, more = false)))
        assertFalse(aboutIsLastStop(detailRows(movie(), null, about = true, more = true)))
        assertFalse(aboutIsLastStop(detailRows(movie(), null, about = false, more = false)))
    }

    @Test fun anEmptyShelfCollapsesButLoadingAndFailedShelvesKeepTheirHeight() {
        assertEquals(0.dp, shelfMinHeight(ShelfPhase.Empty, 240.dp))
        assertEquals(240.dp, shelfMinHeight(ShelfPhase.Loading, 240.dp))
        assertEquals(240.dp, shelfMinHeight(ShelfPhase.Content, 240.dp))
        assertEquals(240.dp, shelfMinHeight(ShelfPhase.Error, 240.dp))
    }

    @Test fun typingRunsTheSearchOnceThereIsSomethingNewWorthLookingUp() {
        assertEquals("breaking bad", typedSearch("breaking bad", ""))
        assertEquals("du", typedSearch(" du", "dune"))
        // The space typed between two words is not a new search.
        assertNull(typedSearch("breaking ", "breaking"))
        // One letter matches too much to be worth a request.
        assertNull(typedSearch("b", ""))
        // Emptying the field clears the results at once.
        assertEquals("", typedSearch("  ", "dune"))
        assertNull(typedSearch("", ""))
    }
}
