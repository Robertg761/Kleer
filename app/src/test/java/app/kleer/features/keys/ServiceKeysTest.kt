package app.kleer.features.keys

import app.kleer.features.SecretStore
import app.kleer.settings.AppSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceKeysTest {
    private val secrets = SecretStore.inMemory()
    private val keys = ServiceKeys(secrets)

    private fun state(service: Service = Service.MdbList) = runBlocking { keys.state(service).filterNotNull().first() }

    @Test fun startsUnsetThenSetsReplacesAndClears() = runBlocking {
        assertEquals(KeyState.NotSet, state())
        assertNull(keys.get(Service.MdbList))
        keys.set(Service.MdbList, "  abcdefgh1234  ")
        assertEquals("abcdefgh1234", keys.get(Service.MdbList))
        assertEquals(KeyState(true, "1234", KeyCheck.Unchecked), state())
        keys.markChecked(Service.MdbList, accepted = true)
        assertEquals(KeyCheck.Accepted, state().check)
        keys.set(Service.MdbList, "zzzzzzzz9876")
        assertEquals("A new key is checked again", KeyState(true, "9876", KeyCheck.Unchecked), state())
        keys.clear(Service.MdbList)
        assertEquals(KeyState.NotSet, state())
        assertNull(keys.get(Service.MdbList))
        assertNull(secrets.get("service-key-mdblist"))
    }

    @Test fun aRefusedKeyIsNotHandedOutUntilReplaced() = runBlocking {
        keys.set(Service.MdbList, "abcdefgh1234")
        keys.markChecked(Service.MdbList, accepted = false)
        assertFalse(state().usable)
        assertNull(keys.get(Service.MdbList))
        assertFalse(keys.usable(Service.MdbList).first())
        keys.set(Service.MdbList, "fresh-key-5678")
        assertTrue(state().usable)
        assertEquals("fresh-key-5678", keys.get(Service.MdbList))
    }

    @Test fun servicesAreSeparate() = runBlocking {
        keys.set(Service.Tmdb, "tmdbkey00001111")
        assertEquals(KeyState.NotSet, state(Service.MdbList))
        assertEquals("1111", state(Service.Tmdb).lastFour)
    }

    @Test fun keysLiveInTheSecretStoreNeverInAppSettings() = runBlocking {
        val settings = AppSettings.inMemory(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        keys.set(Service.MdbList, "secret-value-0000")
        assertEquals("secret-value-0000", secrets.get(Service.MdbList.secretName))
        // ServiceKeys has no AppSettings at all: nothing it does can write there.
        assertTrue(ServiceKeys::class.java.declaredFields.none { AppSettings::class.java.isAssignableFrom(it.type) })
        assertFalse(state().toString().contains("secret-value"))
        assertFalse(settings.toString().contains("secret-value"))
    }

    @Test fun oneInstancePerSecretStore() {
        assertSame(ServiceKeys.of(secrets), ServiceKeys.of(secrets))
    }

    @Test fun keyCheckReadsTheServicesAnswers() = runBlocking {
        val asked = mutableListOf<String>()
        fun http(status: Int) = ServiceHttp { url, headers -> asked += url + headers.keys; ServiceAnswer(status, "{}") }
        assertEquals(KeyCheck.Accepted, KeyChecker.check(Service.MdbList, "k1", http(200)))
        assertEquals(KeyCheck.NotAccepted, KeyChecker.check(Service.MdbList, "k1", http(403)))
        assertEquals(KeyCheck.NotAccepted, KeyChecker.check(Service.Tmdb, "k1", http(401)))
        assertEquals("Offline: saved, tried on first use", KeyCheck.Unchecked, KeyChecker.check(Service.MdbList, "k1", http(0)))
        assertEquals(KeyCheck.Unchecked, KeyChecker.check(Service.MdbList, "k1", http(500)))
        assertEquals("https://api.mdblist.com/user?apikey=k1[]", asked[0])
        assertEquals("https://api.themoviedb.org/3/configuration?api_key=k1[]", asked[2])
    }

    @Test fun savingWordsEachOutcome() = runBlocking {
        val refused = saveServiceKey(keys, Service.MdbList, "bad", ServiceHttp { _, _ -> ServiceAnswer(401, null) })
        assertEquals(false to ServiceKeyCopy.NotAccepted, refused)
        assertEquals("A refused key is not kept", KeyState.NotSet, state())
        val offline = saveServiceKey(keys, Service.MdbList, "offline-key", ServiceHttp { _, _ -> ServiceAnswer(0, null) })
        assertEquals(true to ServiceKeyCopy.SavedUnchecked, offline)
        assertEquals(KeyCheck.Unchecked, state().check)
        val good = saveServiceKey(keys, Service.MdbList, "good-key-4321", ServiceHttp { _, _ -> ServiceAnswer(200, "{}") })
        assertEquals(true to ServiceKeyCopy.Saved, good)
        assertEquals(KeyState(true, "4321", KeyCheck.Accepted), state())
        assertEquals(false to "Paste the key first.", saveServiceKey(keys, Service.MdbList, "   "))
    }

    @Test fun theStateLineShowsOnlyTheLastFour() {
        assertEquals("Not set", ServiceKeyCopy.state(KeyState.NotSet))
        assertEquals("Set, ends in …abcd", ServiceKeyCopy.state(KeyState(true, ServiceKeys.lastFour("0123456789abcd"), KeyCheck.Accepted)))
        assertEquals("Not accepted, ends in …abcd. Replace it.", ServiceKeyCopy.state(KeyState(true, "abcd", KeyCheck.NotAccepted)))
    }
}
