package android.content

import android.net.Uri
import java.io.File
import java.io.InputStream

/**
 * The desktop "application context": only what Kleer asks a Context for. Private directories follow the XDG base
 * directory spec under kleer/ ($XDG_DATA_HOME for files, $XDG_CACHE_HOME for the cache).
 */
open class Context internal constructor() {
    open val applicationContext: Context get() = this
    open val filesDir: File get() = DesktopDirs.data.resolve("files").also { it.mkdirs() }
    open val noBackupFilesDir: File get() = DesktopDirs.data.resolve("private").also { it.mkdirs() }
    open val cacheDir: File get() = DesktopDirs.cache.also { it.mkdirs() }
    val packageName: String get() = "app.kleer"
    val contentResolver: ContentResolver get() = ContentResolver
    val packageManager: android.content.pm.PackageManager get() = android.content.pm.PackageManager
    val applicationInfo: android.content.pm.ApplicationInfo get() = android.content.pm.ApplicationInfo(0)
    /** No Android system services on the desktop. */
    @Suppress("UNUSED_PARAMETER") fun getSystemService(name: String): Any? = null
    fun getSharedPreferences(name: String, @Suppress("UNUSED_PARAMETER") mode: Int): SharedPreferences = synchronized(preferences) {
        preferences.getOrPut(name) { SharedPreferences(noBackupFilesDir.resolve("shared_prefs/$name.properties")) }
    }

    /** ACTION_VIEW opens the link in the desktop's default handler (xdg-open, or the shell on Windows). */
    open fun startActivity(intent: Intent) {
        val target = intent.data?.toString()
        if (intent.action != Intent.ACTION_VIEW || target == null) throw ActivityNotFoundException()
        try {
            if (app.kleer.desktop.Platform.linux) ProcessBuilder("xdg-open", target).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            else java.awt.Desktop.getDesktop().browse(java.net.URI(target))
        } catch (_: Exception) { throw ActivityNotFoundException() }
    }

    companion object {
        /** The one process-wide context. */
        val application: Context = Context()
        const val MODE_PRIVATE = 0
        const val ACCESSIBILITY_SERVICE = "accessibility"
        private val preferences = HashMap<String, SharedPreferences>()
    }
}

open class ContextWrapper(val baseContext: Context) : Context()

class ActivityNotFoundException : RuntimeException()

/** Only file:// documents exist on the desktop. */
object ContentResolver {
    fun openInputStream(uri: Uri): InputStream? = if (uri.scheme == "file") File(java.net.URI(uri.toString())).inputStream() else null
    @Suppress("UNUSED_PARAMETER") fun registerContentObserver(uri: Uri, descendants: Boolean, observer: android.database.ContentObserver) {}
    @Suppress("UNUSED_PARAMETER") fun unregisterContentObserver(observer: android.database.ContentObserver) {}
}

class Intent(val action: String?, val data: Uri? = null) {
    companion object { const val ACTION_VIEW = "android.intent.action.VIEW" }
}

/** Linux: the XDG base directories. Windows: %APPDATA%/Kleer and %LOCALAPPDATA%/Kleer/Cache. */
object DesktopDirs {
    private val home = File(System.getProperty("user.home"))
    private fun xdg(name: String, fallback: String): File =
        System.getenv(name)?.takeIf { it.startsWith("/") }?.let(::File) ?: File(home, fallback)
    private fun windows(name: String, fallback: String): File = System.getenv(name)?.let(::File) ?: File(home, fallback)
    val data: File by lazy {
        if (app.kleer.desktop.Platform.windows) windows("APPDATA", "AppData/Roaming").resolve("Kleer")
        else if (app.kleer.desktop.Platform.mac) File(home, "Library/Application Support/Kleer")
        else xdg("XDG_DATA_HOME", ".local/share").resolve("kleer")
    }
    val cache: File by lazy {
        if (app.kleer.desktop.Platform.windows) windows("LOCALAPPDATA", "AppData/Local").resolve("Kleer/Cache")
        else if (app.kleer.desktop.Platform.mac) File(home, "Library/Caches/Kleer")
        else xdg("XDG_CACHE_HOME", ".cache").resolve("kleer")
    }
}
