package app.kleer.features

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The TV's answer to a command, shown on the phone. */
internal data class TvReply(val ok: Boolean, val message: String)

/**
 * The TV's end: a plain TCP server. Unknown phones may only ask to pair, and only while the viewer has the TV's
 * "Pair a phone" page open ([pairingOpen]); at any other time a `PAIR` is dropped without a word, a page or a try
 * counted. Pairing needs OK on the TV ([confirm]), one at a time and a few a window ([pairingLimit] per
 * [pairingWindowMs]). Paired phones send sealed commands.
 *
 * Nothing a peer sends can hurt the app: connections run on the link's own small thread pool (never the app's IO
 * threads), at most [maxConnections] at once and one per address; a line is at most [LinkLines.MaxLine] bytes; an
 * unauthenticated connection has [helloMs] in all; and anything thrown in a connection only closes it.
 */
internal class TvLinkServer(
    private val tvId: String,
    private val tvName: () -> String,
    /** The paired phones, from memory (called for every command; must not touch storage). */
    private val phones: () -> List<LinkPeer>,
    private val remember: suspend (LinkPeer) -> Unit,
    /** True while the viewer has the pairing page open on the TV. */
    private val pairingOpen: () -> Boolean,
    /** Shows the code on the TV; true once the viewer pressed Pair, false on Back or after a while. */
    private val confirm: suspend (phoneName: String, code: String) -> Boolean,
    private val onCommand: suspend (TvCommand) -> TvReply,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pairingLimit: Int = 5,
    private val pairingWindowMs: Long = 10 * 60_000L,
    private val bindAddress: InetAddress? = null,
    private val maxConnections: Int = 4,
    private val helloMs: Long = 10_000,
    private val idleMs: Int = 30_000,
) {
    private var socket: ServerSocket? = null
    private var pool: ExecutorService? = null
    private var scope: CoroutineScope? = null
    private val pairing = AtomicBoolean(false)
    private val attempts = ArrayDeque<Long>()
    private val open = AtomicInteger(0)
    private val perAddress = ConcurrentHashMap<InetAddress, Boolean>()
    /** Connections per address, served or waiting: one host on the LAN can never take every slot. */
    private val fromAddress = HashMap<InetAddress, Int>()

    /** Starts listening on a port of its own and returns it. */
    fun start(): Int {
        val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(bindAddress, 0)) }
        socket = server
        val threads = Executors.newFixedThreadPool(PoolThreads) { r -> Thread(r, "kleer-tv-link").apply { isDaemon = true } }
        pool = threads
        val own = CoroutineScope(SupervisorJob() + threads.asCoroutineDispatcher() + CoroutineExceptionHandler { _, _ -> })
        scope = own
        // One thread waits in accept(); the others serve at most [maxConnections] - but never more than the pool has.
        Thread({ acceptLoop(server, own) }, "kleer-tv-link-accept").apply { isDaemon = true }.start()
        return server.localPort
    }

    private fun acceptLoop(server: ServerSocket, own: CoroutineScope) {
        while (!server.isClosed) {
            val client = try { server.accept() } catch (_: Throwable) { break }
            val address = client.inetAddress
            if (open.incrementAndGet() > maxConnections) { open.decrementAndGet(); runCatching { client.close() }; continue }
            val admitted = synchronized(fromAddress) {
                val now = fromAddress[address] ?: 0
                (now < MaxPerAddress).also { if (it) fromAddress[address] = now + 1 }
            }
            if (!admitted) { open.decrementAndGet(); runCatching { client.close() }; continue }
            own.launch {
                var mine = false
                try {
                    // One connection per address; a phone's next keystroke may arrive while its last one is closing.
                    mine = withTimeoutOrNull(AddressWaitMs) { while (perAddress.putIfAbsent(address, true) != null) delay(20); true } == true
                    if (mine) handle(client)
                } catch (error: CancellationException) { throw error } catch (_: Throwable) {
                } finally {
                    runCatching { client.close() }; if (mine) perAddress.remove(address)
                    synchronized(fromAddress) { val left = (fromAddress[address] ?: 1) - 1; if (left <= 0) fromAddress.remove(address) else fromAddress[address] = left }
                    open.decrementAndGet()
                }
            }
        }
    }

    fun stop() {
        runCatching { socket?.close() }
        scope?.cancel(); pool?.shutdownNow()
        socket = null; scope = null; pool = null
    }

    private fun allowPairing(): Boolean = synchronized(attempts) {
        val now = clock()
        while (attempts.isNotEmpty() && now - attempts.first() > pairingWindowMs) attempts.removeFirst()
        if (attempts.size >= pairingLimit) return false
        attempts.addLast(now); true
    }

    private fun no(reason: String) = "NO ${TvLinkProtocol.field(reason)}"

    private suspend fun handle(client: Socket) {
        val lines = LinkLines(client, clock).apply { deadline = clock() + helloMs; idleMs = this@TvLinkServer.idleMs }
        val tvNonce = TvLinkProtocol.nonce()
        lines.write("HELLO ${TvLinkProtocol.field(tvId)} ${TvLinkProtocol.field(tvName())} ${TvLinkProtocol.b64(tvNonce)}")
        val first = lines.read()?.split(' ') ?: return
        when (first[0]) {
            "PAIR" -> pair(lines, first, tvNonce)
            "LINK" -> link(lines, first, tvNonce)
        }
    }

    private suspend fun link(lines: LinkLines, p: List<String>, tvNonce: ByteArray) {
        if (p.size != 3) return
        val phoneId = runCatching { TvLinkProtocol.unfield(p[1]) }.getOrNull() ?: return
        val phoneNonce = runCatching { TvLinkProtocol.unb64(p[2]) }.getOrNull()?.takeIf { it.size in 16..64 } ?: return
        val peer = phones().firstOrNull { it.id == phoneId } ?: return lines.write(no("This phone is not paired with this TV. Connect it again."))
        val session = TvLinkProtocol.session(peer.key, tvId, peer.id, tvNonce, phoneNonce)
        var expected = 0L
        while (true) {
            val c = lines.read()?.split(' ') ?: return
            if (c.size != 3 || c[0] != "CMD" || c[1].toLongOrNull() != expected) return lines.write(no("Refused"))
            val command = session.open(TvLinkProtocol.ToTv, expected, c[2])?.let(TvCommand::decode) ?: return lines.write(no("Refused"))
            // Proven: from here the phone has the modest idle limit, not the hello deadline.
            lines.deadline = Long.MAX_VALUE
            val reply = try { onCommand(command) } catch (error: CancellationException) { throw error } catch (_: Throwable) { TvReply(false, "Something went wrong on the TV.") }
            lines.write("OK ${session.seal(TvLinkProtocol.ToPhone, expected, "${if (reply.ok) 1 else 0} ${TvLinkProtocol.field(reply.message)}")}")
            expected++
        }
    }

    private suspend fun pair(lines: LinkLines, p: List<String>, tvNonce: ByteArray) {
        if (p.size != 4) return
        // Outside the viewer's pairing window: no answer, no page, no try counted.
        if (!pairingOpen()) return
        if (!allowPairing()) return lines.write(no("Too many tries. Wait a few minutes and try again."))
        if (!pairing.compareAndSet(false, true)) return lines.write(no("The TV is pairing with another phone."))
        try {
            val phoneId = TvLinkProtocol.unfield(p[1]).take(64)
            // Shown on the TV: no control or direction-changing characters, so a name cannot disguise itself.
            val phoneName = TvLinkProtocol.unfield(p[2]).filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                .take(40).ifBlank { "A phone" }
            val commit = TvLinkProtocol.unb64(p[3])
            val own = TvLinkProtocol.keyPair()
            val tvPub = own.public.encoded
            val keyNonce = TvLinkProtocol.nonce()
            lines.write("KEY ${TvLinkProtocol.b64(tvPub)} ${TvLinkProtocol.b64(keyNonce)}")
            val open = lines.read()?.split(' ') ?: return
            if (open.size != 3 || open[0] != "OPEN") return
            val phonePub = TvLinkProtocol.unb64(open[1])
            val phoneNonce = TvLinkProtocol.unb64(open[2])
            if (phoneNonce.size !in 16..64 || !TvLinkProtocol.commit(phonePub, phoneNonce).contentEquals(commit)) return lines.write(no("Refused"))
            val agreement = TvLinkProtocol.agree(own, phonePub, phoneId, tvId, phonePub, tvPub, phoneNonce, keyNonce)
            val yes = withTimeoutOrNull(90_000) { confirm(phoneName, agreement.code) } == true
            if (!yes) return lines.write(no("Not confirmed on the TV."))
            remember(LinkPeer(phoneId, phoneName, agreement.key))
            val proof = TvLinkProtocol.session(agreement.key, tvId, phoneId, tvNonce, phoneNonce).seal(TvLinkProtocol.ToPhone, 0, "ok")
            lines.write("PAIRED $proof")
        } finally { pairing.set(false) }
    }

    companion object {
        const val PoolThreads = 4
        private const val AddressWaitMs = 1_500L
        /** One served and two waiting (a phone's keystrokes may overlap); always below the overall cap. */
        const val MaxPerAddress = 3
    }
}

/** The phone's end: one short connection per pairing or command. */
internal class TvLinkClient(private val phoneId: String, private val phoneName: String, private val timeoutMs: Int = 8_000,
    private val clock: () -> Long = System::currentTimeMillis) {
    class Hello(val tvId: String, val tvName: String, val nonce: ByteArray)

    private fun hello(lines: LinkLines): Hello? {
        val p = lines.read()?.split(' ') ?: return null
        if (p.size != 4 || p[0] != "HELLO") return null
        return Hello(TvLinkProtocol.unfield(p[1]), TvLinkProtocol.unfield(p[2]), TvLinkProtocol.unb64(p[3]).takeIf { it.size in 16..64 } ?: return null)
    }

    private fun connect(host: InetAddress, port: Int) = Socket().apply { connect(InetSocketAddress(host, port), timeoutMs); soTimeout = timeoutMs }

    sealed interface PairResult {
        data class Paired(val tv: LinkPeer, val code: String) : PairResult
        data class Failed(val message: String) : PairResult
    }

    /**
     * Pairs with the TV at [host]:[port]. [showCode] is called with the code the TV shows too, before the viewer
     * confirms there; the call returns once they did (or did not). A [PairResult.Paired] still needs the viewer's
     * "Yes, the TV shows this code" on the phone before it is stored (a fake TV can answer PAIRED too).
     */
    fun pair(host: InetAddress, port: Int, showCode: (String) -> Unit): PairResult = try {
        connect(host, port).use { socket ->
            val lines = LinkLines(socket, clock).apply { idleMs = timeoutMs; deadline = clock() + 2L * timeoutMs }
            val hello = hello(lines) ?: return PairResult.Failed("That is not a Kleer TV.")
            val own = TvLinkProtocol.keyPair()
            val phonePub = own.public.encoded
            val phoneNonce = TvLinkProtocol.nonce()
            lines.write("PAIR ${TvLinkProtocol.field(phoneId)} ${TvLinkProtocol.field(phoneName)} ${TvLinkProtocol.b64(TvLinkProtocol.commit(phonePub, phoneNonce))}")
            val key = lines.read()?.split(' ') ?: return PairResult.Failed("The TV did not answer. On the TV, open Settings > $TvPhonesCardName > Pair a phone first, then try again.")
            if (key[0] == "NO") return PairResult.Failed(runCatching { TvLinkProtocol.unfield(key[1]) }.getOrDefault("Refused"))
            if (key.size != 3 || key[0] != "KEY") return PairResult.Failed("The TV did not answer.")
            val tvPub = TvLinkProtocol.unb64(key[1])
            val keyNonce = TvLinkProtocol.unb64(key[2])
            lines.write("OPEN ${TvLinkProtocol.b64(phonePub)} ${TvLinkProtocol.b64(phoneNonce)}")
            val agreement = TvLinkProtocol.agree(own, tvPub, phoneId, hello.tvId, phonePub, tvPub, phoneNonce, keyNonce)
            showCode(agreement.code)
            // The TV waits up to 90 s for the viewer; a TV that dribbles bytes still ends here.
            lines.idleMs = 100_000; lines.deadline = clock() + 100_000
            val done = lines.read()?.split(' ') ?: return PairResult.Failed("Not confirmed on the TV.")
            when {
                done[0] == "PAIRED" && done.size == 2 &&
                    TvLinkProtocol.session(agreement.key, hello.tvId, phoneId, hello.nonce, phoneNonce).open(TvLinkProtocol.ToPhone, 0, done[1]) == "ok" ->
                    PairResult.Paired(LinkPeer(hello.tvId, hello.tvName, agreement.key), agreement.code)
                done[0] == "NO" -> PairResult.Failed(runCatching { TvLinkProtocol.unfield(done[1]) }.getOrDefault("Refused"))
                else -> PairResult.Failed("Pairing failed. Try again.")
            }
        }
    } catch (_: Exception) { PairResult.Failed("Could not reach the TV. Check that the phone is on the same Wi-Fi.") }

    /** Sends [commands] in order on one connection; the TV's answer to the last one. */
    fun send(host: InetAddress, port: Int, tv: LinkPeer, vararg commands: TvCommand): TvReply = try {
        connect(host, port).use { socket ->
            val lines = LinkLines(socket, clock).apply { idleMs = timeoutMs; deadline = clock() + 2L * timeoutMs }
            val hello = hello(lines) ?: return TvReply(false, "That is not a Kleer TV.")
            if (hello.tvId != tv.id) return TvReply(false, "That is not ${tv.name}.")
            val phoneNonce = TvLinkProtocol.nonce()
            val session = TvLinkProtocol.session(tv.key, tv.id, phoneId, hello.nonce, phoneNonce)
            lines.write("LINK ${TvLinkProtocol.field(phoneId)} ${TvLinkProtocol.b64(phoneNonce)}")
            var reply = TvReply(false, "Nothing sent.")
            for ((counter, command) in commands.withIndex().map { it.index.toLong() to it.value }) {
                lines.write("CMD $counter ${session.seal(TvLinkProtocol.ToTv, counter, command.encode())}")
                // Each answer within its own deadline: a TV (or anything posing as one) cannot hold the phone by dribbling.
                lines.deadline = clock() + 2L * timeoutMs
                val p = lines.read()?.split(' ') ?: return TvReply(false, "The TV did not answer.")
                reply = when {
                    p[0] == "OK" && p.size == 2 -> {
                        val text = session.open(TvLinkProtocol.ToPhone, counter, p[1])?.split(' ')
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
