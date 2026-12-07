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

data class ProfilesUiState(val list: ProfileList = ProfileList(emptyList(), null), val step: ProfilesStep = ProfilesStep.Choose,
    val busy: Boolean = false, val switchingTo: String? = null, val message: AccountMessage? = null) {
    val canAdd get() = list.profiles.size < MAX_PROFILES
    /** The device's profile was deleted on another device: it has to pick one before going on. */
    val mustChoose get() = list.profiles.isNotEmpty() && list.currentProfile == null

    companion object { const val MAX_PROFILES = 6 }
}

/** "Who's watching?", switching, and adding, renaming, recolouring and deleting profiles. */
class ProfilesController(private val scope: CoroutineScope, private val sync: AccountSync) {
    private val mutable = MutableStateFlow(ProfilesUiState(sync.profiles.value))
    val state: StateFlow<ProfilesUiState> = mutable.asStateFlow()

    init {
        scope.launch { sync.profiles.collect { list -> mutable.update { it.copy(list = list) } } }
    }

    /** Opens on "Who's watching?" (or straight on the editors) and quietly fetches the latest list. */
    fun open(manage: Boolean = false) {
        mutable.update { it.copy(step = if (manage) ProfilesStep.Manage else ProfilesStep.Choose, message = null, busy = false, switchingTo = null) }
        scope.launch {
            runCatching { sync.refreshProfiles() }.onFailure { e ->
                if (e is CancellationException) throw e
                // Nothing to show yet: say why instead of loading forever.
                if (mutable.value.list.profiles.isEmpty()) mutable.update { it.copy(message = AccountMessage.failure(e)) }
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
     * Watches as [id]. [beforeSwitch] runs first (the shell stops playback); [onChosen] runs once the device has the
     * profile's history, or at once when it is already the profile in use.
     */
    fun choose(id: String, beforeSwitch: () -> Unit = {}, onChosen: () -> Unit) {
        if (mutable.value.list.current == id) { onChosen(); return }
        run(switching = id) { beforeSwitch(); sync.switchProfile(id); onChosen() }
    }

    fun manage() = go(ProfilesStep.Manage)
    fun doneManaging() = go(ProfilesStep.Choose)
    fun add() { if (mutable.value.canAdd) go(ProfilesStep.Edit(null)) }
    fun edit(profile: KleerProfile) = go(ProfilesStep.Edit(profile))

    fun save(name: String, color: Int) {
        val step = mutable.value.step as? ProfilesStep.Edit ?: return
        val clean = name.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) { mutable.update { it.copy(message = AccountMessage.error("Give the profile a name.")) }; return }
        if (clean.codePointCount(0, clean.length) > NAME_LIMIT) {
            mutable.update { it.copy(message = AccountMessage.error("Names are up to $NAME_LIMIT characters.")) }; return
        }
        run {
            sync.saveProfile(step.profile?.id, clean, color)
            go(if (step.profile == null) ProfilesStep.Choose else ProfilesStep.Manage)
        }
    }

    fun remove(profile: KleerProfile) = run {
        sync.removeProfile(profile.id)
        go(ProfilesStep.Manage, AccountMessage.success("Deleted ${profile.name}."))
    }

    /** Back inside the screen. False when Back should leave it. */
    fun back(): Boolean = when (mutable.value.step) {
        ProfilesStep.Choose -> false
        ProfilesStep.Manage -> { go(ProfilesStep.Choose); true }
        is ProfilesStep.Edit -> { go(if ((mutable.value.step as ProfilesStep.Edit).profile == null) ProfilesStep.Choose else ProfilesStep.Manage); true }
    }

    private fun go(step: ProfilesStep, message: AccountMessage? = null) = mutable.update { it.copy(step = step, message = message) }

    companion object {
        const val NAME_LIMIT = 20
        /** The first letter shown on a profile's avatar. */
        fun initial(name: String): String = name.trim().let { if (it.isEmpty()) "?" else String(Character.toChars(it.codePointAt(0))).uppercase() }
    }
}
