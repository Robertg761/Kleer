package app.kleer.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.stremio.core.Storage
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class CoreStorageException : IllegalStateException("Private core storage is unavailable")

/** Atomic AES-GCM envelopes; file names are upstream fixed keys, never URLs. */
class CoreStorage internal constructor(private val directory: File, private val keyProvider: () -> SecretKey) : Storage {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, "kleer-core"), ::androidKey)
    private fun file(key: String): File {
        require(key.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        check(directory.isDirectory || directory.mkdirs())
        return File(directory, key)
    }
    @Synchronized fun read(key: String): ByteArray? = try {
        val source = file(key)
        if (!source.exists()) null else {
            val bytes = source.readBytes()
            check(bytes.size >= 29 && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
            cipher.doFinal(bytes, 13, bytes.size - 13)
        }
    } catch (_: Exception) { throw CoreStorageException() }
    @Synchronized fun write(key: String, value: ByteArray?) {
        try {
            val target = file(key)
            if (value == null) { check(!target.exists() || target.delete()); return }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
            cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
            val envelope = byteArrayOf(1) + cipher.iv + cipher.doFinal(value)
            val pending = File(directory, "$key.pending")
            FileOutputStream(pending).use { it.write(envelope); it.fd.sync() }
            check(pending.renameTo(target))
        } catch (_: Exception) { throw CoreStorageException() }
    }
    override fun get(key: String): Storage.Result<String?> = try {
        Storage.Result.Ok(read(key)?.toString(Charsets.UTF_8))
    } catch (_: Exception) { Storage.Result.Err("Private storage read failed") }
    override fun set(key: String, value: String?): Storage.Result<Unit> = try {
        write(key, value?.toByteArray(Charsets.UTF_8)); Storage.Result.Ok(Unit)
    } catch (_: Exception) { Storage.Result.Err("Private storage write failed") }
    companion object {
        private const val ALIAS = "app.kleer.core.storage.v1"
        @Synchronized private fun androidKey(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
    }
}
