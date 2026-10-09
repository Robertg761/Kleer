package app.kleer.addons

import org.junit.Assert.*
import org.junit.Test

class InstallLinkParserTest {
    private val parser = InstallLinkParser()

    @Test fun normalizesStremioWhileKeepingProtectedConfiguration() {
        assertEquals("https://example.test/s/token/Y29uZmln/manifest.json",
            parser.parse("stremio://example.test/s/token/Y29uZmln/manifest.json").transportUrl)
    }
    @Test fun keepsHttpsDeploymentPrefixEncodedBytesAndQuery() {
        val url = "https://example.test/deployment/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D/manifest.json?key=a%2Fb%3D"
        assertEquals(url, parser.parse(url).transportUrl)
    }
    @Test fun acceptsLocalHttpFixture() {
        assertEquals("http://127.0.0.1:8765/comet/manifest.json", parser.parse("http://127.0.0.1:8765/comet/manifest.json").transportUrl)
    }
    @Test fun keepsReservedEncodedCharactersAndEncodesUnicodeOnce() {
        val encoded = "https://example.test/comet/config%2Fwith%2Breserved%3D%E9%9B%AA/manifest.json"
        assertEquals(encoded, parser.parse(encoded).transportUrl)
        assertEquals("https://example.test/comet/%E9%9B%AA/manifest.json", parser.parse("https://example.test/comet/雪/manifest.json").transportUrl)
    }
    @Test fun rejectsNavigationAndMalformedLinksWithoutEchoingPrivateInput() {
        listOf("stremio:///detail/movie/tt1254207", "stremio://example.test/detail/movie/tt1254207",
            "https://example.test/manifest.json#secret", "javascript:secret", "https://user:secret@example.test/manifest.json",
            "https://example.test/secret/manifest.json/", "https:///secret/manifest.json", "https://example.test/%zz/manifest.json",
            "", "https://example.test/secret space/manifest.json").forEach { input ->
            val error = assertThrows(IllegalArgumentException::class.java) { parser.parse(input) }
            assertEquals("Enter an HTTP(S) or stremio addon manifest link.", error.message)
        }
    }
    @Test fun sameManifestIdConfigurationsHaveDistinctPrivateIdentities() {
        val one = parser.parse("https://example.test/comet/config-one/manifest.json")
        val two = parser.parse("https://example.test/comet/config-two/manifest.json")
        assertNotEquals(one.identity, two.identity)
        assertEquals(one.identity, parser.parse("stremio://example.test/comet/config-one/manifest.json").identity)
        assertFalse(one.toString().contains("example.test"))
        assertFalse(one.toString().contains("config-one"))
        assertFalse(one.identity.contains("example.test"))
    }
}
