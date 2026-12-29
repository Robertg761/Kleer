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
        assertTrue(message, message.contains("Uninstalling Kleer deletes data"))
        assertFalse(message, message.contains("by hand"))
        assertTrue(message.endsWith("."))
    }

    @Test fun preflightUsesTheWholeReleaseFingerprintAndRequiresPositiveEvidenceOfAMismatch() {
        assertNull(AppUpdater.releaseSigningProblem(null))
        assertNull(AppUpdater.releaseSigningProblem(emptySet()))
        assertNull(AppUpdater.releaseSigningProblem(setOf(release)))
        assertNotNull(AppUpdater.releaseSigningProblem(setOf(release.dropLast(1) + "8")))
        assertNotNull(AppUpdater.releaseSigningProblem(setOf(release, "01234567")))
        val root = generateSequence(java.io.File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
            .first { it.resolve(".github/workflows/release.yml").isFile }
        assertTrue(root.resolve(".github/workflows/release.yml").readText().contains("KLEER_RELEASE_CERT_SHA256: $release"))
    }

    @Test fun anotherCheckKeepsTheArchiveMismatchUntilTheApkChanges() {
        val apk = ReleaseInfo("1.2.3", "https://example.test", 100, "a".repeat(64), "Notes")
        val problem = requireNotNull(AppUpdater.signerMismatch(setOf(release), setOf("01234567")))
        val state = UpdateState(available = apk, signingProblem = problem)
        val checked = state.checkedRelease(apk.copy(notes = "Updated notes"), setOf(release), true)
        assertEquals(problem, checked.signingProblem)
        assertNull(checked.checkedRelease(apk.copy(sha256 = "b".repeat(64)), setOf(release), true).signingProblem)
        assertNull(checked.checkedRelease(null, setOf(release), false).signingProblem)
    }

    @Test fun incompatibleInstallNeverOffersAnExistingDownload() {
        val apk = ReleaseInfo("1.2.3", "https://example.test", 100, "a".repeat(64), "Notes")
        val state = UpdateState(available = apk, phase = UpdatePhase.READY, progress = 1f)
        val checked = state.checkedRelease(apk, setOf("01234567"), true)
        assertNotNull(checked.signingProblem)
        assertEquals(UpdatePhase.IDLE, checked.phase)
        assertEquals(0f, checked.progress, 0f)
        assertEquals(UpdatePhase.READY, state.checkedRelease(apk, setOf(release), true).phase)
    }

    @Test fun fingerprintIsTheCertificatesSha256() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", AppUpdater.fingerprint(ByteArray(0)))
    }
}
