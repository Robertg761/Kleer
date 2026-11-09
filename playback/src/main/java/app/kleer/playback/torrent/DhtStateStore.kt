package app.kleer.playback.torrent

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*

/**
 * The DHT routing table between torrent sessions (node id and node endpoints only; no info-hashes).
 * Bounded to [maxBytes], replaced by an atomic rename, never read or written through a symlink, and
 * never fatal: any problem loads as null (a cold bootstrap, as without the file) or skips the save.
 * Without fsync a power loss may leave a torn file; bdecode rejects it and the next save replaces it.
 */
internal class DhtStateStore(private val file: File, val maxBytes: Int = 64 * 1024) {
    fun load(): ByteArray? = synchronized(lock) { try { read() } catch (_: Exception) { null } }

    fun save(bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > maxBytes) return
        synchronized(lock) { write(bytes) }
    }

    private fun read(): ByteArray? {
        val parent = file.parentFile?.toPath() ?: return null
        if (Files.isSymbolicLink(parent) || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        Files.newByteChannel(file.toPath(), setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            val size = channel.size()
            if (size !in 1..maxBytes.toLong()) return null
            val buffer = ByteBuffer.allocate(size.toInt())
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return null
            return buffer.array()
        }
    }

    private fun write(bytes: ByteArray) {
        val parent = file.parentFile?.toPath() ?: return
        val tmp = parent.resolve(file.name + ".tmp")
        try {
            Files.createDirectories(parent)
            if (Files.isSymbolicLink(parent)) return
            Files.newByteChannel(tmp, setOf(CREATE, TRUNCATE_EXISTING, WRITE, NOFOLLOW_LINKS)).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
            }
            // rename(2) replaces a symlink at [file] itself instead of writing through it.
            Files.move(tmp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: Exception) { try { Files.deleteIfExists(tmp) } catch (_: Exception) { } }
    }

    private companion object {
        // One writer at a time across instances: the temporary file name is fixed.
        val lock = Any()
    }
}
