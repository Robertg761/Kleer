package app.kleer.browse

import app.kleer.ui.heroSynopsis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfTitleTest {
    @Test fun namesGainTheirMediaType() {
        assertEquals("Popular Movies", shelfTitle("Popular", "movie").heading)
        assertEquals("Featured Series", shelfTitle("Featured", "series").heading)
    }

    @Test fun nameThatAlreadySaysTheTypeIsKept() {
        assertEquals("Top Movies", shelfTitle("Top Movies", "movie").heading)
    }

    @Test fun schemaNamesBecomePlainWords() {
        val channel = shelfTitle("Catalog Channel", "channel")
        assertEquals("Channels", channel.heading)
        assertTrue(channel.generic)
        assertEquals("Latest episodes", shelfTitle("Last videos", "series").heading)
        assertEquals("Upcoming episodes", shelfTitle("Calendar videos", "series").heading)
        assertFalse(shelfTitle("Popular", "movie").generic)
    }

    @Test fun synopsisEndsOnASentenceOrAWholeWord() {
        val text = "A quiet town hides a loud secret. Nobody leaves and nobody asks why the clocks all stopped at midnight."
        assertEquals("A quiet town hides a loud secret.", heroSynopsis(text, 60))
        val words = heroSynopsis("one two three four five six seven eight nine ten eleven twelve", 30)
        assertTrue(words, words.endsWith("…"))
        assertFalse(words, words.dropLast(1).endsWith(" "))
        assertEquals("short", heroSynopsis("short", 30))
    }

    @Test fun aCinemetaPosterNamesItsBackdrop() {
        assertEquals("https://images.metahub.space/background/medium/tt32093575/img",
            backdropForPoster("https://images.metahub.space/poster/small/tt32093575/img"))
        assertEquals(null, backdropForPoster("https://example.test/poster/small/tt1/img"))
        assertEquals(null, backdropForPoster("https://images.metahub.space/poster/small/tt1/extra/img"))
        assertEquals(null, backdropForPoster(null))
    }
}
