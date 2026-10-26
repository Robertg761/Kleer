package app.kleer.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SafeDiagnosticsTextTest {
    @Test fun decodesCommonEntitiesInAddonText() {
        assertEquals("Ed O'Bannon & \"Friends\" <3", SafeDiagnostics.displayText("Ed O&apos;Bannon &amp; &quot;Friends&quot; &lt;3"))
        assertEquals("Café ☕", SafeDiagnostics.displayText("Caf&#233; &#x2615;"))
    }

    @Test fun leavesUnknownOrUnsafeEntitiesAlone() {
        assertEquals("&bogus; &#0; &#xD800;", SafeDiagnostics.displayText("&bogus; &#0; &#xD800;"))
    }

    @Test fun stillHidesAddressesThatEntitiesSpellOut() {
        assertEquals("see [private address]", SafeDiagnostics.displayText("see https://example.test/a?b=1&amp;c=2"))
    }
}
