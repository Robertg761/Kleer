package app.kleer.update

import org.junit.Assert.*
import org.junit.Test

class SigningKeyTest {
    private val release = "f9219fe6ac028d8214a1b77b49733bbb673574733c0dd0cf96188ebc70e87527"

    @Test fun theSameKeyIsNoMismatch() {
        assertNull(AppUpdater.signerMismatch(setOf(release), setOf(release)))
    }

    @Test fun aDifferentKeyNamesBothFingerprints() {
        val message = AppUpdater.signerMismatch(setOf("0123456789abcdef"), setOf(release))!!
        assertTrue(message, message.contains("update f9219fe6"))
        assertTrue(message, message.contains("installed 01234567"))
        assertTrue(message.endsWith("."))
    }

    @Test fun fingerprintIsTheCertificatesSha256() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", AppUpdater.fingerprint(ByteArray(0)))
    }
}
