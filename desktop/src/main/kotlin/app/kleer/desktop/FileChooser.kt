package app.kleer.desktop

import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/** A native "open file" dialog: zenity on Linux when installed (GTK, portal-aware), else AWT's (the system dialog on Windows). Blocks; call off the UI thread. */
object FileChooser {
    fun open(title: String, extensions: List<String>): File? {
        if (Platform.linux) zenity(title, extensions)?.let { return it.getOrNull() }
        val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
        if (extensions.isNotEmpty()) dialog.setFilenameFilter { _, name -> extensions.any { name.endsWith(".$it", ignoreCase = true) } }
        dialog.isVisible = true
        return dialog.files.firstOrNull()
    }

    /** Null when zenity is missing; otherwise the choice (a failure or cancel is an empty result). */
    private fun zenity(title: String, extensions: List<String>): Result<File>? {
        val command = mutableListOf("zenity", "--file-selection", "--title=$title")
        if (extensions.isNotEmpty()) command += "--file-filter=${extensions.joinToString(" ") { "*.$it" }}"
        val process = try { ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start() } catch (_: Exception) { return null }
        val chosen = process.inputStream.bufferedReader().readText().trim()
        return if (process.waitFor() == 0 && chosen.isNotEmpty()) Result.success(File(chosen)) else Result.failure(NoSuchElementException())
    }
}
