package app.kleer.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.core.account.KleerProfile
import app.kleer.core.account.ProfileList
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsTest {
    private val hideWatched = booleanPreferencesKey("hide_watched")
    private val name = stringPreferencesKey("name")
    private fun unconfined() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test fun unsetKeysReadTheirDefaults() {
        val settings = AppSettings.inMemory()
        assertTrue(settings.loaded.value)
        assertNull(settings.get(hideWatched))
        assertFalse(settings.get(hideWatched, false))
        assertEquals("x", runBlocking { settings.flow(name, "x").first() })
    }

    @Test fun setIsReadAtOnceAndNullRemoves() {
        val store = MemoryDataStore()
        val settings = AppSettings(store, unconfined())
        settings.set(hideWatched, true)
        assertEquals(true, settings.get(hideWatched))
        assertEquals(true, runBlocking { settings.flow(hideWatched, false).first() })
        assertEquals(true, runBlocking { store.data.first()[hideWatched] })
        settings.set(hideWatched, null)
        assertNull(settings.get(hideWatched))
        assertNull(runBlocking { store.data.first()[hideWatched] })
    }

    @Test fun storedValuesAreReadAndAValueOfAnotherTypeReadsAsItsDefault() {
        // Written as a number by some earlier version, read today as a switch.
        val store = MemoryDataStore(mutablePreferencesOf(intPreferencesKey("hide_watched") to 3, name to "Robert"))
        val settings = AppSettings(store, unconfined())
        assertEquals("Robert", settings.get(name))
        assertNull(settings.get(hideWatched))
        assertFalse(settings.get(hideWatched, false))
        assertFalse(runBlocking { settings.flow(hideWatched, false).first() })
        settings.set(hideWatched, true)
        assertEquals(true, settings.get(hideWatched))
    }

    @Test fun aFailedWriteKeepsTheValueInMemoryAndDoesNotThrow() {
        val failing = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { emit(mutablePreferencesOf()) }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("disk full")
        }
        val settings = AppSettings(failing, unconfined())
        settings.set(name, "kept")
        settings.set(hideWatched, true)
        assertEquals("kept", settings.get(name))
        assertEquals(true, settings.get(hideWatched))
    }

    @Test fun aChangeMadeBeforeTheFileIsReadWinsOverIt() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : DataStore<Preferences> {
            val memory = MemoryDataStore(mutablePreferencesOf(name to "old", hideWatched to false))
            override val data: Flow<Preferences> = flow { gate.await(); emit(memory.data.first()) }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences) = memory.updateData(transform)
        }
        val settings = AppSettings(slow, unconfined())
        settings.set(hideWatched, true)
        assertFalse(settings.loaded.value)
        gate.complete(Unit)
        assertTrue(settings.loaded.value)
        assertEquals(true, settings.get(hideWatched))
        assertEquals("old", settings.get(name))
        assertEquals(true, runBlocking { slow.memory.data.first()[hideWatched] })
    }

    @Test fun profileScopedKeysKeepEachProfileApart() {
        val settings = AppSettings.inMemory()
        val robert = booleanPreferencesKey(profileKeyName("p1", "hide_watched"))
        val kids = booleanPreferencesKey(profileKeyName("p2", "hide_watched"))
        settings.set(robert, true)
        assertEquals(true, settings.get(robert))
        assertNull(settings.get(kids))
        assertTrue(profileKeyName("p1", "x") != profileKeyName("p2", "x"))
    }

    @Test fun theProfileIdIsTheCurrentProfileWhenSignedInAndGuestOtherwise() {
        val list = ProfileList(listOf(KleerProfile("main-id", "Robert", 0, true), KleerProfile("kid-id", "Kids", 1, false)), "kid-id")
        assertEquals(GuestProfileId, profileIdOf(null, list))
        assertEquals(GuestProfileId, profileIdOf(null, ProfileList(emptyList(), null)))
        assertEquals("kid-id", profileIdOf("r@example.com", list))
        assertEquals("main-id", profileIdOf("r@example.com", list.copy(current = null)))
        assertEquals(GuestProfileId, profileIdOf("r@example.com", ProfileList(emptyList(), null)))
    }

    @Test fun flowWaitsForTheFileAndAwaitLoadedReturnsOnceRead() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : DataStore<Preferences> {
            val memory = MemoryDataStore(mutablePreferencesOf(name to "stored"))
            override val data: Flow<Preferences> = flow { gate.await(); emit(memory.data.first()) }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences) = memory.updateData(transform)
        }
        val settings = AppSettings(slow, unconfined())
        val seen = mutableListOf<String>()
        val scope = unconfined()
        scope.launch { settings.flow(name, "default").collect { seen += it } }
        var awaited = false
        scope.launch { settings.awaitLoaded(); awaited = true }
        // Nothing before the file is read: never the default first and the stored value after.
        assertEquals(emptyList<String>(), seen)
        assertFalse(awaited)
        gate.complete(Unit)
        assertEquals(listOf("stored"), seen)
        assertTrue(awaited)
        scope.cancel()
    }

    @Test fun changesQueuedWhileAWriteRunsGoTogetherInOneEdit() {
        val firstWrite = kotlinx.coroutines.CompletableDeferred<Unit>()
        var edits = 0
        val counting = object : DataStore<Preferences> {
            val memory = MemoryDataStore()
            override val data: Flow<Preferences> = memory.data
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                edits++
                if (edits == 1) firstWrite.await()
                return memory.updateData(transform)
            }
        }
        val settings = AppSettings(counting, unconfined())
        settings.set(name, "1")
        repeat(20) { settings.set(intPreferencesKey("n"), it) }
        settings.set(name, "last")
        firstWrite.complete(Unit)
        assertEquals(2, edits)
        assertEquals("last", runBlocking { counting.memory.data.first()[name] })
        assertEquals(19, runBlocking { counting.memory.data.first()[intPreferencesKey("n")] })
    }
}
