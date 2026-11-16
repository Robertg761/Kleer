package android.net

/** A parsed link; only what Kleer reads. */
class Uri private constructor(private val value: String) {
    val scheme: String? get() = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(value)?.groupValues?.get(1)?.lowercase()
    override fun toString() = value
    override fun equals(other: Any?) = other is Uri && other.value == value
    override fun hashCode() = value.hashCode()
    companion object {
        @JvmStatic fun parse(value: String) = Uri(value)
        @JvmStatic fun fromFile(file: java.io.File) = Uri(file.toURI().toString())
    }
}
