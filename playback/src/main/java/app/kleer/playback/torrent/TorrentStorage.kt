package app.kleer.playback.torrent

import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.util.UUID

/** Sparse payloads live only in a random app-private directory held by a process file lock. */
class TorrentStorage(cacheRoot: File, private val freeBytes: (File) -> Long = { it.usableSpace }) {
    val directory: File
    private val channel: FileChannel
    private val ownership: FileLock
    private var released = false

    init {
        try {
            val root = File(cacheRoot, ROOT_NAME)
            Files.createDirectories(root.toPath())
            check(!Files.isSymbolicLink(root.toPath()))
            directory = Files.createDirectory(File(root, "session-${UUID.randomUUID()}").toPath()).toFile()
            channel = FileChannel.open(File(directory, LOCK_NAME).toPath(), CREATE_NEW, WRITE)
            ownership = channel.lock()
        } catch (_: Exception) { throw TorrentSessionException(TorrentSessionFailure.STORAGE) }
    }

    /** Throws below the floor; otherwise returns the bytes above it, which read-ahead sizes itself from. */
    fun checkSpace(): Long {
        val available = try { freeBytes(directory) } catch (_: Exception) { 0L }
        if (available < MIN_FREE_BYTES + PENDING_WRITE_BYTES) throw TorrentSessionException(TorrentSessionFailure.STORAGE)
        return available - MIN_FREE_BYTES - PENDING_WRITE_BYTES
    }

    /** Call only after the blocking native session destructor has returned successfully. */
    @Synchronized fun releaseAfterNativeStopped() {
        if (released) return
        try {
            deleteTree(directory)
            released = true
        } catch (_: Exception) { throw TorrentSessionException(TorrentSessionFailure.STORAGE) }
        finally { if (released) { ownership.release(); channel.close() } }
    }

    companion object {
        const val MIN_FREE_BYTES = 128L * 1024 * 1024
        // <=64 MiB unique-piece grants since a native drain fence, plus 64 MiB metadata/filesystem slack.
        const val PENDING_WRITE_BYTES = 128L * 1024 * 1024
        private const val ROOT_NAME = "torrent-playback"
        private const val LOCK_NAME = ".ownership"

        /** A failed release keeps its lock. Only a later process, after kernel lock release, reclaims it. */
        fun cleanAbandoned(cacheRoot: File) {
            val root = File(cacheRoot, ROOT_NAME)
            if (!root.exists() || Files.isSymbolicLink(root.toPath())) return
            for (entry in root.listFiles().orEmpty()) {
                if (!entry.name.startsWith("session-") || Files.isSymbolicLink(entry.toPath()) || !entry.isDirectory) continue
                try {
                    FileChannel.open(File(entry, LOCK_NAME).toPath(), CREATE, WRITE, NOFOLLOW_LINKS).use { lockFile ->
                        val lock = try { lockFile.tryLock() } catch (_: OverlappingFileLockException) { null }
                        if (lock != null) lock.use { deleteTree(entry) }
                    }
                } catch (_: Exception) { /* Retain anything not provably unowned. */ }
            }
        }

        private fun deleteTree(file: File) {
            // NOFOLLOW at every level prevents torrent metadata/symlinks from escaping private storage.
            if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) file.listFiles()?.forEach(::deleteTree)
            Files.deleteIfExists(file.toPath())
        }
    }
}
