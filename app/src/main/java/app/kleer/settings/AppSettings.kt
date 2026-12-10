package app.kleer.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import app.kleer.account.AccountRuntime
import app.kleer.core.CoreFacade
import app.kleer.core.account.ProfileList
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * This device's own settings that are not playback preferences (those stay in `PlaybackPreferences`). Kept on the
 * device only, never synced. Values live in memory and are written in the background: [set] changes [values] at once,
 * and a write that fails keeps the value for the rest of the run.
 *
 * Read with the reified [get] and [flow] (a value stored with another type reads as missing, never throws), or
 * [collectAsState] in a composable. Per-profile values use a key named with [profileKeyName].
 */
internal class AppSettings(private val dataStore: DataStore<Preferences>, scope: CoroutineScope) {
    private val mutableValues = MutableStateFlow(emptyPreferences())
    /** Every value, as now: empty until the file has been read ([loaded]), plus anything [set] since. */
    val values: StateFlow<Preferences> = mutableValues.asStateFlow()
    private val mutableLoaded = MutableStateFlow(false)
    /** True once the file has been read (or could not be, which leaves the defaults). */
    val loaded: StateFlow<Boolean> = mutableLoaded.asStateFlow()

    private class Edit(val key: Preferences.Key<*>, val value: Any?)
    private val writes = Channel<Edit>(Channel.UNLIMITED)
    /** Changes made before the file was read: applied over what it held. */
    private val early = mutableListOf<Edit>()

    init {
        scope.launch {
            val stored = try { dataStore.data.first() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            synchronized(early) {
                if (stored != null) mutableValues.value = stored.toMutablePreferences().apply { early.forEach { apply(it) } }.toPreferences()
                early.clear()
                mutableLoaded.value = true
            }
            // One write at a time, in order; changes queued meanwhile go together in one edit. A failed write is
            // dropped (and logged, without its values) and the values stay in memory for the rest of the run.
            for (edit in writes) {
                val batch = mutableListOf(edit)
                while (true) batch += writes.tryReceive().getOrNull() ?: break
                try { dataStore.edit { stored -> batch.forEach { stored.apply(it) } } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { writeFailed(failure) }
            }
        }
    }

    /** Waits until the file has been read (or could not be). */
    suspend fun awaitLoaded() { loaded.first { it } }

    /** [key]'s value without a type, read without copying the other values. */
    @PublishedApi @Suppress("UNCHECKED_CAST") internal fun raw(values: Preferences, key: Preferences.Key<*>): Any? =
        values[key as Preferences.Key<Any>]

    /** The value of [key], or null when it is not set or was stored with another type. */
    inline fun <reified T : Any> get(key: Preferences.Key<T>): T? = raw(values.value, key) as? T

    /** The value of [key], or [default]. */
    inline fun <reified T : Any> get(key: Preferences.Key<T>, default: T): T = get(key) ?: default

    /**
     * [key]'s value as it changes, [default] while unset. Emits only on a change of this key, and nothing until the
     * file has been read (so a value set in an earlier run is never preceded by [default]).
     */
    inline fun <reified T : Any> flow(key: Preferences.Key<T>, default: T): Flow<T> =
        combine(loaded, values) { loaded, values -> if (loaded) (raw(values, key) as? T ?: default) else Unloaded }
            .filter { it !== Unloaded }.map { @Suppress("UNCHECKED_CAST") (it as T) }.distinctUntilChanged()

    @PublishedApi internal object Unloaded

    /** Sets [key] (null removes it). [values] changes now; the file is written in the background. */
    fun <T> set(key: Preferences.Key<T>, value: T?) {
        val edit = Edit(key, value)
        // Queued inside the lock, so writes reach the file in the order the values changed.
        synchronized(early) {
            if (!mutableLoaded.value) early += edit
            mutableValues.update { it.toMutablePreferences().apply { apply(edit) }.toPreferences() }
            writes.trySend(edit)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun androidx.datastore.preferences.core.MutablePreferences.apply(edit: Edit) {
        val key = edit.key as Preferences.Key<Any>
        if (edit.value == null) remove(key) else set(key, edit.value)
    }

    companion object {
        /** Logged as the class name only: never a key or a value. */
        private fun writeFailed(failure: Exception) {
            runCatching { System.err.println("Kleer: app settings could not be saved (${failure.javaClass.simpleName})") }
        }
        /** Settings kept in memory only: tests and renders. */
        fun inMemory(scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)): AppSettings =
            AppSettings(MemoryDataStore(), scope)
    }
}

/** [key]'s value as state, [default] while unset. */
@Composable internal inline fun <reified T : Any> AppSettings.collectAsState(key: Preferences.Key<T>, default: T): State<T> {
    val flow = remember(this, key, default) { flow(key, default) }
    return flow.collectAsState(get(key) ?: default)
}

/** A DataStore that only keeps its value in memory. */
internal class MemoryDataStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
    private val state = MutableStateFlow(initial)
    override val data: Flow<Preferences> = state
    private val lock = kotlinx.coroutines.sync.Mutex()
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        lock.withLock { transform(state.value).also { state.value = it } }
}

/** One settings file per process (`datastore/app.preferences_pb`), read and written off the UI thread. */
internal object AppSettingsRuntime {
    private var instance: AppSettings? = null
    /** The file's one instance: DataStore allows only one per file and process, so it is never made twice. */
    private var created: AppSettings? = null

    @Synchronized fun get(context: Context): AppSettings =
        instance ?: (created ?: create(context.applicationContext).also { created = it }).also { instance = it }

    /** Tests and renders: settings kept in memory ([AppSettings.inMemory]); null goes back to the file's. */
    @Synchronized internal fun install(replacement: AppSettings?) { instance = replacement }

    private fun create(application: Context): AppSettings {
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(application.filesDir, "datastore/app.preferences_pb")
        return AppSettings(PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }, scope = io, produceFile = { file }), io)
    }
}

/** The profile id of a device that is not signed in (and of an account whose profiles are not known yet). */
internal const val GuestProfileId = "guest"

/** A setting's key name for one profile: `profileKeyName(id, "hide_watched")`. Use with the typed key builders. */
internal fun profileKeyName(profileId: String, name: String): String = "profile.$profileId.$name"

/** The profile watching now: its id when signed in, the main profile's if none is chosen yet, else [GuestProfileId]. */
internal fun profileIdOf(email: String?, profiles: ProfileList): String =
    if (email == null) GuestProfileId
    else profiles.current ?: profiles.profiles.firstOrNull { it.main }?.id ?: GuestProfileId

/** The profile watching now on this device (see [profileIdOf]). */
internal fun currentProfileId(core: CoreFacade): String = profileIdOf(core.accountEmail.value, AccountRuntime.sync(core).profiles.value)

/** [currentProfileId] as it changes: sign-in, sign-out, a profile switch. */
internal fun profileIdFlow(core: CoreFacade): Flow<String> =
    combine(core.accountEmail, AccountRuntime.sync(core).profiles) { email, profiles -> profileIdOf(email, profiles) }.distinctUntilChanged()
