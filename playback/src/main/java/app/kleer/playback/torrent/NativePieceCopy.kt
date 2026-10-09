package app.kleer.playback.torrent

/**
 * Copies a live, verified libtorrent read-piece alert into JVM-owned storage.
 *
 * Call only synchronously inside that alert's callback, after checking the alert
 * error and piece size. Neither the alert nor its pointer may escape the callback.
 * A pointer cannot be validated as live by JNI; the caller owns that guarantee.
 * The native boundary rejects null pointers and lengths outside 0..32 MiB.
 */
internal object NativePieceCopy {
    init { System.loadLibrary("kleer_piececopy") }
    external fun copy(pointer: Long, length: Int): ByteArray
}
