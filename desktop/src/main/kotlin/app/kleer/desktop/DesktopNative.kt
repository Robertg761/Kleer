package app.kleer.desktop

import java.io.File

/**
 * Loads a JNI library shipped with the app: Compose puts appResources/linux-x64 in compose.application.resources.dir
 * for both `gradlew run` and the packaged app. Falls back to java.library.path.
 */
object DesktopNative {
    private val resources: File? get() = System.getProperty("compose.application.resources.dir")?.let(::File)

    /**
     * libtorrent4j loads its JNI library from this property before falling back to java.library.path. It is also
     * loaded here, before any window: its statically linked C++ runtime crashes in its locale setup (ctype<wchar_t>)
     * when GTK, which AWT brings in with the first window, is already in the process. Loaded first, it is fine.
     */
    fun prepareTorrent() {
        resources?.let { System.setProperty("jna.library.path", it.absolutePath) } // libmpv-2.dll on Windows
        val library = resources?.resolve(if (Platform.windows) "libtorrent4j.dll" else System.mapLibraryName("torrent4j"))?.takeIf { it.isFile } ?: return
        System.setProperty("libtorrent4j.jni.path", library.absolutePath)
        System.load(library.absolutePath)
    }

    fun load(name: String) {
        val file = System.getProperty("compose.application.resources.dir")?.let { File(it, System.mapLibraryName(name)) }
        if (file != null && file.isFile) System.load(file.absolutePath) else System.loadLibrary(name)
    }
}
