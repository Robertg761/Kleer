package app.kleer.addons

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*

/** What the phone sent: a Real-Debrid token, or a complete configured manifest link. */
data class PhoneSubmission(val token: String, val link: String) {
    override fun toString() = "PhoneSubmission([private])"
}

/** The page the phone is shown. */
sealed interface HandoffForm {
    val empty: String
    /** Real-Debrid token, or a configured Comet link. */
    data object Comet : HandoffForm { override val empty = "Paste your Real-Debrid API token first." }
    /** One link (an addon's setup link, a magnet link) typed on the phone instead of with the remote. */
    data class Link(val title: String, val intro: String, val label: String) : HandoffForm {
        override val empty = "Paste the link first."
    }
}

/** The TV's answer, shown on the phone. [done] closes the page and the server. */
data class HandoffReply(val done: Boolean, val message: String)

/**
 * A short-lived page on the local network so a phone can hand the TV a Real-Debrid token. It lives only
 * while the setup QR is open, answers only at an unguessable one-time path, and stops after a success.
 * The token crosses the home network once over plain HTTP; nothing is stored here.
 */
class PhoneHandoffServer(
    private val scope: CoroutineScope,
    private val onSubmit: suspend (PhoneSubmission) -> HandoffReply,
    private val bindAddress: InetAddress? = null,
    /** What the phone page asks for: the Real-Debrid token (Comet setup) or a single link. */
    private val form: HandoffForm = HandoffForm.Comet,
) {
    private val secret = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private var socket: ServerSocket? = null
    private var job: Job? = null
    /** Connections being served now. Each holds a blocking IO thread, so a device that opens many is turned away. */
    private val clients = AtomicInteger()

    /** Starts listening and returns the port. */
    fun start(): Int {
        val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(bindAddress, 0)) }
        socket = server
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val client = try { server.accept() } catch (_: Exception) { break }
                if (clients.incrementAndGet() > MAX_CLIENTS) { clients.decrementAndGet(); runCatching { client.close() }; continue }
                // A phone that stalls, resets or leaves mid-reply only ends its own connection.
                launch {
                    try { client.use { handle(it) } }
                    catch (error: kotlinx.coroutines.CancellationException) { throw error }
                    catch (_: Exception) {}
                    finally { clients.decrementAndGet() }
                }
            }
        }
        return server.localPort
    }

    fun url(host: String, port: Int) = "http://$host:$port/$secret".also { if (addressForTests != null) urlForTests = it }

    fun stop() {
        runCatching { socket?.close() }
        job?.cancel()
        socket = null; job = null
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = 15_000
        // The whole request must arrive in time: a device trickling a byte at a time cannot hold the thread for long.
        val deadline = System.nanoTime() + REQUEST_DEADLINE_MS * 1_000_000
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()
        val requestLine = readLine(input, deadline) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return respond(output, 400, "Bad request")
        var length = 0
        var headers = 0
        while (true) {
            val header = readLine(input, deadline) ?: return
            if (header.isEmpty()) break
            if (++headers > MAX_HEADERS) return respond(output, 431, "Too many headers")
            val colon = header.indexOf(':')
            if (colon > 0 && header.substring(0, colon).trim().equals("Content-Length", true))
                length = header.substring(colon + 1).trim().toIntOrNull() ?: return respond(output, 400, "Bad request")
        }
        val path = parts[1].substringBefore('?')
        if (path != "/$secret") return respond(output, 404, page("Not found", "<p>This setup link has expired. Scan the QR code in Kleer again.</p>"))
        when (parts[0]) {
            "GET" -> respond(output, 200, form(null))
            "POST" -> {
                if (length !in 0..MAX_BODY) return respond(output, 413, "Too large")
                val body = ByteArray(length)
                var read = 0
                while (read < length && System.nanoTime() < deadline) { val n = input.read(body, read, length - read); if (n < 0) break; read += n }
                if (read < length) return
                val fields = parseForm(String(body, 0, read, Charsets.UTF_8))
                val submission = PhoneSubmission(fields["token"].orEmpty().trim(), fields["link"].orEmpty().trim())
                if (submission.token.isEmpty() && submission.link.isEmpty())
                    return respond(output, 200, form(form.empty))
                val reply = try { onSubmit(submission) } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { HandoffReply(false, "Something went wrong on the TV. Try again.") }
                if (reply.done) {
                    // Nothing more is let in before the phone reads this answer: the next request finds the page gone.
                    runCatching { socket?.close() }
                    respond(output, 200, page("All set", "<p class=ok>${escape(reply.message)}</p><p>You can close this page and pick up the remote.</p>"))
                    stop()
                } else respond(output, 200, form(reply.message))
            }
            else -> respond(output, 405, "Method not allowed")
        }
    }

    private fun readLine(input: InputStream, deadline: Long): String? {
        val bytes = StringBuilder()
        while (true) {
            if (System.nanoTime() > deadline) return null
            val b = input.read()
            if (b < 0) return if (bytes.isEmpty()) null else bytes.toString()
            if (b == '\n'.code) return bytes.toString().trimEnd('\r')
            if (bytes.length > 8192) return null
            bytes.append(b.toChar())
        }
    }

    private fun respond(output: OutputStream, status: Int, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n" +
            "Content-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII)); output.write(body); output.flush()
    }

    private fun form(message: String?) = when (val shown = form) {
        HandoffForm.Comet -> cometForm(message)
        is HandoffForm.Link -> page(shown.title, """
        <p>${escape(shown.intro)}</p>
        ${message?.let { "<p class=err>${escape(it)}</p>" } ?: ""}
        <form method=post>
          <label>${escape(shown.label)}<input name=link type=text autocomplete=off autocapitalize=off autocorrect=off spellcheck=false></label>
          <button type=submit>Send to TV</button>
        </form>""")
    }

    private fun cometForm(message: String?) = page("Connect Real-Debrid", """
        <p>Kleer will add Comet with your Real-Debrid account.</p>
        <ol><li><a href="${CometSetup.TOKEN_PAGE}" target="_blank" rel="noopener noreferrer">Open real-debrid.com/apitoken</a> and sign in.</li>
        <li>Copy your API token and paste it below.</li></ol>
        ${message?.let { "<p class=err>${escape(it)}</p>" } ?: ""}
        <form method=post>
          <label>Real-Debrid API token<input name=token type=password autocomplete=off autocapitalize=off spellcheck=false></label>
          <details><summary>Or paste a configured addon link instead</summary>
          <label>Manifest link<input name=link type=url autocomplete=off autocapitalize=off spellcheck=false></label></details>
          <button type=submit>Send to TV</button>
        </form>""")

    private fun page(title: String, content: String) = """<!doctype html><html><head><meta charset=utf-8>
        <meta name=viewport content="width=device-width,initial-scale=1"><title>Kleer · ${escape(title)}</title><style>
        body{font:17px/1.5 system-ui,sans-serif;background:#090D12;color:#F1F6FA;margin:0;padding:24px;max-width:520px}
        h1{font-size:24px}a{color:#77E2BB}label{display:block;margin:16px 0 4px}
        input{display:block;width:100%;box-sizing:border-box;margin-top:6px;padding:14px;font-size:17px;border-radius:12px;border:1px solid #556;background:#17212C;color:#fff}
        button{margin-top:20px;width:100%;padding:16px;font-size:18px;border:0;border-radius:12px;background:#77E2BB;color:#090D12;font-weight:600}
        summary{margin-top:16px;color:#ADBCCB}.err{color:#FFB4A9}.ok{color:#77E2BB;font-size:20px}</style></head>
        <body><h1>${escape(title)}</h1>$content</body></html>"""

    companion object {
        private const val MAX_BODY = 8192
        /** At most this many connections are served at once (a phone needs one or two); the rest are closed. */
        internal const val MAX_CLIENTS = 6
        internal const val MAX_HEADERS = 64
        internal const val REQUEST_DEADLINE_MS = 20_000L

        internal fun parseForm(body: String): Map<String, String> = body.split('&').mapNotNull { pair ->
            val name = pair.substringBefore('=', "")
            if (name.isEmpty()) null
            else runCatching { URLDecoder.decode(name, "UTF-8") to URLDecoder.decode(pair.substringAfter('='), "UTF-8") }.getOrNull()
        }.toMap()

        internal fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        /** Tests only: the address [localAddress] answers, so the page can be served on a machine with no home network. */
        @androidx.annotation.VisibleForTesting @Volatile internal var addressForTests: String? = null
        /** Tests only, while [addressForTests] is set: the last page's address (the screen shows it redacted). */
        @androidx.annotation.VisibleForTesting @Volatile internal var urlForTests: String? = null

        /** The TV's private IPv4 address on the home network (Wi-Fi or Ethernet), if it has one. */
        fun localAddress(): String? = addressForTests ?: try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) { null }
    }
}
