package android.content

import app.kleer.desktop.replaceFile
import java.io.File
import java.util.Properties

/** App-private key/value strings in one properties file per name, written atomically. */
class SharedPreferences internal constructor(private val file: File) {
    private val values = Properties().apply { if (file.isFile) file.inputStream().use(::load) }
    @Synchronized fun getString(key: String, fallback: String?): String? = values.getProperty(key) ?: fallback
    fun edit() = Editor()
    inner class Editor internal constructor() {
        private val changes = HashMap<String, String?>()
        fun putString(key: String, value: String?) = apply { changes[key] = value }
        fun remove(key: String) = apply { changes[key] = null }
        fun apply() = commit().let { }
        fun commit(): Boolean = synchronized(this@SharedPreferences) {
            changes.forEach { (key, value) -> if (value == null) values.remove(key) else values.setProperty(key, value) }
            runCatching {
                file.parentFile.mkdirs()
                val pending = File(file.parentFile, file.name + ".pending")
                pending.outputStream().use { values.store(it, null) }
                pending.replaceFile(file)
            }.isSuccess
        }
    }
}
