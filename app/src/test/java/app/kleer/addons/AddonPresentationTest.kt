package app.kleer.addons

import org.junit.Assert.*
import org.junit.Test

class AddonPresentationTest {
    @Test fun manifestVocabularyReadsAsProductCopy() {
        assertEquals("Catalogs", resourceLabel("catalog"))
        assertEquals("Streams", resourceLabel("stream"))
        assertEquals("Subtitles", resourceLabel("subtitles"))
        assertEquals("Movies", typeLabel("movie"))
        assertEquals("Series", typeLabel("series"))
        assertEquals("TV", typeLabel("tv"))
        assertEquals("Custom thing", resourceLabel("custom_thing"))
    }

    @Test fun unknownTokensNeverLeakAddressesOrBlankBadges() {
        assertEquals("[private link]", resourceLabel("https://token@example.test/secret"))
        assertFalse(typeLabel("https://example.test/secret?token=1").contains("example.test"))
        assertEquals("Other", typeLabel("   "))
    }

    @Test fun catalogSummaryIsPlural() {
        assertEquals("No catalogs", catalogSummary(0))
        assertEquals("1 catalog", catalogSummary(1))
        assertEquals("8 catalogs", catalogSummary(8))
    }

    @Test fun summaryNamesStateOnlyWhenOff() {
        assertEquals("8 catalogs · Movies · Series", addonSummary(true, 8, listOf("movie", "series", "movie")))
        assertEquals("Off · No catalogs · Channels", addonSummary(false, 0, listOf("channel")))
        assertEquals("1 catalog", addonSummary(true, 1, emptyList()))
    }

    @Test fun tileTintAndMonogramAreDeterministic() {
        assertEquals(addonHue("Cinemeta"), addonHue("  cinemeta "), 0f)
        assertTrue(addonHue("WatchHub") in 0f..359f)
        assertEquals("C", addonInitial("cinemeta"))
        assertEquals("•", addonInitial("   "))
    }
}
