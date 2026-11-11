package app.kleer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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

    @Test fun plainTextPassesThroughAndIsStillCappedAndCleaned() {
        val plain = "Dune: Part Two (2024)\nA boy; a worm - 100% sand."
        assertSame(plain, SafeDiagnostics.displayText(plain))
        assertEquals(2000, SafeDiagnostics.displayText("a".repeat(2500)).length)
        assertEquals("tab\tkept, bell dropped", SafeDiagnostics.displayText("tab\tkept, bell\u0007 dropped"))
        assertEquals("c1 dropped", SafeDiagnostics.displayText("c1\u0085 dropped"))
        assertEquals("ratio 16:9 and a note: fine", SafeDiagnostics.displayText("ratio 16:9 and a note: fine"))
        assertEquals("[private address]", SafeDiagnostics.displayText("STREMIO://host/path"))
    }
}
