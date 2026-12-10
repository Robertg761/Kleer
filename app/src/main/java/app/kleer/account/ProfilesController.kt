package app.kleer.account

import app.kleer.core.account.AccountSync
import app.kleer.core.account.KleerProfile
import app.kleer.core.account.ProfileList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the profiles screen is showing. */
sealed interface ProfilesStep {
    /** "Who's watching?": pick a profile. */
    data object Choose : ProfilesStep
    /** The same tiles, each opening its editor. */
    data object Manage : ProfilesStep
    /** Add ([profile] null) or edit one profile. */
    data class Edit(val profile: KleerProfile?) : ProfilesStep
}

/** Where a remote's focus belongs when the tiles appear: where the viewer came from, never just "the first one". */
sealed interface ProfilesFocus {
    data class Tile(val id: String) : ProfilesFocus
    data object Add : ProfilesFocus
    /** The button under the tiles ("Manage profiles", "Done", or "Try again" when there is no list). */
    data object Action : ProfilesFocus
}

data class ProfilesUiState(val list: ProfileList = ProfileList(emptyList(), null), val step: ProfilesStep = ProfilesStep.Choose,
    val busy: Boolean = false, val switchingTo: String? = null, val message: AccountMessage? = null,
    /** Asked before the app proper (at start): there is nothing behind the screen, so Back leaves the app. */
    val gate: Boolean = false,
    /** The tile (or button) to focus, and a count that rises each time focus should be placed again. */
    val focus: ProfilesFocus? = null, val focusRequest: Int = 0,
    /** The list could not be fetched and none is kept on the device. */
    val loadFailed: Boolean = false,
    /** A PIN is being asked before switching to this profile (app.kleer.features.kids). */
    val pinFor: KleerProfile? = null,
    /** Why the last PIN was not accepted ("Wrong PIN. 3 tries left."). */
    val pinMessage: String? = null) {
    val canAdd get() = list.profiles.size < MAX_PROFILES
    /** The device's profile was deleted on another device: it has to pick one before going on. */
    val mustChoose get() = list.profiles.isNotEmpty() && list.currentProfile == null
    /** Back on "Who's watching?" has nowhere in the app to go: it leaves the app, as on the big streaming apps. */
    val backLeavesApp get() = step == ProfilesStep.Choose && !busy && pinFor == null && (gate || mustChoose)

    companion object { const val MAX_PROFILES = 6 }
}

/** "Who's watching?", switching, and adding, renaming, recolouring and deleting profiles. */
class ProfilesController(private val scope: CoroutineScope, private val sync: AccountSync,
    /** Profiles with a PIN: asked before switching to them (app.kleer.features.kids.GuardLock). */
    private val lock: ProfileLock = ProfileLock.None) {
    private var afterPin: (() -> Unit)? = null
    private val mutable = MutableStateFlow(ProfilesUiState(sync.profiles.value))
    val state: StateFlow<ProfilesUiState> = mutable.asStateFlow()

    init {
        scope.launch { sync.profiles.collect { list -> mutable.update { it.copy(list = list, loadFailed = it.loadFailed && list.profiles.isEmpty()) } } }
    }

    /**
     * Opens on "Who's watching?" with focus on the profile in use, and quietly fetches the latest list. [gate] is the
     * question asked when the app starts.
     */
    fun open(gate: Boolean = false) {
        // A switch still under way keeps its screen: opening again must not let a second one start behind it.
        if (!mutable.value.busy) mutable.update {
            it.copy(step = ProfilesStep.Choose, message = null, switchingTo = null, gate = gate, loadFailed = false).focusing(it.inUse())
        }
        refresh()
    }

    /** Fetches the list again after it could not be loaded. */
    fun retry() {
        mutable.update { it.copy(message = null, loadFailed = false) }
        refresh()
    }

    private fun refresh() {
        scope.launch {
            runCatching { sync.refreshProfiles() }.onFailure { e ->
                if (e is CancellationException) throw e
                // Nothing to show yet: say why, and offer to try again, instead of loading forever.
                if (mutable.value.list.profiles.isEmpty()) mutable.update {
                    it.copy(message = AccountMessage.failure(e), loadFailed = true).focusing(ProfilesFocus.Action)
                }
            }.onSuccess {
                // Opened before there was a list: focus could not be placed then.
                mutable.update { if (it.focus == null && it.step == ProfilesStep.Choose) it.focusing(it.inUse()) else it }
            }
        }
    }

    private fun run(switching: String? = null, block: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, switchingTo = switching, message = null) }
        scope.launch {
            val message = try { block(); null } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { AccountMessage.failure(e) }
            mutable.update { it.copy(busy = false, switchingTo = null, message = message ?: it.message) }
        }
    }

    /**
     * Watches as [id]. [beforeSwitch] runs first (the shell stops playback). [onChosen] runs once the device has the
     * profile's history (true), or at once when it is already the profile in use (false: nothing changed).
     */
    fun choose(id: String, beforeSwitch: () -> Unit = {}, onChosen: (switched: Boolean) -> Unit) {
        if (mutable.value.busy || mutable.value.pinFor != null) return
        val now = mutable.value
        // Asked when switching TO a protected profile, and at start for the profile used last (nobody is watching yet).
        // Leaving a kids profile asks the main profile's PIN instead (when the target has none of its own).
        val asks = if (now.list.current != id || now.gate) lock.pinFor(id, now.list.current, now.list.profiles.firstOrNull { it.main }?.id) else null
        if (asks != null) {
            val profile = now.list.profiles.firstOrNull { it.id == asks } ?: return
            afterPin = { proceed(id, beforeSwitch, onChosen) }
            mutable.update { it.copy(pinFor = profile, pinMessage = null, message = null) }
            return
        }
        proceed(id, beforeSwitch, onChosen)
    }

    /** The viewer entered [pin] for the profile being switched to. */
    fun enterPin(pin: String) {
        val profile = mutable.value.pinFor ?: return
        scope.launch {
            val refusal = lock.check(profile.id, pin)
            if (mutable.value.pinFor?.id != profile.id) return@launch
            if (refusal == null) {
                val next = afterPin; afterPin = null
                mutable.update { it.copy(pinFor = null, pinMessage = null) }
                next?.invoke()
            } else mutable.update { it.copy(pinMessage = refusal) }
        }
    }

    /** Back (or Cancel) on the PIN pad: stays on the tiles, focus on the profile that asked. */
    fun cancelPin() {
        val profile = mutable.value.pinFor ?: return
        afterPin = null
        mutable.update { it.copy(pinFor = null, pinMessage = null).focusing(ProfilesFocus.Tile(profile.id)) }
    }

    private fun proceed(id: String, beforeSwitch: () -> Unit, onChosen: (switched: Boolean) -> Unit) {
        if (mutable.value.busy) return
        if (mutable.value.list.current == id) { mutable.update { it.copy(gate = false) }; onChosen(false); return }
        run(switching = id) {
            beforeSwitch(); sync.switchProfile(id)
            mutable.update { it.copy(gate = false) }
            onChosen(true)
        }
    }

    // The button under the tiles keeps focus through Manage and Done: it is the same button with another label, so a
    // second press of OK undoes the first instead of landing on whatever took focus.
    fun manage() { if (!mutable.value.busy && mayManage()) go(ProfilesStep.Manage) }
    fun doneManaging() { if (!mutable.value.busy) go(ProfilesStep.Choose) }
    fun add() { if (mutable.value.canAdd && !mutable.value.busy && mayManage()) go(ProfilesStep.Edit(null)) }

    /** A kids profile cannot add, rename or delete profiles (deleting itself would leave it without the main PIN). */
    private fun mayManage(): Boolean {
        if (lock.mayManage(mutable.value.list.current)) return true
        mutable.update { it.copy(message = AccountMessage.error(KIDS_CANNOT_MANAGE)) }
        return false
    }
    fun edit(profile: KleerProfile) { if (!mutable.value.busy && mayManage()) go(ProfilesStep.Edit(profile)) }

    fun save(name: String, color: Int) {
        val step = mutable.value.step as? ProfilesStep.Edit ?: return
        val clean = name.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) { mutable.update { it.copy(message = AccountMessage.error("Give the profile a name.")) }; return }
        if (clean.codePointCount(0, clean.length) > NAME_LIMIT) {
            mutable.update { it.copy(message = AccountMessage.error("Names are up to $NAME_LIMIT characters.")) }; return
        }
        run {
            val before = mutable.value.list.profiles.map { it.id }.toSet()
            val after = sync.saveProfile(step.profile?.id, clean, color)
            // Back on the tiles, focus is on the profile just saved: the new one after Add, the edited one after Edit.
            val saved = step.profile?.id ?: after.profiles.firstOrNull { it.id !in before }?.id
            go(if (step.profile == null) ProfilesStep.Choose else ProfilesStep.Manage, focus = saved?.let { ProfilesFocus.Tile(it) })
        }
    }

    fun remove(profile: KleerProfile) = if (!mayManage()) Unit else run {
        sync.removeProfile(profile.id)
        go(ProfilesStep.Manage, AccountMessage.success("Deleted ${profile.name}."), mutable.value.inUse())
    }

    /** Back inside the screen. False when Back should leave it. */
    fun back(): Boolean {
        val now = mutable.value
        // A save or a switch under way finishes first: leaving in the middle would drop the viewer somewhere else when it ends.
        if (now.busy) return true
        if (now.pinFor != null) { cancelPin(); return true }
        return when (val step = now.step) {
            ProfilesStep.Choose -> false
            ProfilesStep.Manage -> { go(ProfilesStep.Choose); true }
            is ProfilesStep.Edit -> {
                if (step.profile == null) go(ProfilesStep.Choose, focus = ProfilesFocus.Add)
                else go(ProfilesStep.Manage, focus = ProfilesFocus.Tile(step.profile.id))
                true
            }
        }
    }

    /** The viewer changed what the message was about (typed a new name), or it has been read. */
    fun clearMessage() = mutable.update { if (it.message == null || it.loadFailed) it else it.copy(message = null) }

    private fun go(step: ProfilesStep, message: AccountMessage? = null, focus: ProfilesFocus? = null) = mutable.update {
        it.copy(step = step, message = message).let { next -> if (focus != null) next.focusing(focus) else next }
    }

    private fun ProfilesUiState.focusing(target: ProfilesFocus?) = copy(focus = target, focusRequest = focusRequest + 1)
    /** The tile of the profile in use, or the first one. */
    private fun ProfilesUiState.inUse(): ProfilesFocus? =
        (list.currentProfile ?: list.profiles.firstOrNull())?.let { ProfilesFocus.Tile(it.id) }

    companion object {
        const val NAME_LIMIT = 20
        const val KIDS_CANNOT_MANAGE = "Profiles can't be added, changed or deleted from a kids profile."
        /** The first letter shown on a profile's avatar. */
        fun initial(name: String): String = name.trim().let { if (it.isEmpty()) "?" else String(Character.toChars(it.codePointAt(0))).uppercase() }
        /** [typed] cut to the longest name a profile may have. */
        fun limited(typed: String): String =
            if (typed.codePointCount(0, typed.length) <= NAME_LIMIT) typed else typed.substring(0, typed.offsetByCodePoints(0, NAME_LIMIT))
    }
}

/**
 * Which profiles ask for a PIN before they are switched to, and the check itself. Kept behind this interface so the
 * account package does not depend on how PINs are stored (app.kleer.features.kids).
 */
interface ProfileLock {
    /** Whose PIN switching from [current] to [target] needs ([main] is the main profile), or null for none. */
    fun pinFor(target: String, current: String?, main: String?): String?
    /** Null when [pin] is right; otherwise the words to show (wrong, or locked out for a while). */
    suspend fun check(profile: String, pin: String): String?
    /** Whether profiles may be added, renamed or deleted while [current] is watching. */
    fun mayManage(current: String?): Boolean = true

    object None : ProfileLock {
        override fun pinFor(target: String, current: String?, main: String?): String? = null
        override suspend fun check(profile: String, pin: String): String? = null
    }
}
