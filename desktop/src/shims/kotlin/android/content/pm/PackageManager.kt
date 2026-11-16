package android.content.pm

class PackageInfo internal constructor(val versionName: String?)
class ApplicationInfo internal constructor(val flags: Int) { companion object { const val FLAG_DEBUGGABLE = 2 } }
object ActivityInfo { const val SCREEN_ORIENTATION_UNSPECIFIED = -1 }

/** Kleer's own version only (Gradle passes it as kleer.version). */
object PackageManager {
    @Suppress("UNUSED_PARAMETER")
    fun getPackageInfo(packageName: String, flags: Int) = PackageInfo(System.getProperty("kleer.version") ?: "0.1.0")
}
