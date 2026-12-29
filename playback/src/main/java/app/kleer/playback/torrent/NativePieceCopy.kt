package app.kleer.playback.torrent

/**
 * Copies a live, verified libtorrent read-piece alert into JVM-owned storage.
 *
 * Call only synchronously inside that alert's callback, after checking the alert
 * error and piece size. Neither the alert nor its pointer may escape the callback.
 * A pointer cannot be validated as live by JNI; the caller owns that guarantee.
 * An optional destination must belong exclusively to this read. The native boundary
 * rejects null pointers, lengths outside 0..32 MiB and mismatched array sizes.
 */
internal object NativePieceCopy {
    init { loadPieceCopyLibrary() }
    fun copy(pointer: Long, length: Int, destination: ByteArray? = null): ByteArray =
        copyInto(pointer, length, destination)

    private external fun copyInto(pointer: Long, length: Int, destination: ByteArray?): ByteArray
}
