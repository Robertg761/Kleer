package app.kleer.features

import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Both ends of "Play on TV" in one JVM over loopback: pairing, codes, sealed commands, replays and tampering. */
class TvLinkProtocolTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // macOS assigns a second IPv6 address to the loopback interface, but doesn't bind 127.0.0.2.
    // Keep both simulated phones on loopback without requiring a machine-wide network change.
    private val secondPhone = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress())
        .inetAddresses.asSequence().firstOrNull { it is Inet6Address && it.isLinkLocalAddress }
        ?: InetAddress.getByName("127.0.0.2")
    private val loopback = InetAddress.getByName(if (secondPhone is Inet6Address) "::1" else "127.0.0.1")
    private val phones = CopyOnWriteArrayList<LinkPeer>()
    private val received = CopyOnWriteArrayList<TvCommand>()
    private var tvCode: String? = null
    private var accept = true
    private var time = 0L
    private var pairingOpen = true
    private val server = TvLinkServer("tv-1", { "Living room TV" }, { phones.toList() }, { phones.add(0, it) },
        pairingOpen = { pairingOpen },
        confirm = { _, code -> tvCode = code; accept }, onCommand = { received += it; TvReply(true, "Playing on Living room TV") },
        bindAddress = loopback)
    private val port = server.start()

    @After fun stop() { server.stop(); scope.cancel() }

    private fun pair(client: TvLinkClient = TvLinkClient("phone-1", "Pixel")): Pair<TvLinkClient.PairResult, String?> {
        var phoneCode: String? = null
        return client.pair(loopback, port) { phoneCode = it } to phoneCode
    }

    @Test fun pairingShowsTheSameCodeOnBothAndAgreesOnOneKey() {
        val (result, phoneCode) = pair()
        assertTrue(result.toString(), result is TvLinkClient.PairResult.Paired)
        val tv = (result as TvLinkClient.PairResult.Paired).tv
        assertEquals(6, phoneCode!!.length)
        assertEquals(tvCode, phoneCode)
        assertEquals("Living room TV", tv.name)
        assertTrue(tv.key.contentEquals(phones.single().key))
        // Never in a log line.
        assertFalse(tv.toString().contains(TvLinkProtocol.b64(tv.key)))
    }

    @Test fun aPairedPhoneCommandsTheTvAndAnUnknownOneIsRefused() {
        val tv = (pair().first as TvLinkClient.PairResult.Paired).tv
        val reply = TvLinkClient("phone-1", "Pixel").send(loopback, port, tv, TvCommand.Play("series", "tt1", "tt1:1:2"))
        assertEquals(TvReply(true, "Playing on Living room TV"), reply)
        assertEquals(TvCommand.Play("series", "tt1", "tt1:1:2"), received.single())
        // Several commands on one connection count 0, 1, 2.
        assertTrue(TvLinkClient("phone-1", "Pixel").send(loopback, port, tv, TvCommand.Ping, TvCommand.Ping, TvCommand.Ping).ok)
        received.removeAll { it == TvCommand.Ping }
        // Another phone that knows the TV's id but not the key.
        val stranger = TvLinkClient("phone-2", "Other").send(loopback, port, LinkPeer("tv-1", "x", ByteArray(32)), TvCommand.Ping)
        assertFalse(stranger.ok)
        // A phone claiming the paired phone's id with a wrong key.
        val forger = TvLinkClient("phone-1", "Pixel").send(loopback, port, LinkPeer("tv-1", "x", ByteArray(32) { 7 }), TvCommand.Ping)
        assertFalse(forger.ok)
        assertEquals(1, received.size)
    }

    @Test fun declinedOnTheTvStoresNothing() {
        accept = false
        val (result, _) = pair()
        assertTrue(result is TvLinkClient.PairResult.Failed)
        assertTrue(phones.isEmpty())
    }

    @Test fun pairingTriesAreLimited() {
        val limited = TvLinkServer("tv-1", { "Living room TV" }, { phones.toList() }, { phones.add(0, it) }, { true },
            confirm = { _, _ -> accept }, onCommand = { TvReply(true, "") }, clock = { time }, bindAddress = loopback)
        val limitedPort = limited.start()
        try {
            fun tryPair() = TvLinkClient("phone-1", "Pixel").pair(loopback, limitedPort) {}
            accept = false
            repeat(5) { tryPair() }
            assertEquals("Too many tries. Wait a few minutes and try again.", (tryPair() as TvLinkClient.PairResult.Failed).message)
            time += 11 * 60_000L
            accept = true
            assertTrue(tryPair() is TvLinkClient.PairResult.Paired)
        } finally { limited.stop() }
    }

    @Test fun outsideThePairingWindowAPairRequestIsDroppedSilentlyAndCostsNoTry() {
        pairingOpen = false
        repeat(8) {
            val result = pair().first as TvLinkClient.PairResult.Failed
            assertTrue(result.message, result.message.contains("Pair a phone"))
        }
        assertNull(tvCode)
        // No try was counted: with the window open, pairing works at once.
        pairingOpen = true
        assertTrue(pair().first is TvLinkClient.PairResult.Paired)
    }

    @Test fun aMachineInTheMiddleGetsDifferentCodes() {
        // Two separate agreements (phone to attacker, attacker to TV) with the same ids and nonces still differ.
        val phone = TvLinkProtocol.keyPair(); val attacker = TvLinkProtocol.keyPair(); val tv = TvLinkProtocol.keyPair()
        val n1 = TvLinkProtocol.nonce(); val n2 = TvLinkProtocol.nonce()
        val phoneSide = TvLinkProtocol.agree(phone, attacker.public.encoded, "p", "t", phone.public.encoded, attacker.public.encoded, n1, n2)
        val tvSide = TvLinkProtocol.agree(tv, attacker.public.encoded, "p", "t", attacker.public.encoded, tv.public.encoded, n1, n2)
        assertFalse(phoneSide.key.contentEquals(tvSide.key))
        // The codes differ too (each run uses fresh keys: one chance in a million that they match).
        assertNotEquals(phoneSide.code, tvSide.code)
        // HKDF-Expand matches RFC 5869 test case 1.
        val prk = hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            TvLinkProtocol.expand(prk, info, 42).joinToString("") { "%02x".format(it) })
    }

    /** Opens a connection as phone-1 by hand: HELLO in, LINK out; returns the lines and the session. */
    private fun link(key: ByteArray, s: Socket, phoneNonce: ByteArray = TvLinkProtocol.nonce()): Pair<LinkLines, TvLinkProtocol.Session> {
        val lines = LinkLines(s).apply { idleMs = 5_000 }
        val tvNonce = TvLinkProtocol.unb64(lines.read()!!.split(' ')[3])
        lines.write("LINK ${TvLinkProtocol.field("phone-1")} ${TvLinkProtocol.b64(phoneNonce)}")
        return lines to TvLinkProtocol.session(key, "tv-1", "phone-1", tvNonce, phoneNonce)
    }

    @Test fun aRecordedCommandIsRefusedOnAnotherConnectionAndATamperedOneToo() {
        val tv = (pair().first as TvLinkClient.PairResult.Paired).tv
        // Record a command sealed for one connection, then replay it on a new connection with the same phone nonce.
        val phoneNonce = TvLinkProtocol.nonce()
        val recorded = Socket(loopback, port).use { s ->
            val (lines, session) = link(tv.key, s, phoneNonce)
            val line = "CMD 0 ${session.seal(TvLinkProtocol.ToTv, 0, TvCommand.Ping.encode())}"
            lines.write(line)
            assertTrue(lines.read()!!.startsWith("OK "))
            // The same counter again on the same connection.
            lines.write(line)
            assertTrue(lines.read()!!.startsWith("NO "))
            line
        }
        Socket(loopback, port).use { s ->
            val (lines) = link(tv.key, s, phoneNonce)
            lines.write(recorded)
            assertTrue(lines.read()!!.startsWith("NO "))
        }
        assertEquals(1, received.size)
        Socket(loopback, port).use { s ->
            val (lines, session) = link(tv.key, s)
            // Sealed for the other direction (as a reply would be).
            lines.write("CMD 0 ${session.seal(TvLinkProtocol.ToPhone, 0, "ping")}")
            assertTrue(lines.read()!!.startsWith("NO "))
        }
        Socket(loopback, port).use { s ->
            val (lines, session) = link(tv.key, s)
            // One flipped character in the sealed text.
            val sealed = session.seal(TvLinkProtocol.ToTv, 0, "ping")
            lines.write("CMD 0 " + sealed.substring(0, 5) + (if (sealed[5] == 'A') 'B' else 'A') + sealed.substring(6))
            assertTrue(lines.read()!!.startsWith("NO "))
        }
        Socket(loopback, port).use { s ->
            // A counter that skips ahead.
            val (lines, session) = link(tv.key, s)
            lines.write("CMD 1 ${session.seal(TvLinkProtocol.ToTv, 1, "ping")}")
            assertTrue(lines.read()!!.startsWith("NO "))
        }
        assertEquals(1, received.size)
    }

    @Test fun twoConnectionsNeverShareAKeyAndIvAndAFakeTvReplayingAHelloGainsNothing() {
        val key = TvLinkProtocol.nonce(32)
        val tvNonce = TvLinkProtocol.nonce()
        // A fake TV replays the same HELLO nonce: the phone's fresh nonce still makes every key new.
        val seen = HashSet<String>()
        repeat(50) {
            val session = TvLinkProtocol.session(key, "tv-1", "phone-1", tvNonce, TvLinkProtocol.nonce())
            for (direction in listOf(TvLinkProtocol.ToTv, TvLinkProtocol.ToPhone)) {
                for (counter in 0L..3L) assertTrue(seen.add(TvLinkProtocol.b64(session.keyFor(direction)) + "/" + TvLinkProtocol.b64(TvLinkProtocol.iv(counter))))
            }
        }
        // Directions never share a key, and a replayed LINK (same phone nonce) under a fresh TV nonce is new too.
        val phoneNonce = TvLinkProtocol.nonce()
        val a = TvLinkProtocol.session(key, "tv-1", "phone-1", tvNonce, phoneNonce)
        val b = TvLinkProtocol.session(key, "tv-1", "phone-1", TvLinkProtocol.nonce(), phoneNonce)
        assertFalse(a.keyFor(TvLinkProtocol.ToTv).contentEquals(a.keyFor(TvLinkProtocol.ToPhone)))
        assertFalse(a.keyFor(TvLinkProtocol.ToTv).contentEquals(b.keyFor(TvLinkProtocol.ToTv)))
        // The same first command on two connections never repeats its ciphertext (what the forgery needed).
        val sealed = HashSet<String>()
        repeat(5) { sealed += TvLinkProtocol.session(key, "tv-1", "phone-1", TvLinkProtocol.nonce(), TvLinkProtocol.nonce()).seal(TvLinkProtocol.ToTv, 0, "search  0") }
        assertEquals(5, sealed.size)
        // Short nonces are refused.
        assertTrue(runCatching { TvLinkProtocol.session(key, "tv-1", "phone-1", ByteArray(8), phoneNonce) }.isFailure)
    }

    @Test fun aCommandCapturedOnOneConnectionOpensOnNoOther() {
        val key = TvLinkProtocol.nonce(32)
        val first = TvLinkProtocol.session(key, "tv-1", "phone-1", TvLinkProtocol.nonce(), TvLinkProtocol.nonce())
        val sealed = first.seal(TvLinkProtocol.ToTv, 0, "ping")
        assertEquals("ping", first.open(TvLinkProtocol.ToTv, 0, sealed))
        assertNull(first.open(TvLinkProtocol.ToPhone, 0, sealed))
        assertNull(first.open(TvLinkProtocol.ToTv, 1, sealed))
        repeat(10) {
            assertNull(TvLinkProtocol.session(key, "tv-1", "phone-1", TvLinkProtocol.nonce(), TvLinkProtocol.nonce()).open(TvLinkProtocol.ToTv, 0, sealed))
        }
        // The wrong pairing key.
        assertNull(TvLinkProtocol.session(TvLinkProtocol.nonce(32), "tv-1", "phone-1", TvLinkProtocol.nonce(), TvLinkProtocol.nonce()).open(TvLinkProtocol.ToTv, 0, sealed))
    }

    @Test fun anEndlessLineOrGarbageOnlyClosesThatConnection() {
        val tv = (pair().first as TvLinkClient.PairResult.Paired).tv
        // 64 KB with no newline: the TV closes the connection after 4096 bytes.
        Socket(loopback, port).use { s ->
            s.soTimeout = 5_000
            LinkLines(s).read()
            val closed = runCatching {
                val chunk = ByteArray(1024) { 'a'.code.toByte() }
                repeat(64) { s.getOutputStream().write(chunk) }
                s.getOutputStream().flush()
                s.getInputStream().read()
            }
            assertTrue(closed.isFailure || closed.getOrNull() == -1)
        }
        // Raw garbage, including bytes that are not text.
        Socket(loopback, port).use { s ->
            s.soTimeout = 5_000
            LinkLines(s).read()
            s.getOutputStream().write(ByteArray(3000) { (it * 31).toByte() } + "\n".toByteArray())
            assertEquals(-1, runCatching { s.getInputStream().read() }.getOrDefault(-1))
        }
        // The server still answers a paired phone.
        assertTrue(TvLinkClient("phone-1", "Pixel").send(loopback, port, tv, TvCommand.Ping).ok)
    }

    @Test fun aLineIsCappedAndADribblingConnectionMeetsItsDeadline() {
        java.net.ServerSocket(0, 1, loopback).use { listener ->
            Socket(loopback, listener.localPort).use { client ->
                listener.accept().use { peer ->
                    val lines = LinkLines(peer)
                    client.getOutputStream().write(ByteArray(LinkLines.MaxLine + 10) { 'x'.code.toByte() })
                    assertNull(lines.read())
                }
            }
            Socket(loopback, listener.localPort).use { client ->
                listener.accept().use { peer ->
                    val lines = LinkLines(peer).apply { deadline = System.currentTimeMillis() + 300 }
                    val started = System.currentTimeMillis()
                    // One byte at a time, never a newline: the absolute deadline ends it, not the gap between bytes.
                    val dribble = Thread { runCatching { repeat(20) { client.getOutputStream().write('y'.code); Thread.sleep(50) } } }
                    dribble.start()
                    assertNull(lines.read())
                    assertTrue(System.currentTimeMillis() - started < 900)
                    dribble.join()
                }
            }
        }
    }

    @Test fun connectionsAreCappedOverallAndPerAddress() {
        val tv = (pair().first as TvLinkClient.PairResult.Paired).tv
        // Six silent connections from one address: one is served (until its hello deadline), two wait for the
        // address, and the rest are closed at once, so one host never holds all four slots.
        val silent = (1..6).map { Socket(loopback, port).apply { soTimeout = 4_000 } }
        try {
            assertTrue(LinkLines(silent[0]).read()!!.startsWith("HELLO "))
            val refused = silent.drop(TvLinkServer.MaxPerAddress).map { s -> runCatching { s.getInputStream().read() }.getOrDefault(-1) }
            assertEquals(listOf(-1, -1, -1), refused)
            // While that host still holds its three, a phone on another address is served at once.
            val reply = Socket().use { s ->
                s.bind(java.net.InetSocketAddress(secondPhone, 0)); s.connect(java.net.InetSocketAddress(loopback, port), 2_000); s.soTimeout = 2_000
                LinkLines(s).read()
            }
            assertTrue(reply.toString(), reply!!.startsWith("HELLO "))
        } finally { silent.forEach { runCatching { it.close() } } }
        Thread.sleep(2_000)
        // Once they are gone the TV serves a paired phone again.
        assertTrue(TvLinkClient("phone-1", "Pixel").send(loopback, port, tv, TvCommand.Ping).ok)
    }

    @Test fun aFakeTvThatDribblesBytesCannotHoldThePhone() {
        java.net.ServerSocket(0, 4, loopback).use { listener ->
            val fake = Thread {
                runCatching {
                    listener.accept().use { s ->
                        // A valid-looking HELLO, then one byte every 200 ms and never a newline.
                        s.getOutputStream().write("HELLO ${TvLinkProtocol.field("tv-1")} ${TvLinkProtocol.field("TV")} ${TvLinkProtocol.b64(TvLinkProtocol.nonce())}\n".toByteArray())
                        repeat(100) { s.getOutputStream().write('x'.code); s.getOutputStream().flush(); Thread.sleep(200) }
                    }
                }
            }.apply { isDaemon = true; start() }
            val started = System.currentTimeMillis()
            val reply = TvLinkClient("phone-1", "Pixel", timeoutMs = 500).send(loopback, listener.localPort, LinkPeer("tv-1", "TV", ByteArray(32)), TvCommand.Ping)
            assertFalse(reply.ok)
            assertTrue("took ${System.currentTimeMillis() - started} ms", System.currentTimeMillis() - started < 5_000)
            fake.interrupt()
        }
    }

    @Test fun aPhoneCannotSmuggleASecondTitleOrOddCharactersIntoACommand() {
        fun play(id: String, video: String?) = "play ${TvLinkProtocol.field("movie")} ${TvLinkProtocol.field(id)} ${TvLinkProtocol.field(video.orEmpty())}"
        assertNull(TvCommand.decode(play("tt1|p|movie|tt2", null)))
        assertNull(TvCommand.decode(play("tt1", "tt1|x")))
        assertNull(TvCommand.decode(play("tt 1", null)))
        assertNull(TvCommand.decode(play("tt1\n", null)))
        assertNull(TvCommand.decode(play("tt1", "x".repeat(201))))
        assertNull(TvCommand.decode("open ${TvLinkProtocol.field("movie")} ${TvLinkProtocol.field("a|b")}"))
        assertEquals(TvCommand.Play("series", "tt1", "tt1:1:2"), TvCommand.decode(TvCommand.Play("series", "tt1", "tt1:1:2").encode()))
    }

    @Test fun commandsAndThePairedListRoundTripAndStayBounded() {
        listOf(TvCommand.Ping, TvCommand.Open("movie", "tt9"), TvCommand.Play("movie", "tt9", null),
            TvCommand.Search("the bear s2", done = true)).forEach { assertEquals(it, TvCommand.decode(it.encode())) }
        assertNull(TvCommand.decode("open ${TvLinkProtocol.field("channel")} ${TvLinkProtocol.field("x")}"))
        var list = emptyList<LinkPeer>()
        repeat(12) { list = LinkPeers.add(list, LinkPeer("p$it", "Phone $it", ByteArray(32) { b -> b.toByte() })) }
        assertEquals(LinkPeers.MaxPhones, list.size)
        assertEquals("p11", list.first().id)
        assertEquals(list.map { it.id }, LinkPeers.decode(LinkPeers.encode(list)).map { it.id })
        list = LinkPeers.add(list, LinkPeer("p5", "Phone 5", ByteArray(32)))
        assertEquals("p5", list.first().id); assertEquals(LinkPeers.MaxPhones, list.size)
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
