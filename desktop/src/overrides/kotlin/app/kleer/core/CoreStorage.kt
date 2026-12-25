// Desktop override of core-bridge/src/main/java/app/kleer/core/CoreStorage.kt: file key instead of Android Keystore.
package app.kleer.core

import android.content.Context
import com.stremio.core.Storage
import app.kleer.desktop.replaceFile
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CoreStorageException : IllegalStateException("Private core storage is unavailable")

/** Atomic AES-GCM envelopes; file names are upstream fixed keys, never URLs. */
class CoreStorage internal constructor(private val directory: File, private val keyProvider: () -> SecretKey) : Storage {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, "kleer-core"),
        { desktopKey(File(context.applicationContext.noBackupFilesDir, "kleer-core.key")) })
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
            pending.replaceFile(target)
        } catch (_: Exception) { throw CoreStorageException() }
    }
    override fun get(key: String): Storage.Result<String?> = try {
        Storage.Result.Ok(read(key)?.toString(Charsets.UTF_8))
    } catch (_: Exception) { Storage.Result.Err("Private storage read failed") }
    override fun set(key: String, value: String?): Storage.Result<Unit> = try {
        write(key, value?.toByteArray(Charsets.UTF_8)); Storage.Result.Ok(Unit)
    } catch (_: Exception) { Storage.Result.Err("Private storage write failed") }
    companion object {
        @Volatile private var key: SecretKey? = null
        /** No Keystore on the desktop: a random AES-256 key in an owner-only file beside the data. */
        @Synchronized private fun desktopKey(file: File): SecretKey {
            key?.let { return it }
            val owner = PosixFilePermissions.fromString("rw-------")
            val bytes = if (file.isFile) file.readBytes() else {
                file.parentFile.mkdirs()
                val fresh = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().encoded
                val pending = File(file.parentFile, file.name + ".pending")
                pending.delete()
                // POSIX: owner-only. Windows: the per-user profile directory's ACL already restricts it.
                try { Files.createFile(pending.toPath(), PosixFilePermissions.asFileAttribute(owner)) }
                catch (_: UnsupportedOperationException) { Files.createFile(pending.toPath()) }
                FileOutputStream(pending).use { it.write(fresh); it.fd.sync() }
                check(pending.renameTo(file))
                fresh
            }
            check(bytes.size == 32)
            return SecretKeySpec(bytes, "AES").also { key = it }
        }
    }
}
