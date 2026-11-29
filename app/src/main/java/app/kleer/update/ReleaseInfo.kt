package app.kleer.update

import org.json.JSONObject

/**
 * The Android APK of a published Kleer release on GitHub, read from the releases API. Only a stable release whose
 * tag is vX.Y.Z, newer than the installed build, with a `kleer-android-X.Y.Z.apk` asset that GitHub gives a SHA-256 for,
 * counts. [notes] is the release's own text, without the download instructions the release page adds below it.
 */
data class ReleaseInfo(val version: String, val url: String, val size: Long, val sha256: String, val notes: String) {
    fun json(): String = JSONObject().put("version", version).put("url", url).put("size", size).put("sha256", sha256)
        .put("notes", notes).toString()

    companion object {
        const val REPO = "Robertg761/Kleer"
        const val API = "https://api.github.com/repos/$REPO/releases/latest"
        /** The release workflow puts the download instructions for every platform after this line. */
        const val NOTES_END = "<!-- downloads -->"
        private const val MAX_APK = 400_000_000L

        fun apkName(version: String) = "kleer-android-$version.apk"

        fun versionParts(value: String): List<Int>? {
            if (!Regex("v?[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}").matches(value)) return null
            return value.removePrefix("v").split('.').map { it.toInt() }
        }

        /** The Android versionCode a release build of [version] gets: major·1000000 + minor·1000 + patch. */
        fun versionCode(version: String): Long? =
            versionParts(version)?.let { (major, minor, patch) -> major * 1_000_000L + minor * 1_000L + patch }

        /** Whether [candidate] (a tag or version) is newer than the installed build's versionCode. */
        fun newer(candidate: String, installedCode: Long): Boolean = (versionCode(candidate) ?: 0L) > installedCode

        fun stored(text: String): ReleaseInfo {
            val o = JSONObject(text)
            return ReleaseInfo(o.getString("version"), o.getString("url"), o.getLong("size"), o.getString("sha256"),
                o.optString("notes")).also { validate(it) }
        }

        fun validate(info: ReleaseInfo) {
            require(versionParts(info.version) != null) { "Invalid release version" }
            require(info.url == "https://github.com/$REPO/releases/download/v${info.version}/${apkName(info.version)}") { "Invalid release URL" }
            require(info.size in 1..MAX_APK) { "Invalid APK size" }
            require(Regex("[a-f0-9]{64}").matches(info.sha256)) { "Release has no valid checksum" }
        }

        /** The newer release in the API's [text], or null when the latest release is not newer than [installedCode]. */
        fun parse(text: String, installedCode: Long): ReleaseInfo? {
            val o = JSONObject(text)
            if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
            val tag = o.getString("tag_name")
            if (!newer(tag, installedCode)) return null
            val version = tag.removePrefix("v")
            require(tag == "v$version") { "Invalid release tag" }
            val assets = o.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .singleOrNull { it.optString("name") == apkName(version) } ?: error("This release has no Android app.")
            val digest = apk.getString("digest")
            require(digest.startsWith("sha256:")) { "Release checksum unavailable" }
            val notes = o.optString("body").substringBefore(NOTES_END).trim().take(12_000)
            return ReleaseInfo(version, apk.getString("browser_download_url"), apk.getLong("size"),
                digest.removePrefix("sha256:"), notes).also { validate(it) }
        }
    }
}
