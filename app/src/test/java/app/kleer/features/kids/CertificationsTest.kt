package app.kleer.features.kids

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CertificationsTest {
    @Test fun filmsAndTvShareOneLadder() {
        assertEquals(0, Certifications.rung("G")); assertEquals(0, Certifications.rung("TV-Y")); assertEquals(0, Certifications.rung("TV-G"))
        assertEquals(1, Certifications.rung("PG")); assertEquals(1, Certifications.rung("TV-Y7")); assertEquals(1, Certifications.rung("TV-PG"))
        assertEquals(2, Certifications.rung("PG-13")); assertEquals(2, Certifications.rung("TV-14"))
        assertEquals(3, Certifications.rung("R")); assertEquals(3, Certifications.rung("NC-17")); assertEquals(3, Certifications.rung("TV-MA"))
    }

    @Test fun oddSpellingsAreForgivenAndNonRatingsAreUnknown() {
        assertEquals(2, Certifications.rung("pg-13")); assertEquals(2, Certifications.rung(" PG13 ")); assertEquals(1, Certifications.rung("TV PG"))
        assertEquals(1, Certifications.rung("TVPG")); assertEquals(3, Certifications.rung("Rated R")); assertEquals(1, Certifications.rung("TV-Y7-FV"))
        listOf(null, "", " ", "NR", "Not Rated", "Unrated", "18", "12A", "M").forEach { assertNull(it, Certifications.rung(it)) }
    }

    @Test fun aLimitAllowsItsRungAndBelowAndNeverUnknown() {
        assertTrue(KidsLimit.LittleKids.allows("G")); assertFalse(KidsLimit.LittleKids.allows("PG")); assertFalse(KidsLimit.LittleKids.allows("TV-Y7"))
        assertTrue(KidsLimit.Kids.allows("TV-PG")); assertFalse(KidsLimit.Kids.allows("PG-13"))
        assertTrue(KidsLimit.Teens.allows("TV-14")); assertFalse(KidsLimit.Teens.allows("R")); assertFalse(KidsLimit.Teens.allows("TV-MA"))
        KidsLimit.entries.forEach { assertFalse(it.allows(null)); assertFalse(it.allows("NR")) }
        assertEquals("Kids (up to PG, TV-PG)", KidsLimit.Kids.label)
    }
}
