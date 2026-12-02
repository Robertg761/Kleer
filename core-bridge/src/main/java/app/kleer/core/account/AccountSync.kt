package app.kleer.core.account

import app.kleer.core.CoreFacade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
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

    // ---- signing in ----

    fun requestCode(email: String) = client.requestCode(email)

    /** Phone (or desktop) sign-in with the emailed code. */
    suspend fun signInWithCode(email: String, code: String) = io {
        signIn(client.verifyCode(email, code))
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
    }

    // ---- staying in step ----

    /** App start, return to the foreground, network back, player closed. Quietly does nothing for a Guest. */
    suspend fun syncNow() = io {
        lock.withLock {
            val authKey = core.authKey() ?: return@withLock
            core.syncLibraryWithAccount()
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
                } catch (_: AccountException.Offline) {
                    -1
                }
                val addons = core.hasUnsentAddonChanges()
                if (unsent != 0 || addons) return@withLock SignOutResult.Unsent(unsent.coerceAtLeast(0), addons)
            }
            core.signOutToGuest()
            SignOutResult.SignedOut
        }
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

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
}
