package app.kleer.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReleaseInfoTest {
    private val installed = ReleaseInfo.versionCode("0.1.1")!!
    private fun release(version: String = "0.1.2", body: String = "Kleer $version is out.\n\n<!-- downloads -->\n\n---\n\n**TV / Android:** ...") =
        JSONObject().put("tag_name", "v$version").put("draft", false).put("prerelease", false).put("body", body)
            .put("assets", JSONArray()
                .put(JSONObject().put("name", "kleer-desktop-$version-linux-x86_64.deb").put("size", 5).put("digest", "sha256:" + "b".repeat(64))
                    .put("browser_download_url", "https://github.com/Robertg761/Kleer/releases/download/v$version/kleer-desktop-$version-linux-x86_64.deb"))
                .put(JSONObject().put("name", "kleer-android-$version.apk").put("size", 114_918_681).put("digest", "sha256:" + "a".repeat(64))
                    .put("browser_download_url", "https://github.com/Robertg761/Kleer/releases/download/v$version/kleer-android-$version.apk")))

    @Test fun picksTheNewerStableReleasesApkAndKeepsOnlyItsOwnNotes() {
        assertNull(ReleaseInfo.parse(release("0.1.1").toString(), installed))
        assertNull(ReleaseInfo.parse(release("0.1.0").toString(), installed))
        assertNull(ReleaseInfo.parse(release().put("prerelease", true).toString(), installed))
        assertNull(ReleaseInfo.parse(release().put("draft", true).toString(), installed))
        val info = ReleaseInfo.parse(release().toString(), installed)!!
        assertEquals("0.1.2", info.version)
        assertEquals("https://github.com/Robertg761/Kleer/releases/download/v0.1.2/kleer-android-0.1.2.apk", info.url)
        assertEquals("Kleer 0.1.2 is out.", info.notes)
        assertEquals(info, ReleaseInfo.stored(info.json()))
    }

    @Test fun comparesByTheVersionCodeReleaseBuildsGet() {
        assertEquals(1_002L, ReleaseInfo.versionCode("v0.1.2"))
        assertEquals(1_010_000L, ReleaseInfo.versionCode("1.10.0"))
        assertTrue(ReleaseInfo.newer("0.10.0", ReleaseInfo.versionCode("0.9.9")!!))
        // A local build without a version (versionCode 1) takes any release.
        assertTrue(ReleaseInfo.newer("0.1.2", 1))
        assertFalse(ReleaseInfo.newer("0.2.0-beta", 1))
        assertNull(ReleaseInfo.versionParts("1.3.99999999999999999999"))
    }

    @Test fun rejectsMissingChecksumsOtherHostsAndBadSizes() {
        fun invalid(edit: (JSONObject) -> Unit) {
            val r = release(); edit(r.getJSONArray("assets").getJSONObject(1))
            assertThrows(Exception::class.java) { ReleaseInfo.parse(r.toString(), installed) }
        }
        invalid { it.remove("digest") }
        invalid { it.put("digest", "sha256:not-a-hash") }
        invalid { it.put("digest", "md5:" + "a".repeat(64)) }
        invalid { it.put("browser_download_url", "https://example.com/kleer-android-0.1.2.apk") }
        invalid { it.put("size", 400_000_001) }
        invalid { it.put("size", 0) }
        invalid { it.put("name", "kleer-android-debug.apk") }
    }
}
