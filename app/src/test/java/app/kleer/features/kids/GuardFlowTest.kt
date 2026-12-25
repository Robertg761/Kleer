package app.kleer.features.kids

import app.kleer.features.SecretStore
import app.kleer.settings.AppSettings
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardFlowTest {
    private val guard = ProfileGuard(AppSettings.inMemory(), SecretStore.inMemory())
    private fun flow(change: GuardChange, profile: String = "kid", key: Boolean = true) =
        GuardFlow(guard, profile, if (profile == "main") "Robert" else "Mia", "main", "Robert", change, key)

    @Test fun settingAPinTakesItTwiceAndChangingItNeedsTheOldOne() = runBlocking {
        val f = flow(GuardChange.SetPin)
        assertEquals("Choose a 4-digit PIN for Mia", f.state.value.prompt)
        f.enter("1234"); assertEquals("Enter the same PIN again", f.state.value.prompt)
        f.enter("4321"); assertEquals("The PINs didn't match.", f.state.value.message)
        f.enter("1234"); f.enter("1234")
        assertTrue(f.state.value.done); assertTrue(guard.hasPin("kid"))
        val change = flow(GuardChange.SetPin)
        assertEquals("the main profile has no PIN to vouch with", "Enter Mia's PIN", change.state.value.prompt)
        change.enter("0000"); assertEquals("Wrong PIN. 4 tries left.", change.state.value.message)
        change.enter("1234"); change.enter("5555"); change.enter("5555")
        assertTrue(change.state.value.done)
        assertEquals(PinResult.Right, guard.check("kid", "5555"))
    }

    @Test fun savingWaitsForStorageAndFailureCanBeRetried() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
        var fail = true
        val store = object : SecretStore {
            override suspend fun get(name: String): String? = null
            override suspend fun set(name: String, value: String?) {
                started.complete(Unit)
                resume.await()
                if (fail) error("Storage unavailable")
            }
        }
        val profile = ProfileGuard(AppSettings.inMemory(), store)
        val flow = GuardFlow(profile, "kid", "Mia", "main", "Robert", GuardChange.SetPin, true)
        flow.enter("1234")
        val job = launch { flow.enter("1234") }
        started.await()
        assertFalse(flow.state.value.done)
        assertTrue(flow.state.value.saving)
        resume.complete(Unit)
        job.join()
        assertFalse(flow.state.value.done)
        assertFalse(profile.hasPin("kid"))
        fail = false
        flow.enter("1234")
        assertTrue(flow.state.value.done)
        assertTrue(profile.hasPin("kid"))
    }

    @Test fun theMainPinRemovesAForgottenPin() = runBlocking {
        guard.setPin("kid", "1111"); guard.setPin("main", "2222")
        val f = flow(GuardChange.RemovePin)
        f.enter("2222")
        assertTrue(f.state.value.done); assertFalse(guard.hasPin("kid"))
    }

    @Test fun kidsModeAsksTheMainProfileToChooseAPinFirstAndThenNeedsIt() = runBlocking {
        val on = flow(GuardChange.KidsOn(KidsLimit.LittleKids))
        assertEquals("Choose a PIN for Robert. It's needed to leave or change a kids profile.", on.state.value.prompt)
        on.enter("2468"); on.enter("2468")
        assertTrue(on.state.value.done); assertTrue(guard.isKids("kid")); assertEquals(KidsLimit.LittleKids, guard.limit("kid"))
        assertTrue(guard.hasPin("main"))
        val off = flow(GuardChange.KidsOff)
        assertEquals("Enter Robert's PIN", off.state.value.prompt)
        off.enter("1357"); assertFalse(off.state.value.done); assertTrue(guard.isKids("kid"))
        off.enter("2468"); assertTrue(off.state.value.done); assertFalse(guard.isKids("kid"))
    }

    @Test fun kidsOffIsAppliedWhenTheMainPinWasRemoved() = runBlocking {
        guard.setPin("main", "2468")
        guard.setKids("kid", true)
        guard.setPin("main", null)
        assertTrue(flow(GuardChange.KidsOff).state.value.done)
        assertFalse(guard.isKids("kid"))
    }

    @Test fun kidsModeNeedsAKeyAndIsNotForTheMainProfile() {
        assertEquals("Needs an MDBList key (Settings > Service keys).", flow(GuardChange.KidsOn(KidsLimit.Kids), key = false).state.value.refused)
        assertEquals("The main profile can't be a kids profile.", flow(GuardChange.KidsOn(KidsLimit.Kids), profile = "main").state.value.refused)
    }
}
