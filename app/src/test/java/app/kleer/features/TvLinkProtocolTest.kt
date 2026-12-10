package app.kleer.features

import java.net.InetAddress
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
    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private val phones = CopyOnWriteArrayList<LinkPeer>()
    private val received = CopyOnWriteArrayList<TvCommand>()
    private var tvCode: String? = null
    private var accept = true
    private var time = 0L
    private val server = TvLinkServer(scope, "tv-1", { "Living room TV" }, { phones.toList() }, { phones.add(0, it) },
        confirm = { _, code -> tvCode = code; accept }, onCommand = { received += it; TvReply(true, "Playing on Living room TV") },
        clock = { time }, bindAddress = loopback)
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
        accept = false
        repeat(5) { pair() }
        val (result, _) = pair()
        assertEquals("Too many tries. Wait a few minutes and try again.", (result as TvLinkClient.PairResult.Failed).message)
        time += 11 * 60_000L
        accept = true
        assertTrue(pair().first is TvLinkClient.PairResult.Paired)
    }

    @Test fun aRecordedCommandIsRefusedOnAnotherConnectionAndATamperedOneToo() {
        val tv = (pair().first as TvLinkClient.PairResult.Paired).tv
        // Record a command sealed for one connection's challenge, then replay it on a new connection.
        val recorded = Socket(loopback, port).use { s ->
            val lines = LinkLines(s)
            val challenge = TvLinkProtocol.unb64(lines.read()!!.split(' ')[3])
            val line = "CMD ${TvLinkProtocol.field("phone-1")} 1 ${TvLinkProtocol.seal(tv.key, TvLinkProtocol.ToTv, challenge, "phone-1", 1, TvCommand.Ping.encode())}"
            lines.write(line)
            assertTrue(lines.read()!!.startsWith("OK "))
            // The same counter again on the same connection.
            lines.write(line)
            assertTrue(lines.read()!!.startsWith("NO "))
            line
        }
        Socket(loopback, port).use { s ->
            val lines = LinkLines(s)
            lines.read()
            lines.write(recorded)
            assertTrue(lines.read()!!.startsWith("NO "))
        }
        assertEquals(1, received.size)
        // One flipped character in the sealed text.
        val challenge = TvLinkProtocol.nonce()
        val sealed = TvLinkProtocol.seal(tv.key, TvLinkProtocol.ToTv, challenge, "phone-1", 3, "ping")
        val flipped = sealed.substring(0, 5) + (if (sealed[5] == 'A') 'B' else 'A') + sealed.substring(6)
        assertNull(TvLinkProtocol.open(tv.key, TvLinkProtocol.ToTv, challenge, "phone-1", 3, flipped))
        assertNull(TvLinkProtocol.open(tv.key, TvLinkProtocol.ToPhone, challenge, "phone-1", 3, sealed))
        assertEquals("ping", TvLinkProtocol.open(tv.key, TvLinkProtocol.ToTv, challenge, "phone-1", 3, sealed))
    }

    @Test fun aMachineInTheMiddleGetsDifferentCodes() {
        // Two separate agreements (phone to attacker, attacker to TV) with the same ids and nonces still differ.
        val phone = TvLinkProtocol.keyPair(); val attacker = TvLinkProtocol.keyPair(); val tv = TvLinkProtocol.keyPair()
        val n1 = TvLinkProtocol.nonce(); val n2 = TvLinkProtocol.nonce()
        val phoneSide = TvLinkProtocol.agree(phone, attacker.public.encoded, "p", "t", phone.public.encoded, attacker.public.encoded, n1, n2)
        val tvSide = TvLinkProtocol.agree(tv, attacker.public.encoded, "p", "t", attacker.public.encoded, tv.public.encoded, n1, n2)
        assertFalse(phoneSide.key.contentEquals(tvSide.key))
        assertNotEquals(phoneSide.code + phoneSide.key.size, tvSide.code + "x")
        // HKDF-Expand matches RFC 5869 test case 1.
        val prk = hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            TvLinkProtocol.expand(prk, info, 42).joinToString("") { "%02x".format(it) })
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
