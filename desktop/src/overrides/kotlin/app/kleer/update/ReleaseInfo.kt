package app.kleer.update

/** Desktop: the release record only, without the Android updater's GitHub API parsing. */
data class ReleaseInfo(val version: String, val url: String, val size: Long, val sha256: String, val notes: String) {
    companion object { const val REPO = "Robertg761/Kleer" }
}
