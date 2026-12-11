package app.kleer.features.kids

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import app.kleer.features.SecretStore
import app.kleer.settings.AppSettings
import app.kleer.settings.profileKeyName

/**
 * A profile's PIN and kids settings as this device knows them.
 *
 * Stored per profile on the device: the PIN as a salted hash in [SecretStore] ("pin-<profile>"), and in [AppSettings]
 * whether a PIN is set (so the gate can be decided without decrypting anything), the kids flag, the kids limit and when
 * these were last changed. When the account service returns the same values for a profile ([ServiceProfileGuard]), the
 * newer of the two wins (see [merge]); until the service carries them (not deployed yet) they stay on this device only.
 */
internal class ProfileGuard(private val settings: AppSettings, private val secrets: SecretStore,
    private val clock: () -> Long = System::currentTimeMillis) {
    val attempts = PinAttempts(object : PinAttemptStore {
        override fun read(profile: String) = PinAttemptStore.Counts(settings.get(wrongKey(profile), 0),
            settings.get(locksKey(profile), 0), settings.get(lockedUntilKey(profile), 0L))
        override fun write(profile: String, counts: PinAttemptStore.Counts) {
            settings.set(wrongKey(profile), counts.wrong.takeIf { it > 0 })
            settings.set(locksKey(profile), counts.locks.takeIf { it > 0 })
            settings.set(lockedUntilKey(profile), counts.lockedUntil.takeIf { it > 0 })
        }
    }, clock)

    fun hasPin(profile: String): Boolean = settings.get(pinSetKey(profile), false)
    fun isKids(profile: String): Boolean = settings.get(kidsKey(profile), false)
    /** The kids limit's rung ([KidsLimit.ordinal]); [KidsLimit.Kids] when not chosen. */
    fun limit(profile: String): KidsLimit = KidsLimit.entries.getOrNull(settings.get(limitKey(profile), KidsLimit.Kids.ordinal)) ?: KidsLimit.Kids
    fun updatedAt(profile: String): Long = settings.get(updatedKey(profile), 0L)

    /** Checks [pin] for [profile], counting wrong tries. A profile without a PIN accepts anything. */
    suspend fun check(profile: String, pin: String): PinResult {
        if (!hasPin(profile)) return PinResult.Right
        val stored = secrets.get(secretName(profile))
        return attempts.attempt(profile) { ProfilePin.verify(pin, stored) }
    }

    /** Sets ([pin] non-null) or removes the PIN. The caller has already asked for the current PIN (or the main one). */
    suspend fun setPin(profile: String, pin: String?) {
        secrets.set(secretName(profile), pin?.let { ProfilePin.hash(it) })
        settings.set(pinSetKey(profile), if (pin == null) null else true)
        touch(profile)
    }

    fun setKids(profile: String, on: Boolean, limit: KidsLimit = limit(profile)) {
        settings.set(kidsKey(profile), if (on) true else null)
        settings.set(limitKey(profile), limit.ordinal)
        touch(profile)
    }

    /** The service's copy of a profile's settings, taken when it is newer than this device's. */
    suspend fun merge(profile: String, remote: ServiceProfileGuard) {
        if (remote.updatedAt <= updatedAt(profile)) return
        secrets.set(secretName(profile), remote.pinHash)
        settings.set(pinSetKey(profile), if (remote.pinHash != null) true else null)
        settings.set(kidsKey(profile), if (remote.kids) true else null)
        remote.limit?.let { settings.set(limitKey(profile), it.ordinal) }
        settings.set(updatedKey(profile), remote.updatedAt)
    }

    private fun touch(profile: String) = settings.set(updatedKey(profile), clock())

    companion object {
        fun pinSetKey(profile: String) = booleanPreferencesKey(profileKeyName(profile, "pin_set"))
        fun kidsKey(profile: String) = booleanPreferencesKey(profileKeyName(profile, "kids"))
        fun limitKey(profile: String) = intPreferencesKey(profileKeyName(profile, "kids_limit"))
        fun updatedKey(profile: String) = longPreferencesKey(profileKeyName(profile, "guard_updated"))
        fun wrongKey(profile: String) = intPreferencesKey(profileKeyName(profile, "pin_wrong"))
        fun locksKey(profile: String) = intPreferencesKey(profileKeyName(profile, "pin_locks"))
        fun lockedUntilKey(profile: String) = longPreferencesKey(profileKeyName(profile, "pin_locked_until"))
        /** Secret names allow letters, digits, _ and - (60 at most); profile ids are UUIDs or "guest". */
        fun secretName(profile: String) = "pin-" + profile.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(50)
    }
}

/** What the account service says about a profile's PIN and kids settings (once it carries them). */
internal data class ServiceProfileGuard(val pinHash: String?, val kids: Boolean, val limit: KidsLimit?, val updatedAt: Long)

/** The profiles screen's PIN gate, answered from this device's [ProfileGuard]. */
internal class GuardLock(private val guard: ProfileGuard, private val clock: () -> Long = System::currentTimeMillis) : app.kleer.account.ProfileLock {
    override fun pinFor(target: String, current: String?, main: String?): String? = when {
        // Out of a kids profile only with the main profile's PIN (when one is set), unless going to another kids
        // profile. Asked even when the target has a PIN of its own, so knowing a brother's PIN does not let a child out.
        current != null && current != target && guard.isKids(current) && !guard.isKids(target) && main != null && guard.hasPin(main) -> main
        guard.hasPin(target) -> target
        else -> null
    }
    override fun mayManage(current: String?): Boolean = current == null || !guard.isKids(current)
    override suspend fun check(profile: String, pin: String): String? =
        guard.check(profile, pin).let { if (it == PinResult.Right) null else pinMessage(it, clock()) }
}

/** One guard per process, over the app's settings and secrets. */
internal object ProfileGuardRuntime {
    private var guard: ProfileGuard? = null
    @Synchronized fun get(context: android.content.Context): ProfileGuard = guard ?: ProfileGuard(
        app.kleer.settings.AppSettingsRuntime.get(context), app.kleer.features.SecretStoreRuntime.get(context)).also { guard = it }
    @androidx.annotation.VisibleForTesting @Synchronized fun install(replacement: ProfileGuard?) { guard = replacement }
    /** The lock for the profiles screen. */
    fun lock(context: android.content.Context): app.kleer.account.ProfileLock = GuardLock(get(context))

    private var askedAtStart = false
    /** Whether the app, starting on [profile] without "Who's watching?", must ask its PIN first. True once per process at most. */
    suspend fun lockedAtStart(context: android.content.Context, profile: String?): Boolean {
        if (profile == null) return false
        synchronized(this) { if (askedAtStart) return false; askedAtStart = true }
        app.kleer.settings.AppSettingsRuntime.get(context).awaitLoaded()
        return get(context).hasPin(profile)
    }
    /** Tests: the next shell start asks again. */
    @androidx.annotation.VisibleForTesting @Synchronized fun resetStartForTests() { askedAtStart = false }
}

