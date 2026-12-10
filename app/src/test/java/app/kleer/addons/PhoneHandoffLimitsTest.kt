package app.kleer.addons

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hand-off page is on the home network: a device there must not be able to tie up the app's IO threads. */
class PhoneHandoffLimitsTest {
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val server = PhoneHandoffServer(scope, onSubmit = { HandoffReply(true, "ok") }, bindAddress = InetAddress.getLoopbackAddress())
    private val sockets = mutableListOf<Socket>()

    @After fun tearDown() { sockets.forEach { runCatching { it.close() } }; server.stop(); scope.cancel() }

    private fun closedByServer(socket: Socket): Boolean {
        socket.soTimeout = 1_500
        return try { socket.getInputStream().read() < 0 } catch (_: java.net.SocketTimeoutException) { false } catch (_: java.io.IOException) { true }
    }

    @Test fun manyIdleConnectionsAreTurnedAwayAndThePageStillAnswersOnceTheyLeave() {
        val port = server.start()
        val url = server.url("127.0.0.1", port)
        repeat(30) { sockets += Socket(InetAddress.getLoopbackAddress(), port) }
        Thread.sleep(300)
        val turnedAway = sockets.count(::closedByServer)
        assertTrue("only ${PhoneHandoffServer.MAX_CLIENTS} idle connections are served, $turnedAway of 30 turned away",
            turnedAway >= 30 - PhoneHandoffServer.MAX_CLIENTS)
        sockets.forEach { it.close() }
        Thread.sleep(300)
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 3_000; connection.readTimeout = 5_000
        assertEquals(200, connection.responseCode)
    }

    @Test fun aRequestWithEndlessHeadersIsCutOff() {
        val port = server.start()
        val path = URL(server.url("127.0.0.1", port)).path
        val socket = Socket(InetAddress.getLoopbackAddress(), port).also { sockets += it }
        val out = socket.getOutputStream()
        out.write("GET $path HTTP/1.1\r\n".toByteArray())
        // No blank line ever comes: the server must give up on its own (431, or closing), not wait on the headers.
        var cutOff = false
        try {
            repeat(PhoneHandoffServer.MAX_HEADERS + 10) { out.write("X-Filler-$it: x\r\n".toByteArray()) }
            out.flush()
            socket.soTimeout = 5_000
            val status = socket.getInputStream().bufferedReader().readLine()
            cutOff = status == null || status.contains(" 431 ")
        } catch (_: java.net.SocketTimeoutException) { cutOff = false
        } catch (_: java.io.IOException) { cutOff = true } // reset by the server
        assertTrue("the server kept reading headers", cutOff)
    }
}
