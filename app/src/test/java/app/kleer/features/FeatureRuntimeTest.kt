package app.kleer.features

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The process-lifetime seams: the in-memory secret store, [Placement] and the start-once guard. */
class FeatureRuntimeTest {
    @After fun tearDown() { FeatureRegistry.installForTests(null); FeatureStarter.resetForTests() }

    @Test fun theMemorySecretStoreKeepsAndRemovesAndRefusesOddNames() = runBlocking {
        val secrets = SecretStore.inMemory()
        assertNull(secrets.get("simkl-token"))
        secrets.set("simkl-token", "abc")
        assertEquals("abc", secrets.get("simkl-token"))
        secrets.set("simkl-token", null)
        assertNull(secrets.get("simkl-token"))
        assertTrue(runCatching { secrets.set("../escape", "x") }.isFailure)
    }

    @Test fun placementSaysWhereSomethingShows() {
        assertTrue(Placement.Everywhere.shows(true) && Placement.Everywhere.shows(false))
        assertTrue(Placement.PhoneOnly.shows(false) && !Placement.PhoneOnly.shows(true))
        assertTrue(Placement.TelevisionOnly.shows(true) && !Placement.TelevisionOnly.shows(false))
    }

    @Test fun theInboxKeepsTheNewestRequestUntilTaken() {
        FeatureInbox.open("a")
        FeatureInbox.open("b", "x")
        val request = FeatureInbox.pending.value!!
        assertEquals("b", request.id); assertEquals("x", request.argument)
        FeatureInbox.taken(request)
        assertNull(FeatureInbox.pending.value)
    }
}
