package app.kleer.features

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The TV's answer to a command, shown on the phone. */
internal data class TvReply(val ok: Boolean, val message: String)

/**
 * The TV's end: a plain TCP server. Unknown phones may only ask to pair; pairing needs OK on the TV ([confirm]),
 * one at a time and a few a window ([pairingLimit] per [pairingWindowMs]). Paired phones send sealed commands.
 */
internal class TvLinkServer(
    private val scope: CoroutineScope,
    private val tvId: String,
    private val tvName: () -> String,
    private val phones: suspend () -> List<LinkPeer>,
    private val remember: suspend (LinkPeer) -> Unit,
    /** Shows the code on the TV; true once the viewer pressed OK, false on Back or after a while. */
    private val confirm: suspend (phoneName: String, code: String) -> Boolean,
    private val onCommand: suspend (TvCommand) -> TvReply,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pairingLimit: Int = 5,
    private val pairingWindowMs: Long = 10 * 60_000L,
    private val bindAddress: InetAddress? = null,
) {
    private var socket: ServerSocket? = null
    private var job: Job? = null
    private val pairing = AtomicBoolean(false)
    private val attempts = ArrayDeque<Long>()

    /** Starts listening on a port of its own and returns it. */
    fun start(): Int {
        val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(bindAddress, 0)) }
        socket = server
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val client = try { server.accept() } catch (_: Exception) { break }
                launch {
                    try { client.use { handle(it) } } catch (error: CancellationException) { throw error } catch (_: Exception) {}
                }
            }
        }
        return server.localPort
    }

    fun stop() { runCatching { socket?.close() }; job?.cancel(); socket = null; job = null }

    private fun allowPairing(): Boolean = synchronized(attempts) {
        val now = clock()
        while (attempts.isNotEmpty() && now - attempts.first() > pairingWindowMs) attempts.removeFirst()
        if (attempts.size >= pairingLimit) return false
        attempts.addLast(now); true
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = 20_000
        val lines = LinkLines(client)
        val challenge = TvLinkProtocol.nonce()
        lines.write("HELLO ${TvLinkProtocol.field(tvId)} ${TvLinkProtocol.field(tvName())} ${TvLinkProtocol.b64(challenge)}")
        var lastCounter = -1L
        while (true) {
            val line = lines.read() ?: return
            val p = line.split(' ')
            when (p[0]) {
                "PAIR" -> return pair(lines, p)
                "CMD" -> {
                    if (p.size != 4) return lines.write("NO ${TvLinkProtocol.field("Not understood")}")
                    val phoneId = runCatching { TvLinkProtocol.unfield(p[1]) }.getOrNull()
                    val counter = p[2].toLongOrNull()
                    val peer = phones().firstOrNull { it.id == phoneId }
                    if (peer == null || counter == null) return lines.write("NO ${TvLinkProtocol.field("This phone is not paired with this TV. Connect it again.")}")
                    if (counter <= lastCounter) return lines.write("NO ${TvLinkProtocol.field("Refused")}")
                    val text = TvLinkProtocol.open(peer.key, TvLinkProtocol.ToTv, challenge, peer.id, counter, p[3])
                    val command = text?.let(TvCommand::decode) ?: return lines.write("NO ${TvLinkProtocol.field("Refused")}")
                    lastCounter = counter
                    val reply = try { onCommand(command) } catch (error: CancellationException) { throw error } catch (_: Exception) { TvReply(false, "Something went wrong on the TV.") }
                    lines.write("OK ${TvLinkProtocol.seal(peer.key, TvLinkProtocol.ToPhone, challenge, peer.id, counter,
                        "${if (reply.ok) 1 else 0} ${TvLinkProtocol.field(reply.message)}")}")
                }
                else -> return
            }
        }
    }

    private suspend fun pair(lines: LinkLines, p: List<String>) {
        if (p.size != 4) return
        if (!allowPairing()) return lines.write("NO ${TvLinkProtocol.field("Too many tries. Wait a few minutes and try again.")}")
        if (!pairing.compareAndSet(false, true)) return lines.write("NO ${TvLinkProtocol.field("The TV is pairing with another phone.")}")
        try {
            val phoneId = TvLinkProtocol.unfield(p[1]).take(64)
            val phoneName = TvLinkProtocol.unfield(p[2]).take(40)
            val commit = TvLinkProtocol.unb64(p[3])
            val own = TvLinkProtocol.keyPair()
            val tvPub = own.public.encoded
            val tvNonce = TvLinkProtocol.nonce()
            lines.write("KEY ${TvLinkProtocol.b64(tvPub)} ${TvLinkProtocol.b64(tvNonce)}")
            val open = lines.read()?.split(' ') ?: return
            if (open.size != 3 || open[0] != "OPEN") return
            val phonePub = TvLinkProtocol.unb64(open[1])
            val phoneNonce = TvLinkProtocol.unb64(open[2])
            if (!TvLinkProtocol.commit(phonePub, phoneNonce).contentEquals(commit)) return lines.write("NO ${TvLinkProtocol.field("Refused")}")
            val agreement = TvLinkProtocol.agree(own, phonePub, phoneId, tvId, phonePub, tvPub, phoneNonce, tvNonce)
            lines.socket.soTimeout = 0
            val yes = withTimeoutOrNull(90_000) { confirm(phoneName, agreement.code) } == true
            if (!yes) return lines.write("NO ${TvLinkProtocol.field("Not confirmed on the TV.")}")
            remember(LinkPeer(phoneId, phoneName, agreement.key))
            lines.write("PAIRED ${TvLinkProtocol.seal(agreement.key, TvLinkProtocol.ToPhone, tvNonce, phoneId, 0, "ok")}")
        } finally { pairing.set(false) }
    }
}

/** The phone's end: one short connection per pairing or command. */
internal class TvLinkClient(private val phoneId: String, private val phoneName: String, private val timeoutMs: Int = 8_000) {
    class Hello(val tvId: String, val tvName: String, val challenge: ByteArray)

    private fun hello(lines: LinkLines): Hello? {
        val p = lines.read()?.split(' ') ?: return null
        if (p.size != 4 || p[0] != "HELLO") return null
        return Hello(TvLinkProtocol.unfield(p[1]), TvLinkProtocol.unfield(p[2]), TvLinkProtocol.unb64(p[3]))
    }

    private fun connect(host: InetAddress, port: Int) = Socket().apply { connect(InetSocketAddress(host, port), timeoutMs); soTimeout = timeoutMs }

    sealed interface PairResult {
        data class Paired(val tv: LinkPeer) : PairResult
        data class Failed(val message: String) : PairResult
    }

    /**
     * Pairs with the TV at [host]:[port]. [showCode] is called with the code the TV shows too, before the viewer
     * confirms there; the call returns once they did (or did not).
     */
    fun pair(host: InetAddress, port: Int, showCode: (String) -> Unit): PairResult = try {
        connect(host, port).use { socket ->
            val lines = LinkLines(socket)
            val hello = hello(lines) ?: return PairResult.Failed("That is not a Kleer TV.")
            val own = TvLinkProtocol.keyPair()
            val phonePub = own.public.encoded
            val phoneNonce = TvLinkProtocol.nonce()
            lines.write("PAIR ${TvLinkProtocol.field(phoneId)} ${TvLinkProtocol.field(phoneName)} ${TvLinkProtocol.b64(TvLinkProtocol.commit(phonePub, phoneNonce))}")
            val key = lines.read()?.split(' ') ?: return PairResult.Failed("The TV did not answer.")
            if (key[0] == "NO") return PairResult.Failed(runCatching { TvLinkProtocol.unfield(key[1]) }.getOrDefault("Refused"))
            if (key.size != 3 || key[0] != "KEY") return PairResult.Failed("The TV did not answer.")
            val tvPub = TvLinkProtocol.unb64(key[1])
            val tvNonce = TvLinkProtocol.unb64(key[2])
            lines.write("OPEN ${TvLinkProtocol.b64(phonePub)} ${TvLinkProtocol.b64(phoneNonce)}")
            val agreement = TvLinkProtocol.agree(own, tvPub, phoneId, hello.tvId, phonePub, tvPub, phoneNonce, tvNonce)
            showCode(agreement.code)
            socket.soTimeout = 100_000
            val done = lines.read()?.split(' ') ?: return PairResult.Failed("Not confirmed on the TV.")
            when {
                done[0] == "PAIRED" && done.size == 2 &&
                    TvLinkProtocol.open(agreement.key, TvLinkProtocol.ToPhone, tvNonce, phoneId, 0, done[1]) == "ok" ->
                    PairResult.Paired(LinkPeer(hello.tvId, hello.tvName, agreement.key))
                done[0] == "NO" -> PairResult.Failed(runCatching { TvLinkProtocol.unfield(done[1]) }.getOrDefault("Refused"))
                else -> PairResult.Failed("Pairing failed. Try again.")
            }
        }
    } catch (_: Exception) { PairResult.Failed("Could not reach the TV. Check that the phone is on the same Wi-Fi.") }

    /** Sends [commands] in order on one connection; the TV's answer to the last one. */
    fun send(host: InetAddress, port: Int, tv: LinkPeer, vararg commands: TvCommand): TvReply = try {
        connect(host, port).use { socket ->
            val lines = LinkLines(socket)
            val hello = hello(lines) ?: return TvReply(false, "That is not a Kleer TV.")
            if (hello.tvId != tv.id) return TvReply(false, "That is not ${tv.name}.")
            var reply = TvReply(false, "Nothing sent.")
            var counter = 0L
            for (command in commands) {
                counter++
                lines.write("CMD ${TvLinkProtocol.field(phoneId)} $counter ${TvLinkProtocol.seal(tv.key, TvLinkProtocol.ToTv, hello.challenge, phoneId, counter, command.encode())}")
                val p = lines.read()?.split(' ') ?: return TvReply(false, "The TV did not answer.")
                reply = when {
                    p[0] == "OK" && p.size == 2 -> {
                        val text = TvLinkProtocol.open(tv.key, TvLinkProtocol.ToPhone, hello.challenge, phoneId, counter, p[1])?.split(' ')
                            ?: return TvReply(false, "The TV's answer could not be read.")
                        TvReply(text[0] == "1", TvLinkProtocol.unfield(text[1]))
                    }
                    p[0] == "NO" -> return TvReply(false, runCatching { TvLinkProtocol.unfield(p[1]) }.getOrDefault("Refused"))
                    else -> return TvReply(false, "The TV did not answer.")
                }
            }
            reply
        }
    } catch (_: Exception) { TvReply(false, "Could not reach the TV. Check that the phone is on the same Wi-Fi.") }
}
