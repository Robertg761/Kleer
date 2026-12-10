package app.kleer.features.kids

import app.kleer.features.SecretStore
import app.kleer.settings.AppSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePinTest {
    @Test fun aPinIsKeptOnlyAsASaltedHashThatVerifies() {
        val a = ProfilePin.hash("1234", iterations = 1000)
        val b = ProfilePin.hash("1234", iterations = 1000)
        assertFalse(a.contains("1234"))
        assertNotEquals("each hash has its own salt", a, b)
        assertTrue(ProfilePin.verify("1234", a))
        assertTrue(ProfilePin.verify("1234", b))
        assertFalse(ProfilePin.verify("1235", a))
        assertFalse(ProfilePin.verify("123", a))
        assertFalse(ProfilePin.verify("abcd", a))
        assertFalse(ProfilePin.verify("1234", null))
        assertFalse(ProfilePin.verify("1234", "garbage"))
        assertFalse(ProfilePin.verify("1234", "p1\$x\$y\$z"))
    }

    @Test fun onlyFourDigitsAreAPin() {
        assertTrue(ProfilePin.isWellFormed("0000"))
        assertFalse(ProfilePin.isWellFormed("12345"))
        assertFalse(ProfilePin.isWellFormed("12a4"))
        assertFalse(ProfilePin.isWellFormed(""))
    }

    @Test fun fiveWrongTriesLockForAWhileThenTheRightPinWorks() {
        var now = 1_000_000L
        val attempts = PinAttempts { now }
        repeat(4) { i -> assertEquals(PinResult.Wrong(4 - i), attempts.attempt("p") { false }) }
        val locked = attempts.attempt("p") { false }
        assertEquals(PinResult.Locked(now + PinAttempts.LockMs), locked)
        // Even the right PIN is not checked while locked.
        assertTrue(attempts.attempt("p") { true } is PinResult.Locked)
        assertEquals("Too many wrong tries. Try again in 30 seconds.", pinMessage(locked, now))
        assertTrue(attempts.attempt("other") { true } == PinResult.Right)
        now += PinAttempts.LockMs + 1
        assertEquals(PinResult.Right, attempts.attempt("p") { true })
        assertEquals(PinResult.Wrong(4), attempts.attempt("p") { false })
        assertEquals("Wrong PIN. 4 tries left.", pinMessage(PinResult.Wrong(4), now))
        assertEquals("Wrong PIN. 1 try left.", pinMessage(PinResult.Wrong(1), now))
    }

    @Test fun locksGrowLongerAndSurviveARestartSoAPinCannotBeGuessedInAnEvening() = runBlocking {
        val settings = AppSettings.inMemory(); val secrets = SecretStore.inMemory()
        var now = 1_000_000L
        ProfileGuard(settings, secrets) { now }.setPin("main", "2468")
        fun fiveWrong(guard: ProfileGuard): PinResult { var last: PinResult? = null; repeat(5) { last = runBlocking { guard.check("main", "0000") } }; return last!! }
        val first = fiveWrong(ProfileGuard(settings, secrets) { now })
        assertEquals(PinResult.Locked(now + 30_000), first)
        // Kleer closed and opened again: still locked, and no fresh tries.
        assertTrue(ProfileGuard(settings, secrets) { now }.check("main", "2468") is PinResult.Locked)
        now += 30_001
        val restarted = ProfileGuard(settings, secrets) { now }
        repeat(4) { restarted.check("main", "0000") }
        val reopened = ProfileGuard(settings, secrets) { now }
        // The fifth wrong try in a row, though Kleer restarted in between, locks again, for twice as long.
        assertEquals(PinResult.Locked(now + 60_000), reopened.check("main", "1111"))
        now += 60_001
        assertEquals(PinResult.Locked(now + 120_000), fiveWrong(reopened))
        assertEquals(PinAttempts.MaxLockMs, PinAttempts.lockMs(40))
        // The right PIN ends it all: the next lock is 30 s again.
        now += 120_001
        assertEquals(PinResult.Right, reopened.check("main", "2468"))
        assertEquals(PinResult.Locked(now + 30_000), fiveWrong(reopened))
    }

    @Test fun theGuardStoresTheHashInSecretsAndTheFlagsInSettings() = runBlocking {
        val settings = AppSettings.inMemory(); val secrets = SecretStore.inMemory()
        var now = 10L
        val guard = ProfileGuard(settings, secrets) { now }
        assertFalse(guard.hasPin("p1"))
        assertEquals(PinResult.Right, guard.check("p1", "0000"))
        guard.setPin("p1", "2468")
        assertTrue(guard.hasPin("p1"))
        val stored = secrets.get(ProfileGuard.secretName("p1"))!!
        assertFalse(stored.contains("2468"))
        assertEquals(PinResult.Wrong(4), guard.check("p1", "1111"))
        assertEquals(PinResult.Right, guard.check("p1", "2468"))
        val lock = GuardLock(guard) { now }
        assertEquals("p1", lock.pinFor("p1", "p2", "p0")); assertEquals(null, lock.pinFor("p2", "p1", "p0"))
        // Leaving a kids profile asks the main profile's PIN once it has one.
        guard.setKids("p3", true)
        assertEquals(null, lock.pinFor("p2", "p3", "p0"))
        guard.setPin("p0", "9999")
        assertEquals("p0", lock.pinFor("p2", "p3", "p0"))
        // Even to a profile with its own PIN: leaving a kids profile takes the main profile's PIN.
        assertEquals("p0", lock.pinFor("p1", "p3", "p0"))
        // Profiles cannot be added, renamed or deleted from a kids profile.
        assertFalse(lock.mayManage("p3")); assertTrue(lock.mayManage("p2")); assertTrue(lock.mayManage(null))
        assertEquals(null, lock.check("p1", "2468"))
        assertEquals("Wrong PIN. 4 tries left.", lock.check("p1", "0000"))
        guard.setPin("p1", null)
        assertFalse(guard.hasPin("p1"))
        assertEquals(null, secrets.get(ProfileGuard.secretName("p1")))
    }

    @Test fun theServiceCopyWinsOnlyWhenNewer() = runBlocking {
        val settings = AppSettings.inMemory(); val secrets = SecretStore.inMemory()
        var now = 100L
        val guard = ProfileGuard(settings, secrets) { now }
        guard.setKids("p1", true, KidsLimit.LittleKids)
        guard.merge("p1", ServiceProfileGuard(null, false, null, updatedAt = 50))
        assertTrue("older service copy ignored", guard.isKids("p1"))
        val hash = ProfilePin.hash("1357", iterations = 1000)
        guard.merge("p1", ServiceProfileGuard(hash, true, KidsLimit.Teens, updatedAt = 200))
        assertTrue(guard.hasPin("p1")); assertEquals(KidsLimit.Teens, guard.limit("p1")); assertEquals(200L, guard.updatedAt("p1"))
        assertEquals(PinResult.Right, guard.check("p1", "1357"))
    }
}
