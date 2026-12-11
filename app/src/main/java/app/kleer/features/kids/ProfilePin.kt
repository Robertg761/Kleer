package app.kleer.features.kids

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * A profile's 4-digit PIN, kept only as a salted, slow hash (PBKDF2-HMAC-SHA256).
 *
 * A PIN is NOT strong security: it is checked on the device, 10,000 combinations can be tried by anyone who can read
 * the app's storage, and a determined person with the device in hand can get past it. It keeps one person's list
 * private from another in the same household and keeps children in their profile; nothing more. Never log a PIN or
 * its hash.
 */
internal object ProfilePin {
    const val Length = 4
    private const val Iterations = 20_000
    private const val Version = "p1"

    fun isWellFormed(pin: String): Boolean = pin.length == Length && pin.all { it in '0'..'9' }

    /** "p1$iterations$salt$hash" (Base64). A fresh random salt each time, so equal PINs never look alike. */
    fun hash(pin: String, salt: ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }, iterations: Int = Iterations): String {
        require(isWellFormed(pin)) { "A PIN is $Length digits" }
        val b64 = Base64.getEncoder().withoutPadding()
        return "$Version$$iterations$${b64.encodeToString(salt)}$${b64.encodeToString(derive(pin, salt, iterations))}"
    }

    /** Whether [pin] is the one [stored] was made from. False for anything malformed (never throws). */
    fun verify(pin: String, stored: String?): Boolean {
        if (stored == null || !isWellFormed(pin)) return false
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != Version) return false
        val iterations = parts[1].toIntOrNull()?.takeIf { it in 1..1_000_000 } ?: return false
        return runCatching {
            val dec = Base64.getDecoder()
            MessageDigest.isEqual(derive(pin, dec.decode(parts[2]), iterations), dec.decode(parts[3]))
        }.getOrDefault(false)
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }
}

/** What a PIN entry came to. */
internal sealed interface PinResult {
    data object Right : PinResult
    data class Wrong(val triesLeft: Int) : PinResult
    /** Too many wrong tries: nothing is checked until [untilMs]. */
    data class Locked(val untilMs: Long) : PinResult
}

/** Where [PinAttempts] keeps its counts. The app keeps them in settings, so closing Kleer does not clear a lock. */
internal interface PinAttemptStore {
    /** Wrong tries since the last lock, locks in a row (since the last right PIN), and the lock's end (0: none). */
    data class Counts(val wrong: Int = 0, val locks: Int = 0, val lockedUntil: Long = 0)
    fun read(profile: String): Counts
    fun write(profile: String, counts: Counts)

    class InMemory : PinAttemptStore {
        private val map = HashMap<String, Counts>()
        override fun read(profile: String) = map[profile] ?: Counts()
        override fun write(profile: String, counts: Counts) { if (counts == Counts()) map.remove(profile) else map[profile] = counts }
    }
}

/**
 * Wrong tries per profile: after [MaxTries] wrong PINs in a row, no PIN is checked for [LockMs], and each lock after
 * that (no right PIN between) lasts twice as long, up to [MaxLockMs]. The counts are kept in [store] (settings in the
 * app), so closing and reopening Kleer neither clears a lock nor gives fresh tries: guessing a 4-digit PIN takes
 * months, not an evening.
 */
internal class PinAttempts(private val store: PinAttemptStore = PinAttemptStore.InMemory(),
    private val clock: () -> Long = System::currentTimeMillis) {

    @Synchronized fun lockedUntil(profile: String): Long? = store.read(profile).lockedUntil.takeIf { it > clock() }

    /** Checks [pin] with [verify] unless the profile is locked, and counts the result. */
    @Synchronized fun attempt(profile: String, verify: () -> Boolean): PinResult {
        val counts = store.read(profile)
        if (counts.lockedUntil > clock()) return PinResult.Locked(counts.lockedUntil)
        if (verify()) { store.write(profile, PinAttemptStore.Counts()); return PinResult.Right }
        val wrong = counts.wrong + 1
        if (wrong >= MaxTries) {
            val locks = counts.locks + 1
            val until = clock() + lockMs(locks)
            store.write(profile, PinAttemptStore.Counts(0, locks, until))
            return PinResult.Locked(until)
        }
        store.write(profile, counts.copy(wrong = wrong))
        return PinResult.Wrong(MaxTries - wrong)
    }

    companion object {
        const val MaxTries = 5
        const val LockMs = 30_000L
        const val MaxLockMs = 60 * 60_000L
        /** The [locks]th lock in a row: 30 s, 1 min, 2 min, 4 min… at most an hour. */
        fun lockMs(locks: Int): Long = if (locks >= 8) MaxLockMs else minOf(MaxLockMs, LockMs shl (locks - 1).coerceAtLeast(0))
    }
}

/** The words shown for a [PinResult] that is not [PinResult.Right]. */
internal fun pinMessage(result: PinResult, now: Long): String = when (result) {
    PinResult.Right -> ""
    is PinResult.Wrong -> if (result.triesLeft == 1) "Wrong PIN. 1 try left." else "Wrong PIN. ${result.triesLeft} tries left."
    is PinResult.Locked -> "Too many wrong tries. Try again in ${((result.untilMs - now + 999) / 1000).coerceAtLeast(1)} seconds."
}
