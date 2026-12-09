package app.kleer.core

import com.stremio.core.Core
import com.stremio.core.Storage
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

/** Owns the pinned Rust core's process-wide runtime. Start/close away from the UI thread. */
class NativeCoreHost private constructor() : Closeable {
    private var closed = false

    /** Returns upstream model JSON. It may contain private state; never log it. */
    fun snapshot(): String = synchronized(lock) {
        check(!closed) { "Core host is closed" }
        Core.snapshotNative()
    }

    /** See [Core.revisionNative]. */
    fun revision(): Long = synchronized(lock) {
        check(!closed) { "Core host is closed" }
        Core.revisionNative()
    }

    fun dispatch(field: String, action: String) = synchronized(lock) {
        check(!closed) { "Core host is closed" }
        Core.dispatchJsonNative(field, action)
    }

    override fun close() = synchronized(lock) {
        if (!closed) {
            try { Core.closeNative() } finally { closed = true; active = null }
        }
    }

    companion object {
        private val lock = Any()
        private var active: NativeCoreHost? = null

        /** Legacy host-test entry point. Android callers use CoreFacade.open and Keystore storage. */
        internal fun start(storageDir: File): NativeCoreHost = start(FileStorage(storageDir))

        fun start(storage: Storage): NativeCoreHost = synchronized(lock) {
            check(active == null) { "A core host is already running" }
            val host = NativeCoreHost()
            try {
                // Upstream returns a protobuf EnvError on failure. Avoid exposing stored secrets.
                check(Core.initializeNative(storage) == null) { "Native core initialization failed" }
                active = host
                host
            } catch (error: Throwable) {
                // Loading failures have no native session to close.
                if (error !is LinkageError) Core.closeNative()
                throw error
            }
        }
    }
}

/** Atomic app-private storage callback required by upstream JNI. Backup is disabled in the app. */
private class FileStorage(private val directory: File) : Storage {
    private fun file(key: String): File {
        require(directory.isDirectory || directory.mkdirs())
        require(key.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid core storage key" }
        return File(directory, key)
    }

    @Synchronized override fun get(key: String): Storage.Result<String?> = try {
        val source = file(key)
        Storage.Result.Ok(if (source.exists()) source.readText() else null)
    } catch (_: Exception) { Storage.Result.Err("Core storage read failed") }

    @Synchronized override fun set(key: String, value: String?): Storage.Result<Unit> = try {
        val target = file(key)
        if (value == null) {
            check(!target.exists() || target.delete())
        } else {
            val pending = File(directory, "$key.pending")
            FileOutputStream(pending).use { stream ->
                stream.write(value.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            check(pending.renameTo(target))
        }
        Storage.Result.Ok(Unit)
    } catch (_: Exception) { Storage.Result.Err("Core storage write failed") }
}
