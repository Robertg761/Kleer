package app.kleer.core.account

import app.kleer.core.CoreFacade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Signs a device in and out of its Kleer account and keeps it in step. The core does the per-title library sync
 * itself (ADR 0002); this adds what the Stremio protocol can't: merging a Guest's data on first sign-in, per-addon
 * merging, the unsent-changes check before sign-out, TV sign-in and Stremio import.
 */
class AccountSync(private val core: CoreFacade, private val client: AccountClient = AccountClient(),
    private val deviceName: String = "Kleer") {
    private val lock = Mutex()

    val email get() = core.accountEmail

    private val mutableProfiles = MutableStateFlow(readCachedProfiles())
    /**
     * The account's profiles and the one in use, as last heard from the service (kept on the device, so "Who's
     * watching" can show at start before the network is up). Empty for a Guest.
     */
    val profiles: StateFlow<ProfileList> = mutableProfiles.asStateFlow()

    // ---- signing in ----

    /** Emails a sign-in code. A network call like the rest: never on the caller's (main) thread. */
    suspend fun requestCode(email: String) = io { client.requestCode(email) }

    /** Phone (or desktop) sign-in with the emailed code. */
    suspend fun signInWithCode(email: String, code: String) = io {
        val token = client.verifyCode(email, code)
        // A successful verification spends the code even if opening the Kleer session then fails.
        try { signIn(token) } catch (e: AccountException) {
            if (core.accountEmail.value != null) throw e
            throw AccountException.SignInIncomplete()
        }
    }

    /** Sign-in with a Supabase access token the caller already holds (tests, the desktop app). */
    internal suspend fun signInWithAccessToken(token: String) = io { signIn(token) }

    /** TV side: ask the service for a QR code, then [awaitTvApproval]. */
    suspend fun startTvSignIn(): TvSignInStart = io { client.startTvSignIn() }

    /** One poll; returns true once a phone approved and this device is signed in. */
    suspend fun pollTvSignIn(start: TvSignInStart): Boolean = io {
        val token = client.pollTvSignIn(start) ?: return@io false
        signIn(token)
        true
    }

    /** Phone side: approve the TV whose QR code was scanned. */
    suspend fun approveTv(code: String) = io {
        client.approveTvSignIn(core.authKey() ?: throw AccountException.Expired(), code.trim().uppercase())
    }

    /**
     * Opens a session, merges what this device has into the account (the newer side wins per title, addons per addon),
     * then lets the core pull the merged account.
     */
    private suspend fun signIn(token: String) = lock.withLock {
        val session = client.loginWithToken(token, deviceName)
        client.datastorePut(session.authKey, core.syncableLibrary())
        val changes = core.pendingAddonChanges(all = true)
        val addons = client.syncAddons(session.authKey, changes)
        if (!core.authenticate(session.authKey)) throw AccountException.Service()
        core.applyAccountAddons(addons, changes)
        core.syncLibraryWithAccount()
        // A fresh sign-in always starts on the main profile; the app then asks who's watching if there are others.
        runCatching { remember(client.profiles(session.authKey)) }
    }

    // ---- staying in step ----

    /** App start, return to the foreground, network back, player closed. Quietly does nothing for a Guest. */
    suspend fun syncNow() = io {
        lock.withLock {
            val authKey = core.authKey() ?: return@withLock
            core.syncLibraryWithAccount()
            // Profiles added, renamed or removed on another device.
            try { remember(client.profiles(authKey)) } catch (_: AccountException) { }
            val changes = core.pendingAddonChanges(all = false)
            try {
                core.applyAccountAddons(client.syncAddons(authKey, changes), changes)
            } catch (_: AccountException.Expired) {
                // The session was signed out elsewhere; the core signs the device out on its next pull.
            }
        }
    }

    // ---- signing out ----

    sealed interface SignOutResult {
        data object SignedOut : SignOutResult
        /** Some of this device's changes haven't reached the account; [titles] counts titles, [addons] addon changes. */
        data class Unsent(val titles: Int, val addons: Boolean) : SignOutResult
    }

    suspend fun signOut(force: Boolean): SignOutResult = io {
        lock.withLock {
            val authKey = core.authKey()
            if (!force && authKey != null) {
                val unsent = try {
                    client.unsentLibraryIds(authKey, core.libraryMtimes()).size
                } catch (_: AccountException) {
                    // Offline, or the service not answering: what is unsent is unknown, which must not make signing
                    // out impossible. The viewer is told and can sign out anyway.
                    -1
                }
                val addons = core.hasUnsentAddonChanges()
                if (unsent != 0 || addons) return@withLock SignOutResult.Unsent(unsent.coerceAtLeast(0), addons)
            }
            core.signOutToGuest()
            remember(ProfileList(emptyList(), null))
            SignOutResult.SignedOut
        }
    }

    // ---- profiles ----

    /** Fresh profile list from the service. */
    suspend fun refreshProfiles(): ProfileList = io {
        lock.withLock { remember(client.profiles(core.authKey() ?: throw AccountException.Expired())) }
    }

    /** Adds a profile ([id] null) or renames and recolours one. */
    suspend fun saveProfile(id: String?, name: String, color: Int): ProfileList = io {
        lock.withLock { remember(client.saveProfile(core.authKey() ?: throw AccountException.Expired(), id, name.trim(), color)) }
    }

    /** Deletes another profile with its watch history. The profile in use can't be deleted. */
    suspend fun removeProfile(id: String): ProfileList = io {
        lock.withLock { remember(client.removeProfile(core.authKey() ?: throw AccountException.Expired(), id)) }
    }

    /**
     * Makes this device watch as another profile. Everything the current profile has on the device is sent first (a
     * failure stops here, so nothing is lost), then the core signs in with a session for the new profile, which
     * replaces the device's progress, Watched marks and Library with that profile's. Addons stay as they are: they
     * belong to the account. The old session is ended only once the new one is in place.
     */
    suspend fun switchProfile(id: String) = io {
        lock.withLock {
            val old = core.authKey() ?: throw AccountException.Expired()
            if (mutableProfiles.value.current == id) return@withLock
            client.datastorePut(old, core.syncableLibrary())
            val changes = core.pendingAddonChanges(all = false)
            core.applyAccountAddons(client.syncAddons(old, changes), changes)
            val next = client.switchProfile(old, id, deviceName)
            if (!core.authenticate(next)) {
                runCatching { client.logout(next) }
                throw AccountException.Service()
            }
            // From here the device watches as [id], whatever fails next. A lost connection must not leave the app
            // saying the old profile is in use (and refusing to switch back to it as "already chosen"); the account's
            // addons come again with the next sync.
            val known = mutableProfiles.value
            remember(known.copy(current = id))
            runCatching { core.applyAccountAddons(client.syncAddons(next, emptyList()), emptyList()) }
            runCatching { client.logout(old) }
            runCatching { client.profiles(next) }.getOrNull()?.let(::remember)
        }
    }

    private fun remember(list: ProfileList): ProfileList {
        mutableProfiles.value = list
        core.storeText(PROFILES_KEY, if (list.profiles.isEmpty()) null else JsonObject(mapOf(
            "current" to JsonPrimitive(list.current),
            "profiles" to JsonArray(list.profiles.map { p -> JsonObject(mapOf("id" to JsonPrimitive(p.id),
                "name" to JsonPrimitive(p.name), "color" to JsonPrimitive(p.color), "main" to JsonPrimitive(p.main))) }),
        )).toString())
        return list
    }

    private fun readCachedProfiles(): ProfileList {
        if (core.authKey() == null) return ProfileList(emptyList(), null)
        val stored = core.storedText(PROFILES_KEY) ?: return ProfileList(emptyList(), null)
        return runCatching {
            val root = Json.parseToJsonElement(stored).jsonObject
            ProfileList(root["profiles"]!!.jsonArray.map { it.jsonObject }.map { p ->
                KleerProfile(p["id"]!!.jsonPrimitive.content, p["name"]!!.jsonPrimitive.content,
                    p["color"]?.jsonPrimitive?.intOrNull ?: 0, p["main"]?.jsonPrimitive?.booleanOrNull ?: false)
            }, root["current"]?.jsonPrimitive?.contentOrNull)
        }.getOrElse { ProfileList(emptyList(), null) }
    }

    // ---- Stremio import ----

    /** One-time copy of a Stremio library and addons into this account. Returns (titles, addons) brought over. */
    suspend fun importFromStremio(email: String, password: String): Pair<Int, Int> = io {
        val authKey = core.authKey() ?: throw AccountException.Expired()
        val counts = client.importFromStremio(authKey, client.stremioKey(email, password))
        lock.withLock {
            core.syncLibraryWithAccount()
            val changes = core.pendingAddonChanges(all = false)
            core.applyAccountAddons(client.syncAddons(authKey, changes), changes)
        }
        counts
    }

    private companion object {
        const val PROFILES_KEY = "kleer_profiles"
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
}
