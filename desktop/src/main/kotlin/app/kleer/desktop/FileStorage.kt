package app.kleer.desktop

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Publish a completed write in the same directory, including on Windows. */
internal fun File.replaceFile(target: File) {
    try {
        Files.move(toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(toPath(), target.toPath(), REPLACE_EXISTING)
    }
}
