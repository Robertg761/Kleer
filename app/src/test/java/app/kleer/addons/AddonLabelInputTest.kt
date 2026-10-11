package app.kleer.addons

import org.junit.Assert.*
import org.junit.Test

class AddonLabelInputTest {
    @Test fun labelInputRedactsPrivateLinksBeforeTheyCanBeDisplayed() {
        val label = safeAddonLabelInput("Living room https://provider.test/private-token/manifest.json")
        assertEquals("Living room [private address]", label)
        assertFalse(label.contains("private-token"))
    }

    @Test fun labelInputBoundsLengthAndRemovesControlCharactersWithoutEatingTypingSpaces() {
        assertEquals("Living room ", safeAddonLabelInput("Living\u0000\nroom "))
        assertEquals(60, safeAddonLabelInput("a".repeat(80)).length)
        assertEquals("", safeAddonLabelInput(""))
    }
}
