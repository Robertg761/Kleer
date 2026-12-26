package app.kleer.addons

import app.kleer.core.AddonInfo
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CometSetupTest {
    private val token = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"

    @Test fun manifestUrlCarriesRealDebridConfigWithoutPathSlashes() {
        // Many tokens, so some would produce a '/' in the Base64 without the whitespace shift.
        (0 until 200).map { i -> token.dropLast(4) + "%04d".format(i) }.forEach { candidate ->
            val url = CometSetup.manifestUrl(candidate)
            assertTrue(url.startsWith("https://comet.elfhosted.com/"))
            assertTrue(url.endsWith("/manifest.json"))
            val encoded = url.removePrefix("https://comet.elfhosted.com/").removeSuffix("/manifest.json")
            assertFalse(encoded.contains('/'))
            val json = String(Base64.getDecoder().decode(encoded))
            assertTrue(json.contains("\"service\":\"realdebrid\""))
            assertTrue(json.contains("\"apiKey\":\"$candidate\""))
            assertTrue(json.contains("\"enableTorrent\":false"))
            InstallLinkParser().parse(url) // Kleer's own installer accepts it.
        }
    }

    @Test fun tokenShapeRejectsLinksAndJsonInjection() {
        assertEquals(token, CometSetup.normalizeToken("  $token\n"))
        listOf("", "short", "$token\"}", "https://real-debrid.com/apitoken", "abc def ghi jkl mno pqr stu").forEach {
            assertNull(it, CometSetup.normalizeToken(it))
        }
        assertThrows(IllegalArgumentException::class.java) { CometSetup.manifestUrl("bad\"token") }
    }

    private fun addon(key: String, id: String, name: String, enabled: Boolean = true) =
        AddonInfo(key, id, name, listOf("movie"), emptyList(), enabled)

    private class FakeCore(var addons: MutableList<AddonInfo>) {
        val installs = mutableListOf<String>(); val removed = mutableListOf<String>(); val enabled = mutableListOf<String>()
        var accept = true
    }

    private fun flow(core: FakeCore, account: RealDebridAccount) = CometSetupFlow(
        verifier = { account }, installed = { core.addons.toList() },
        install = { url -> core.installs += url
            if (core.accept) core.addons += AddonInfo(InstallLinkParser().parse(url).identity, "comet.elfhosted.com", "Comet | ElfHosted | RD", listOf("movie"), emptyList())
            core.accept },
        remove = { key -> core.removed += key; core.addons.removeAll { it.key == key } },
        enable = { key -> core.enabled += key; core.accept })

    @Test fun validTokenInstallsCometAndRetiresOlderCometLinks() = runBlocking {
        val core = FakeCore(mutableListOf(addon("cinemeta", "com.linvo.cinemeta", "Cinemeta"),
            addon("old", "comet.elfhosted.com", "Comet | ElfHosted")))
        val reply = flow(core, RealDebridAccount.Valid("robert")).connectToken(token)
        assertTrue(reply.done)
        assertEquals(app.kleer.ui.FeedbackTone.Success, reply.feedbackTone())
        assertTrue(reply.message.contains("robert"))
        assertEquals(listOf(CometSetup.manifestUrl(token)), core.installs)
        assertEquals(listOf("old"), core.removed)
        assertEquals(listOf("cinemeta", InstallLinkParser().parse(CometSetup.manifestUrl(token)).identity), core.addons.map { it.key })
    }

    @Test fun sameTokenAgainOnlyReenablesTheExistingInstall() = runBlocking {
        val key = InstallLinkParser().parse(CometSetup.manifestUrl(token)).identity
        val core = FakeCore(mutableListOf(addon(key, "comet.elfhosted.com", "Comet | ElfHosted | RD", enabled = false)))
        assertTrue(flow(core, RealDebridAccount.Valid("robert")).connectToken(token).done)
        assertTrue(core.installs.isEmpty())
        assertEquals(listOf(key), core.enabled)
        assertTrue(core.removed.isEmpty())
    }

    @Test fun aFailedReenableKeepsThePreviousWorkingSetup() = runBlocking {
        val key = InstallLinkParser().parse(CometSetup.manifestUrl(token)).identity
        val core = FakeCore(mutableListOf(addon(key, "comet", "Comet", enabled = false), addon("old", "comet", "Comet")))
        core.accept = false
        val result = flow(core, RealDebridAccount.Valid("test")).connectToken(token)
        assertFalse(result.done)
        assertFalse(result.message.contains(token))
        assertTrue(core.removed.isEmpty())
    }

    @Test fun rejectedOrUnreachableTokensInstallNothing() = runBlocking {
        val core = FakeCore(mutableListOf(addon("old", "comet.elfhosted.com", "Comet")))
        val rejected = flow(core, RealDebridAccount.Rejected).connectToken(token)
        assertFalse(rejected.done)
        assertEquals(app.kleer.ui.FeedbackTone.Error, rejected.feedbackTone())
        assertFalse(flow(core, RealDebridAccount.Unreachable).connectToken(token).done)
        assertFalse(flow(core, RealDebridAccount.Valid("x")).connectToken("not a token").done)
        core.accept = false
        assertFalse(flow(core, RealDebridAccount.Valid("x")).connectToken(token).done)
        assertTrue(core.removed.isEmpty())
    }

    @Test fun phoneCanSendAConfiguredManifestLinkInstead() = runBlocking {
        val core = FakeCore(mutableListOf())
        val received = mutableListOf<String>()
        val flow = flow(core, RealDebridAccount.Rejected)
        val reply = flow.submit(PhoneSubmission("", "stremio://example.test/cfg/manifest.json"), received::add)
        assertTrue(reply.done)
        assertFalse(flow.submit(PhoneSubmission("", "javascript:alert(1)"), received::add).done)
        assertEquals(listOf("https://example.test/cfg/manifest.json"), received)
        assertTrue("Links must wait for review in Kleer", core.installs.isEmpty())
    }

    private fun request(url: String, form: Map<String, String>? = null): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000; connection.readTimeout = 10_000
        if (form != null) {
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            OutputStreamWriter(connection.outputStream).use { writer ->
                writer.write(form.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" })
            }
        }
        val code = connection.responseCode
        val body = (if (code < 400) connection.inputStream else connection.errorStream).bufferedReader().use { it.readText() }
        return code to body
    }

    @Test fun bothChoicesAreVisibleAndAPhoneCanCorrectAnAddonLinkWithoutRepostingAToken() = runBlocking {
        val submitted = mutableListOf<PhoneSubmission>()
        val server = PhoneHandoffServer(this + Dispatchers.IO, onSubmit = {
            submitted += it
            HandoffReply(it.link.endsWith("/manifest.json"), "Check the link")
        }, bindAddress = InetAddress.getLoopbackAddress())
        val url = server.url("127.0.0.1", server.start())
        try {
            withContext(Dispatchers.IO) {
                val page = request(url).second
                assertTrue(page.contains("Real-Debrid</label>"))
                assertTrue(page.contains("Addon link</label>"))
                assertFalse(page.contains("<details>"))
                assertEquals(2, "<form ".toRegex().findAll(page).count())
                assertTrue(request(url, mapOf("link" to "")).second.contains("Paste your setup link first."))
                val retry = request(url, mapOf("link" to "private-draft")).second
                assertTrue(retry.contains("id=addon checked"))
                assertFalse(retry.contains("private-draft"))
                val valid = request(url, mapOf("link" to "stremio://addon.test/private/manifest.json")).second
                assertTrue(valid.contains("All set"))
                assertFalse(valid.contains("addon.test"))
            }
            assertEquals(2, submitted.size)
            assertTrue(submitted.all { it.token.isEmpty() })
        } finally { server.stop() }
    }

    @Test fun aDoubleTapOnConnectOnlyChecksOneToken() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val checks = AtomicInteger()
        val server = PhoneHandoffServer(this, onSubmit = {
            checks.incrementAndGet()
            started.complete(Unit)
            finish.await()
            HandoffReply(true, "Connected")
        }, bindAddress = InetAddress.getLoopbackAddress())
        val url = server.url("127.0.0.1", server.start())
        val form = mapOf("token" to token)
        try {
            val first = async(Dispatchers.IO) { request(url, form) }
            withTimeout(5_000) { started.await() }
            val second = withContext(Dispatchers.IO) { request(url, form) }
            assertTrue(second.second.contains("already checking"))
            assertFalse(second.second.contains(token))
            finish.complete(Unit)
            assertTrue(first.await().second.contains("Connected"))
            assertEquals(1, checks.get())
        } finally { finish.complete(Unit); server.stop() }
    }

    @Test fun handoffPageOnlyAnswersItsSecretPathAndStopsAfterSuccess() = runBlocking {
        val received = mutableListOf<PhoneSubmission>()
        val server = PhoneHandoffServer(this + Dispatchers.IO, onSubmit = { submission ->
            received += submission
            if (submission.token == "wrong") HandoffReply(false, "Real-Debrid didn't accept <that>") else HandoffReply(true, "Comet is ready")
        }, bindAddress = InetAddress.getLoopbackAddress())
        val port = server.start()
        val url = server.url("127.0.0.1", port)
        withContext(Dispatchers.IO) {
            val form = request(url)
            assertEquals(200, form.first)
            assertTrue(form.second.contains("real-debrid.com/apitoken"))
            assertEquals(404, request("http://127.0.0.1:$port/").first)
            assertEquals(404, request("http://127.0.0.1:$port/${"0".repeat(32)}", mapOf("token" to "x")).first)
            val empty = request(url, mapOf("token" to ""))
            assertTrue(empty.second.contains("Paste your Real-Debrid API token first."))
            val wrong = request(url, mapOf("token" to "wrong"))
            assertTrue(wrong.second.contains("&lt;that&gt;"))
            val ok = request(url, mapOf("token" to " $token ", "link" to ""))
            assertTrue(ok.second.contains("Comet is ready"))
            assertThrows(java.io.IOException::class.java) { request(url) }
        }
        assertEquals(listOf("wrong", token), received.map { it.token })
        assertFalse(received.toString().contains(token))
        server.stop()
    }
    @Test fun aPhoneThatDropsItsConnectionDoesNotStopTheHandoffPage() = runBlocking {
        val failures = mutableListOf<Throwable>()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.Job() +
            kotlinx.coroutines.CoroutineExceptionHandler { _, error -> synchronized(failures) { failures += error } })
        val server = PhoneHandoffServer(scope, onSubmit = { HandoffReply(true, "Comet is ready") }, bindAddress = InetAddress.getLoopbackAddress())
        val port = server.start()
        val url = server.url("127.0.0.1", port)
        withContext(Dispatchers.IO) {
            // Half a request, then a reset: the server's read fails with an IOException.
            java.net.Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.setSoLinger(true, 0)
                socket.getOutputStream().apply { write("POST ${java.net.URI(url).path} HTTP/1.1\r\nContent-Length: 500\r\n\r\ntoken=".toByteArray()); flush() }
                Thread.sleep(150)
            }
            Thread.sleep(300)
            assertEquals(200, request(url).first)
        }
        assertTrue("Unexpected failures: $failures", synchronized(failures) { failures.isEmpty() })
        assertTrue(scope.coroutineContext[kotlinx.coroutines.Job]!!.isActive)
        server.stop()
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }
}
