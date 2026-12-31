package app.kleer.account

import app.kleer.core.account.AccountException
import app.kleer.core.account.AccountSync
import app.kleer.core.account.SignInCode
import app.kleer.core.account.TvSignInStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the Account screen is showing. Codes, passwords and keys are never kept here. */
sealed interface AccountStep {
    /** Signed out, choosing how to sign in. */
    data object Start : AccountStep
    data object Email : AccountStep
    data class Code(val email: String, val attempt: Int = 0) : AccountStep
    /** A TV showing its QR code while it waits for a phone. */
    data class TvCode(val code: String, val url: String) : AccountStep
    data object SignedIn : AccountStep
    /** A phone opened a TV's QR link: sign that TV in? */
    data class ApproveTv(val code: String) : AccountStep
    data object Stremio : AccountStep
    /** Signing out would leave changes behind; [titles] may be 0 when Kleer can't tell (offline). */
    data class UnsentWarning(val titles: Int, val addons: Boolean) : AccountStep
}

/** A line under the Account card. [tone] decides how it looks, so a failure never reads like a success. */
data class AccountMessage(val text: String, val tone: Tone) {
    enum class Tone { Success, Info, Error }
    companion object {
        fun success(text: String) = AccountMessage(text, Tone.Success)
        fun info(text: String) = AccountMessage(text, Tone.Info)
        fun error(text: String) = AccountMessage(text, Tone.Error)
        /** What a failed account call tells the viewer: the account error's own words, or a generic retry line. */
        fun failure(cause: Throwable): AccountMessage =
            error((cause as? AccountException)?.message ?: "Something went wrong. Try again.")
    }
}

data class AccountUiState(val email: String? = null, val step: AccountStep = AccountStep.Start, val busy: Boolean = false,
    val message: AccountMessage? = null,
    /** What it is busy with ([AccountController.Doing]), so only the button that was pressed says so. */
    val doing: String? = null,
    /** Just signed in to an account with several profiles: the shell shows "Who's watching?" and clears this. */
    val askWhoIsWatching: Boolean = false)

class AccountController(private val scope: CoroutineScope, private val sync: AccountSync,
    private val television: Boolean, private val pollIntervalMs: Long = 3_000) {
    private val mutable = MutableStateFlow(AccountUiState(sync.email.value,
        if (sync.email.value != null) AccountStep.SignedIn else AccountStep.Start))
    val state: StateFlow<AccountUiState> = mutable.asStateFlow()
    private var emailJob: Job? = null
    private var tvJob: Job? = null
    /** A TV code to approve once this phone has signed in. */
    private var pendingTvCode: String? = null

    init {
        scope.launch {
            sync.email.collect { email ->
                mutable.update { s ->
                    val step = when {
                        email != null && s.step !is AccountStep.Stremio && s.step !is AccountStep.UnsentWarning &&
                            s.step !is AccountStep.ApproveTv -> AccountStep.SignedIn
                        email == null && s.step == AccountStep.SignedIn -> AccountStep.Start
                        else -> s.step
                    }
                    s.copy(email = email, step = step)
                }
            }
        }
    }

    /** The names [AccountUiState.doing] takes. */
    object Doing { const val CODE = "code"; const val VERIFY = "verify"; const val SYNC = "sync"; const val SIGN_OUT = "sign out"
        const val APPROVE = "approve"; const val IMPORT = "import" }

    private fun run(doing: String? = null, block: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, doing = doing, message = null) }
        val task = scope.launch {
            val message = try { block(); null } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { AccountMessage.failure(e) }
            if (coroutineContext[Job]?.isActive == true)
                mutable.update { it.copy(busy = false, doing = null, message = message ?: it.message) }
        }
        if (doing == Doing.CODE) emailJob = task
    }

    private fun go(step: AccountStep, message: AccountMessage? = null) = mutable.update { it.copy(step = step, message = message) }

    // ---- signed out ----

    fun useEmail() { stopTv(); go(AccountStep.Email) }

    fun sendCode(email: String) {
        val trimmed = email.trim()
        if (!trimmed.contains('@') || trimmed.length < 5) { mutable.update { it.copy(message = AccountMessage.error("Enter the email you want to use.")) }; return }
        // Asked again from the code step: nothing on screen changes, so say that it was sent.
        val previous = mutable.value.step as? AccountStep.Code
        val again = previous != null
        run(Doing.CODE) {
            sync.requestCode(trimmed)
            if (kotlin.coroutines.coroutineContext[Job]?.isActive != true) return@run
            go(AccountStep.Code(trimmed, previous?.let { it.attempt + 1 } ?: 0), if (again) AccountMessage.success("A new code is on its way to $trimmed.") else null)
        }
    }

    fun verify(code: String) {
        if (!SignInCode.isValid(code)) return
        val step = mutable.value.step as? AccountStep.Code ?: return
        run(Doing.VERIFY) {
            try { sync.signInWithCode(step.email, code) } catch (e: AccountException.SignInIncomplete) {
                if (mutable.value.step == step) go(step.copy(attempt = step.attempt + 1))
                throw e
            }
            go(if (pendingTvCode != null) AccountStep.ApproveTv(pendingTvCode!!) else AccountStep.SignedIn)
            if (pendingTvCode == null) askIfShared()
        }
    }

    fun back() {
        if (mutable.value.doing == Doing.CODE) {
            emailJob?.cancel()
            mutable.update { it.copy(busy = false, doing = null) }
        }
        stopTv()
        go(when (mutable.value.step) {
            is AccountStep.Code -> AccountStep.Email
            AccountStep.Stremio, is AccountStep.UnsentWarning, is AccountStep.ApproveTv ->
                if (mutable.value.email != null) AccountStep.SignedIn else AccountStep.Start
            else -> if (mutable.value.email != null) AccountStep.SignedIn else AccountStep.Start
        })
        pendingTvCode = null
    }

    /** TV: show a QR code and wait for a phone to approve it. A new code is fetched when one expires. */
    fun showTvCode() {
        stopTv()
        mutable.update { it.copy(message = null, busy = true) }
        tvJob = scope.launch {
            while (true) {
                val start: TvSignInStart = try { sync.startTvSignIn() } catch (cancelled: CancellationException) { throw cancelled }
                    catch (e: Exception) {
                        mutable.update { it.copy(busy = false, step = AccountStep.Start, message = AccountMessage.error((e as? AccountException)?.message
                            ?: "Kleer's account service didn't answer. Try again in a minute.")) }
                        return@launch
                    }
                mutable.update { it.copy(busy = false, step = AccountStep.TvCode(start.code, start.url)) }
                val deadline = System.currentTimeMillis() + start.expiresInSeconds * 1000L - pollIntervalMs
                while (System.currentTimeMillis() < deadline) {
                    delay(pollIntervalMs)
                    val done = try { sync.pollTvSignIn(start) } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: AccountException.Offline) { false } catch (_: AccountException.Expired) { break }
                        catch (e: Exception) {
                            go(AccountStep.Start, AccountMessage.failure(e))
                            return@launch
                        }
                    if (done) { go(AccountStep.SignedIn); askIfShared(); return@launch }
                }
            }
        }
    }

    private fun askIfShared() {
        if (sync.profiles.value.profiles.size > 1) mutable.update { it.copy(askWhoIsWatching = true) }
    }

    fun whoIsWatchingShown() = mutable.update { it.copy(askWhoIsWatching = false) }

    private fun stopTv() { tvJob?.cancel(); tvJob = null }

    // ---- a phone approving a TV ----

    /** From the TV's QR link. Signed out phones sign in first, then approve. */
    fun openTvLink(code: String) {
        val clean = code.uppercase().filter { it.isLetterOrDigit() }.take(12)
        if (clean.isEmpty()) return
        stopTv()
        if (mutable.value.email == null) { pendingTvCode = clean; go(AccountStep.Email) }
        else go(AccountStep.ApproveTv(clean))
    }

    fun approveTv(code: String) = run(Doing.APPROVE) {
        sync.approveTv(code)
        pendingTvCode = null
        go(AccountStep.SignedIn, AccountMessage.success("Your TV is signing in now."))
    }

    // ---- signed in ----

    fun syncNow() = run(Doing.SYNC) { sync.syncNow(); go(AccountStep.SignedIn, AccountMessage.success("Up to date.")) }

    fun signOut(force: Boolean = false) = run(Doing.SIGN_OUT) {
        when (val result = sync.signOut(force)) {
            AccountSync.SignOutResult.SignedOut -> go(AccountStep.Start)
            is AccountSync.SignOutResult.Unsent -> go(AccountStep.UnsentWarning(result.titles, result.addons))
        }
    }

    /** "Wait until it's synced": try to send, then sign out if nothing is left. */
    fun syncThenSignOut() = run(Doing.SYNC) {
        sync.syncNow()
        when (val result = sync.signOut(force = false)) {
            AccountSync.SignOutResult.SignedOut -> go(AccountStep.Start)
            is AccountSync.SignOutResult.Unsent -> mutable.update {
                it.copy(step = AccountStep.UnsentWarning(result.titles, result.addons),
                    message = AccountMessage.error("Still not synced. Check the internet connection, or sign out anyway."))
            }
        }
    }

    fun openStremioImport() = go(AccountStep.Stremio)

    fun importFromStremio(email: String, password: String) = run(Doing.IMPORT) {
        val (titles, addons) = sync.importFromStremio(email, password)
        go(AccountStep.SignedIn, AccountMessage.success(importSummary(titles, addons)))
    }

    val isTelevision get() = television

    companion object {
        fun importSummary(titles: Int, addons: Int): String {
            val t = if (titles == 1) "1 title" else "$titles titles"
            val a = if (addons == 1) "1 addon" else "$addons addons"
            return "Brought over $t and $a from Stremio."
        }
    }
}
