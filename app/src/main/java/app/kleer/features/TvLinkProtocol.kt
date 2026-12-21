package app.kleer.features

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * "Play on TV": the phone-to-TV protocol on the home network, as pure code (no Android).
 *
 * Every connection starts with the TV's line `HELLO <tvId> <tvName> <tvNonce>` (16 fresh random bytes).
 *
 * Pairing (numeric comparison with a commitment, as Bluetooth's):
 * 1. phone: `PAIR <phoneId> <phoneName> <commit>` where commit = SHA-256(phonePub ‖ phoneNonce)
 * 2. TV:    `KEY <tvPub> <tvNonce>`
 * 3. phone: `OPEN <phonePub> <phoneNonce>`; the TV checks the commitment.
 * Both sides do ECDH (P-256) and HKDF-SHA256 over the transcript into a 32-byte key and a 6-digit code. The phone
 * shows the code, the TV shows the code; the viewer presses OK on the TV when they match. A machine in the middle has
 * to commit to its keys before it sees the TV's nonce, so it cannot steer both codes to match (1 in a million a try,
 * and the TV allows few tries). 4. TV: `PAIRED <sealed "ok">` once OK is pressed, or `NO <reason>`.
 *
 * Commands: the phone sends `LINK <phoneId> <phoneNonce>` (16 fresh random bytes); both sides derive this
 * connection's two keys ([session]). Then `CMD <counter> <sealed>`, AES-256-GCM, the counter as the IV, counting
 * 0, 1, 2… exactly. The TV answers `OK <sealed reply>` (to-phone key, same counter) or `NO <reason>`, and closes the
 * connection on anything wrong. The pairing's `PAIRED` proof is sealed the same way, with the pairing's new key and
 * the connection's two nonces, counter 0.
 */
internal object TvLinkProtocol {
    const val ServiceType = "_kleer._tcp."
    const val CodeDigits = 6
    private val random = SecureRandom()

    fun nonce(size: Int = 16) = ByteArray(size).also(random::nextBytes)
    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun unb64(text: String): ByteArray = Base64.getUrlDecoder().decode(text)
    /** A field on a line: no spaces, no line breaks. */
    fun field(text: String) = b64(text.toByteArray(Charsets.UTF_8))
    fun unfield(text: String) = String(unb64(text), Charsets.UTF_8)

    fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }.generateKeyPair()
    fun publicKey(encoded: ByteArray): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))

    fun commit(phonePub: ByteArray, phoneNonce: ByteArray): ByteArray = sha256(phonePub + phoneNonce)

    /** What both sides agree on after pairing: the key and the code shown to the viewer. */
    class Agreement(val key: ByteArray, val code: String) {
        override fun toString() = "Agreement([private])"
    }

    fun agree(own: KeyPair, otherPub: ByteArray, phoneId: String, tvId: String, phonePub: ByteArray, tvPub: ByteArray,
        phoneNonce: ByteArray, tvNonce: ByteArray): Agreement {
        val secret = KeyAgreement.getInstance("ECDH").run { init(own.private); doPhase(publicKey(otherPub), true); generateSecret() }
        val transcript = sha256("kleer-link-1".toByteArray() + lp(phoneId.toByteArray()) + lp(tvId.toByteArray()) +
            lp(phonePub) + lp(tvPub) + lp(phoneNonce) + lp(tvNonce))
        val prk = hmac(transcript, secret)
        val key = expand(prk, "kleer-link key", 32)
        val codeBytes = expand(prk, "kleer-link code", 8)
        val number = codeBytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) } and Long.MAX_VALUE
        val code = (number % 1_000_000).toString().padStart(CodeDigits, '0')
        secret.fill(0)
        return Agreement(key, code)
    }

    /** HKDF-Expand (RFC 5869) with SHA-256. */
    fun expand(prk: ByteArray, info: String, length: Int): ByteArray = expand(prk, info.toByteArray(), length)
    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var previous = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            previous = hmac(prk, previous + info + byteArrayOf(counter++.toByte()))
            out.write(previous)
        }
        return out.toByteArray().copyOf(length)
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    private fun lp(bytes: ByteArray) = byteArrayOf((bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes

    const val ToTv: Byte = 1
    const val ToPhone: Byte = 2

    /**
     * The keys of one connection, one per direction: HKDF-SHA256 with the pairing key as input, the ids and BOTH
     * connection nonces (the TV's from `HELLO`, the phone's from `LINK`) as salt, and the direction and both nonces
     * again in the info. Each side's fresh nonce alone makes the keys new, so neither a replayed `HELLO` (a fake TV)
     * nor a replayed `LINK` (a recorded phone) ever brings back a key that was used before. Within a connection each
     * direction counts from 0, and the counter is the GCM IV: a (key, IV) pair is never used twice.
     */
    class Session(private val toTv: ByteArray, private val toPhone: ByteArray) {
        private fun key(direction: Byte) = if (direction == ToTv) toTv else toPhone
        fun seal(direction: Byte, counter: Long, text: String): String = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key(direction), "AES"), GCMParameterSpec(128, iv(counter)))
            updateAAD(byteArrayOf(direction))
            b64(doFinal(text.toByteArray(Charsets.UTF_8)))
        }
        /** Null when the message was not sealed with this connection's key for [direction] and [counter]. */
        fun open(direction: Byte, counter: Long, sealed: String): String? = runCatching {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key(direction), "AES"), GCMParameterSpec(128, iv(counter)))
                updateAAD(byteArrayOf(direction))
                String(doFinal(unb64(sealed)), Charsets.UTF_8)
            }
        }.getOrNull()
        /** For tests: the key one direction uses (never logged). */
        internal fun keyFor(direction: Byte) = key(direction).copyOf()
        override fun toString() = "Session([private])"
    }

    fun session(pairingKey: ByteArray, tvId: String, phoneId: String, tvNonce: ByteArray, phoneNonce: ByteArray): Session {
        require(tvNonce.size >= 16 && phoneNonce.size >= 16)
        val salt = sha256("kleer-link-2 connection".toByteArray() + lp(tvId.toByteArray()) + lp(phoneId.toByteArray()) + lp(tvNonce) + lp(phoneNonce))
        val prk = hmac(salt, pairingKey)
        fun info(direction: Byte) = "kleer-link-2 direction".toByteArray() + byteArrayOf(direction) + lp(tvNonce) + lp(phoneNonce)
        return Session(expand(prk, info(ToTv), 32), expand(prk, info(ToPhone), 32))
    }

    /** The IV: 4 zero bytes and the counter (big-endian); unique because each direction of each connection has its own key. */
    fun iv(counter: Long) = ByteArray(12).also { iv -> for (i in 0 until 8) iv[4 + i] = (counter shr (56 - 8 * i)).toByte() }
}

/** What a phone asks of the TV. */
internal sealed interface TvCommand {
    data object Ping : TvCommand
    data class Open(val type: String, val id: String) : TvCommand
    data class Play(val type: String, val id: String, val videoId: String?, val position: Long? = null) : TvCommand
    enum class Control : TvCommand { Pause, Resume, Backward, Forward, Captions, Restart, Transfer }
    data class Type(val text: String) : TvCommand
    /** [done]: Enter was pressed on the phone; the TV stays on its results with focus on the first. */
    data class Search(val text: String, val done: Boolean) : TvCommand

    fun encode(): String = when (this) {
        Ping -> "ping"
        is Open -> "open ${TvLinkProtocol.field(type)} ${TvLinkProtocol.field(id)}"
        is Control -> "control $name"
        is Type -> "type ${TvLinkProtocol.field(text)}"
        is Play -> {
            val ids = "${TvLinkProtocol.field(type)} ${TvLinkProtocol.field(id)} ${TvLinkProtocol.field(videoId.orEmpty())}"
            if (position == null) "play $ids" else "resume $ids $position"
        }
        is Search -> "search ${TvLinkProtocol.field(text)} ${if (done) 1 else 0}"
    }

    companion object {
        fun decode(line: String): TvCommand? = runCatching {
            val p = line.split(' ')
            when (p[0]) {
                "ping" -> Ping
                "open" -> Open(TvLinkProtocol.unfield(p[1]), TvLinkProtocol.unfield(p[2]))
                "control" -> Control.valueOf(p[1])
                "type" -> Type(TvLinkProtocol.unfield(p[1]).take(500).filterNot { it.isISOControl() })
                "play", "resume" -> {
                    val resume = p[0] == "resume"
                    require(p.size == if (resume) 5 else 4)
                    val at = if (resume) p[4].toLong().also { require(it in 0..604800000L) } else null
                    Play(TvLinkProtocol.unfield(p[1]), TvLinkProtocol.unfield(p[2]), TvLinkProtocol.unfield(p[3]).ifEmpty { null }, at)
                }
                "search" -> Search(TvLinkProtocol.unfield(p[1]).take(200), p[2] == "1")
                else -> null
            }
        }.getOrNull()?.takeIf { it !is Open || it.type in Types && plainId(it.id) }
            ?.takeIf { it !is Play || it.type in Types && plainId(it.id) && (it.videoId == null || plainId(it.videoId)) }

        private val Types = setOf("movie", "series")
        /**
         * An id the TV passes on: 1-200 characters with no separator (`|`, used inside the TV's own request), no
         * whitespace and no control characters, so a phone can never smuggle a second title into a request.
         */
        private fun plainId(id: String) = id.length in 1..200 && id.none { it == '|' || it.isWhitespace() || it.isISOControl() }
    }
}

/** A phone the TV trusts, or a TV the phone trusts. */
internal data class LinkPeer(val id: String, val name: String, val key: ByteArray) {
    override fun toString() = "LinkPeer($id, $name, [private])"
    fun encode() = "${TvLinkProtocol.field(id)} ${TvLinkProtocol.field(name)} ${TvLinkProtocol.b64(key)}"
    companion object {
        fun decode(line: String): LinkPeer? = runCatching {
            val p = line.split(' ')
            LinkPeer(TvLinkProtocol.unfield(p[0]), TvLinkProtocol.unfield(p[1]), TvLinkProtocol.unb64(p[2])).takeIf { it.key.size == 32 }
        }.getOrNull()
    }
}

/** The paired list as one secret: newest first, at most [max] (the oldest is forgotten). */
internal object LinkPeers {
    const val MaxPhones = 8
    fun encode(peers: List<LinkPeer>) = peers.joinToString("\n") { it.encode() }
    fun decode(text: String?): List<LinkPeer> = text.orEmpty().lines().filter { it.isNotBlank() }.mapNotNull(LinkPeer::decode)
    fun add(peers: List<LinkPeer>, peer: LinkPeer, max: Int = MaxPhones) = (listOf(peer) + peers.filter { it.id != peer.id }).take(max)
}

/**
 * One line in, one line out, over a socket. A line longer than [MaxLine] bytes closes the connection; so does the
 * [deadline] (an absolute time for the whole wait, [clock] based) or [idleMs] without a byte. Bytes are read one by
 * one from a buffer, so nothing a peer sends can grow memory.
 */
internal class LinkLines(val socket: Socket, private val clock: () -> Long = System::currentTimeMillis) {
    companion object { const val MaxLine = 4096 }
    private val input = BufferedInputStream(socket.getInputStream(), 1024)
    private val out: OutputStream = socket.getOutputStream()
    /** No byte is read past this time (millis); Long.MAX_VALUE for none. */
    @Volatile var deadline: Long = Long.MAX_VALUE
    /** The longest gap between two bytes. */
    @Volatile var idleMs: Int = 20_000

    /** The next line, or null at the end, on a line too long, at the deadline or after [idleMs] of silence. */
    fun read(): String? = try { readBounded() } catch (_: java.io.IOException) { null }

    private fun readBounded(): String? {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val left = deadline - clock()
            if (left <= 0) return null
            socket.soTimeout = minOf(idleMs.toLong(), left).toInt().coerceAtLeast(1)
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            if (buffer.size() >= MaxLine) return null
            buffer.write(b)
        }
        return buffer.toString(Charsets.UTF_8.name()).removeSuffix("\r")
    }
    fun write(line: String) { out.write((line + "\n").toByteArray(Charsets.UTF_8)); out.flush() }
}
