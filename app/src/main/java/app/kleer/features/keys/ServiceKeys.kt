package app.kleer.features.keys

import app.kleer.features.ContentFilterEnv
import app.kleer.features.FeatureEnv
import app.kleer.features.FeatureStartEnv
import app.kleer.features.SecretStore
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An outside service Kleer can use with the viewer's own free key ("Paste them once in Settings"). */
enum class Service(internal val secretName: String, val displayName: String) {
    /** mdblist.com: scores (IMDb, Rotten Tomatoes, Metacritic) and age certifications by IMDb id. */
    MdbList("service-key-mdblist", "MDBList"),
    /** themoviedb.org: film series, people and more (API key, v3; a v4 read access token works too). */
    Tmdb("service-key-tmdb", "TMDB"),
}

/** What the service said about the key. */
enum class KeyCheck {
    /** Not asked yet (saved while offline, or the service has no cheap check): it is tried on first use. */
    Unchecked,
    Accepted,
    /** The service refused it (HTTP 401/403). Features leave it alone until it is replaced. */
    NotAccepted,
}

/** A key's state without the key: safe to show and to keep in UI state. */
data class KeyState(val set: Boolean, val lastFour: String?, val check: KeyCheck) {
    /** A key a feature may use: set and not refused. */
    val usable: Boolean get() = set && check != KeyCheck.NotAccepted
    companion object { val NotSet = KeyState(false, null, KeyCheck.Unchecked) }
}

/**
 * The viewer's keys for outside services, per device, kept in [SecretStore] (encrypted, never backed up, never synced,
 * never in `AppSettings`). Never log a key or put it in UI state: show [KeyState.lastFour] only.
 *
 * Get the one instance for an env with `env.serviceKeys` (a [FeatureEnv], [ContentFilterEnv] or [FeatureStartEnv]).
 * A feature that needs a key stays hidden while `state(service)` is not [KeyState.usable].
 *
 * ```kotlin
 * val mdb by env.serviceKeys.state(Service.MdbList).collectAsState()   // KeyState? (null until read)
 * scope.launch { val key = env.serviceKeys.get(Service.MdbList) ?: return@launch; ...
 *     if (status == 401) env.serviceKeys.markChecked(Service.MdbList, accepted = false) }
 * ```
 */
internal class ServiceKeys internal constructor(private val secrets: SecretStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val states = Service.entries.associateWith { MutableStateFlow<KeyState?>(null) }

    // Under the lock: a first read that was slow to finish must not put back a state older than a key set meanwhile.
    init { scope.launch { lock.withLock { Service.entries.forEach { refresh(it) } } } }

    /** The key's state as it changes; null until it has been read (a few milliseconds after first use). */
    fun state(service: Service): StateFlow<KeyState?> = states.getValue(service).asStateFlow()

    /** Whether a usable key is there, once read: false while unset or refused. */
    fun usable(service: Service): Flow<Boolean> = state(service).filterNotNull().map { it.usable }.distinctUntilChanged()

    /** The key itself, or null when unset, unreadable or refused. For the request only: never store, show or log it. */
    suspend fun get(service: Service): String? {
        val key = secrets.get(service.secretName) ?: return null
        return key.takeIf { secrets.get(checkName(service)) != KeyCheck.NotAccepted.name }
    }

    /** Saves [key] (trimmed) in place of any earlier one, as [KeyCheck.Unchecked]. Throws when it could not be stored. */
    suspend fun set(service: Service, key: String) {
        val clean = key.trim()
        require(clean.isNotEmpty()) { "A key cannot be empty" }
        lock.withLock {
            secrets.set(service.secretName, clean)
            secrets.set(checkName(service), null)
            refresh(service)
        }
    }

    /** Removes the key. */
    suspend fun clear(service: Service) = lock.withLock {
        secrets.set(service.secretName, null)
        secrets.set(checkName(service), null)
        refresh(service)
    }

    /** Records what the service said about the key in use now (a check, or a 401 on first use). */
    suspend fun markChecked(service: Service, accepted: Boolean) = lock.withLock {
        if (secrets.get(service.secretName) == null) return@withLock
        secrets.set(checkName(service), (if (accepted) KeyCheck.Accepted else KeyCheck.NotAccepted).name)
        refresh(service)
    }

    private suspend fun refresh(service: Service) {
        val key = runCatching { secrets.get(service.secretName) }.getOrNull()
        val check = runCatching { secrets.get(checkName(service)) }.getOrNull()
            ?.let { name -> KeyCheck.entries.firstOrNull { it.name == name } } ?: KeyCheck.Unchecked
        states.getValue(service).value = if (key == null) KeyState.NotSet else KeyState(true, lastFour(key), check)
    }

    private fun checkName(service: Service) = service.secretName + "-check"

    companion object {
        private val instances = Collections.synchronizedMap(WeakHashMap<SecretStore, ServiceKeys>())

        /** The one [ServiceKeys] over [secrets] (all envs share the process's secret store, so they share this). */
        internal fun of(secrets: SecretStore): ServiceKeys = synchronized(instances) { instances.getOrPut(secrets) { ServiceKeys(secrets) } }

        /** The last four characters of a key, all that is ever shown after saving. */
        fun lastFour(key: String): String = key.trim().takeLast(4)
    }
}

internal val FeatureEnv.serviceKeys: ServiceKeys get() = ServiceKeys.of(secrets)
internal val ContentFilterEnv.serviceKeys: ServiceKeys get() = ServiceKeys.of(secrets)
internal val FeatureStartEnv.serviceKeys: ServiceKeys get() = ServiceKeys.of(secrets)
