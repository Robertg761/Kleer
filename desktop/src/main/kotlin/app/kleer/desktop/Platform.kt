package app.kleer.desktop

/** The desktop operating systems Kleer builds for. */
object Platform {
    val windows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val linux: Boolean = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
}
