package app.kleer.features

import android.content.Context
import app.kleer.core.CoreStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Tokens and keys that must not sit in plain text (an access token, a service key). Stored encrypted with AES-GCM
 * under a key kept in the Android Keystore, through the core's own private storage ([CoreStorage], in
 * `noBackupFilesDir`, never backed up), each under its own name prefixed `feature_secret_` so it can never meet one
 * of the core's own entries. Reads and writes go to the disk: call from a coroutine (they move to the IO dispatcher).
 * A value that cannot be read (the Keystore key was lost, the file is damaged) reads as null: sign in again.
 * Never log a secret.
 */
internal interface SecretStore {
    /** The secret called [name] (letters, digits, `_` and `-`, at most 60), or null. */
    suspend fun get(name: String): String?
    /** Stores [value] as [name]; null removes it. Throws [IllegalStateException] when it could not be stored. */
    suspend fun set(name: String, value: String?)

    companion object {
        /** Kept in memory only: tests and renders. */
        fun inMemory(): SecretStore = MemorySecretStore()
        internal fun checkName(name: String) = require(name.matches(NamePattern)) { "Secret names are letters, digits, _ and -" }
        private val NamePattern = Regex("[A-Za-z0-9_-]{1,60}")
    }
}

private class MemorySecretStore : SecretStore {
    private val values = java.util.concurrent.ConcurrentHashMap<String, String>()
    override suspend fun get(name: String): String? { SecretStore.checkName(name); return values[name] }
    override suspend fun set(name: String, value: String?) { SecretStore.checkName(name); if (value == null) values.remove(name) else values[name] = value }
}

private class KeystoreSecretStore(private val storage: CoreStorage) : SecretStore {
    override suspend fun get(name: String): String? { SecretStore.checkName(name)
        return withContext(Dispatchers.IO) { runCatching { storage.read(Prefix + name) }.getOrNull()?.toString(Charsets.UTF_8) } }
    override suspend fun set(name: String, value: String?) { SecretStore.checkName(name)
        withContext(Dispatchers.IO) {
            try { storage.write(Prefix + name, value?.toByteArray(Charsets.UTF_8)) }
            catch (_: Exception) { throw IllegalStateException("The secret could not be stored") }
        }
    }
    companion object { const val Prefix = "feature_secret_" }
}

/** One secret store per process. */
internal object SecretStoreRuntime {
    private var instance: SecretStore? = null
    @Synchronized fun get(context: Context): SecretStore = instance ?: KeystoreSecretStore(CoreStorage(context.applicationContext)).also { instance = it }
    /** Tests and renders: [SecretStore.inMemory]; null forgets the instance. */
    @Synchronized @androidx.annotation.VisibleForTesting fun install(replacement: SecretStore?) { instance = replacement }
}
