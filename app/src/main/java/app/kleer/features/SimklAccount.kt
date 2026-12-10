package app.kleer.features

import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A profile's Simkl grant, kept in [SecretStore]. Never logged, never synced through the Kleer account. */
internal data class SimklGrant(val access: String, val refresh: String?, val expiresAt: Long, val name: String?) {
    override fun toString() = "SimklGrant([private])"
    fun encode(): String = buildJsonObject {
        put("a", access); refresh?.let { put("r", it) }; put("e", expiresAt); name?.let { put("n", it) }
    }.toString()
    companion object {
        fun decode(text: String?): SimklGrant? {
            val json = text?.let(SimklApi::parse) ?: return null
            val access = (json["a"] as? JsonPrimitive)?.contentOrNull ?: return null
            return SimklGrant(access, (json["r"] as? JsonPrimitive)?.contentOrNull, (json["e"] as? JsonPrimitive)?.longOrNull ?: 0,
                (json["n"] as? JsonPrimitive)?.contentOrNull)
        }
    }
}

/** What the Settings card shows for the profile. */
internal sealed class SimklStatus {
    data object NoClientId : SimklStatus()
    data object NotConnected : SimklStatus()
    /** Asking Simkl for a code. */
    data object Starting : SimklStatus()
    data class ShowingCode(val userCode: String, val address: String, val completeAddress: String, val expiresAt: Long) : SimklStatus()
    data class Connected(val name: String?) : SimklStatus()
    /** Simkl no longer accepts the token (401, revoked): "Connect again". */
    data object SignedOut : SimklStatus()
    data class Problem(val message: String) : SimklStatus()
}

/**
 * The device sign-in (RFC 8628 on Simkl's AUTH V2): ask for a code, show it, poll every `interval` seconds (5 more
 * after `slow_down`) until approved, expired, or [deadlineMs] passes. Simkl sends no "denied", so the deadline is
 * what ends a refusal. Cancelling the coroutine is "Cancel".
 */
internal class SimklDeviceSignIn(private val api: SimklApi, private val now: () -> Long,
    private val sleep: suspend (Long) -> Unit, private val deadlineMs: Long = 10 * 60_000L) {

    sealed class Result {
        data class Approved(val grant: SimklGrant) : Result()
        data object Expired : Result()
        data object BadClient : Result()
        data class Failed(val message: String) : Result()
    }

    suspend fun run(show: (SimklStatus.ShowingCode) -> Unit): Result {
        val code = when (val answer = runCatching { api.deviceCode() }.getOrElse { if (it is CancellationException) throw it; return Result.Failed(OFFLINE) }) {
            is DeviceCodeAnswer.Code -> answer
            DeviceCodeAnswer.BadClient -> return Result.BadClient
            is DeviceCodeAnswer.Failed -> return Result.Failed("Simkl did not answer. Try again in a minute.")
        }
        val started = now()
        val ends = started + minOf(code.expiresInSeconds * 1000, deadlineMs)
        show(SimklStatus.ShowingCode(code.userCode, code.verificationUri, code.completeUri, ends))
        var interval = code.intervalSeconds * 1000
        while (true) {
            sleep(interval)
            if (now() >= ends) return Result.Expired
            when (val answer = runCatching { api.pollToken(code.deviceCode) }.getOrElse { if (it is CancellationException) throw it; null }) {
                null, TokenAnswer.Pending, TokenAnswer.Failed -> Unit   // offline for a moment: keep polling until the deadline
                TokenAnswer.SlowDown -> interval += 5_000
                TokenAnswer.Expired, TokenAnswer.Rejected -> return Result.Expired
                TokenAnswer.BadClient -> return Result.BadClient
                is TokenAnswer.Tokens -> {
                    val name = runCatching { (api.userName(answer.access) as? Answer.Ok)?.value }.getOrElse { if (it is CancellationException) throw it; null }
                    return Result.Approved(SimklGrant(answer.access, answer.refresh, now() + answer.expiresInSeconds * 1000, name))
                }
            }
        }
    }

    companion object { const val OFFLINE = "Can't reach Simkl. Check the connection and try again." }
}

/**
 * Each profile's Simkl connection (keys per profile id; a Guest connects too), and the client id: pasted on the device
 * (kept in [SecretStore]) or built in from `kleer.simklClientId`. All reads go through [SecretStore], off the main thread.
 */
internal class SimklAccounts(private val secrets: SecretStore, private val builtInClientId: String = SimklBuildValues.clientId,
    private val transport: SimklTransport = SimklTransport.Default, private val now: () -> Long = System::currentTimeMillis) {

    private val statuses = HashMap<String, MutableStateFlow<SimklStatus>>()
    private val refreshLock = Mutex()
    /** Bumped when the client id or any profile's grant changes, so the sender and the watchlist look again. */
    val changes = MutableStateFlow(0)

    fun status(profile: String): StateFlow<SimklStatus> = synchronized(statuses) {
        statuses.getOrPut(profile) { MutableStateFlow(SimklStatus.NotConnected) }
    }
    internal fun setStatus(profile: String, status: SimklStatus) { (status(profile) as MutableStateFlow).value = status }

    suspend fun clientId(): String? = (secrets.get(CLIENT_ID_SECRET) ?: builtInClientId).trim().takeIf { it.isNotEmpty() }
    suspend fun setClientId(value: String?) {
        secrets.set(CLIENT_ID_SECRET, value?.trim()?.takeIf { it.isNotEmpty() })
        changes.value++
    }
    suspend fun api(): SimklApi? = clientId()?.let { SimklApi(it, transport) }

    suspend fun grant(profile: String): SimklGrant? = SimklGrant.decode(secrets.get(grantName(profile)))
    /** [notify] false: the same connection with a fresh token (a refresh), which must not restart the sender or the watchlist. */
    suspend fun save(profile: String, grant: SimklGrant?, notify: Boolean = true) {
        secrets.set(grantName(profile), grant?.encode())
        if (notify) changes.value++
    }

    /** Reads what the card should show now. */
    suspend fun refreshStatus(profile: String) {
        val current = status(profile).value
        if (current is SimklStatus.ShowingCode || current == SimklStatus.Starting) return
        setStatus(profile, when {
            clientId() == null -> SimklStatus.NoClientId
            current == SimklStatus.SignedOut -> SimklStatus.SignedOut
            else -> grant(profile)?.let { SimklStatus.Connected(it.name) } ?: SimklStatus.NotConnected
        })
    }

    /** A usable access token for [profile], refreshed when it is about to expire; null when not connected. */
    suspend fun token(profile: String): String? = refreshLock.withLock {
        val grant = grant(profile) ?: return null
        if (grant.expiresAt - now() > 60 * 60_000L || grant.refresh == null) return grant.access
        val api = api() ?: return null
        when (val answer = api.refresh(grant.refresh)) {
            is TokenAnswer.Tokens -> grant.copy(access = answer.access, refresh = answer.refresh ?: grant.refresh,
                expiresAt = now() + answer.expiresInSeconds * 1000).also { save(profile, it, notify = false) }.access
            TokenAnswer.Rejected, TokenAnswer.Expired, TokenAnswer.BadClient -> { signedOut(profile); null }
            else -> grant.access   // offline: try the old one, a 401 will tell
        }
    }

    /** A sign-in stopped before it ended (its page closed): back to what the card showed before, never a dead code. */
    fun abandonSignIn(profile: String) {
        val now = status(profile).value
        if (now is SimklStatus.ShowingCode || now == SimklStatus.Starting) setStatus(profile, SimklStatus.NotConnected)
    }

    /** Simkl answered 401: forget the grant and offer "Connect again". */
    suspend fun signedOut(profile: String) {
        save(profile, null)
        setStatus(profile, SimklStatus.SignedOut)
    }

    suspend fun disconnect(profile: String) {
        // Under the refresh lock: a refresh running now would otherwise save its new token after this and reconnect.
        val grant = refreshLock.withLock { grant(profile).also { save(profile, null) } }
        setStatus(profile, if (clientId() == null) SimklStatus.NoClientId else SimklStatus.NotConnected)
        grant?.let { g -> api()?.revoke(g.refresh ?: g.access) }
    }

    companion object {
        const val CLIENT_ID_SECRET = "simkl-client-id"
        /** Secret names allow 60 characters: a profile id is hashed into a fixed-length name. */
        fun grantName(profile: String): String = "simkl-grant-" + hash(profile)
        fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .take(10).joinToString("") { "%02x".format(it) }
    }
}

internal object SimklRuntime {
    @Volatile private var instance: SimklAccounts? = null
    fun get(secrets: SecretStore): SimklAccounts = instance ?: synchronized(this) { instance ?: SimklAccounts(secrets).also { instance = it } }
    fun installForTests(accounts: SimklAccounts?) { instance = accounts }
}
