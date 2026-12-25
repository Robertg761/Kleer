package app.kleer.features.kids

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a person wants to change about a profile's PIN or kids settings. */
internal sealed interface GuardChange {
    data object SetPin : GuardChange
    data object RemovePin : GuardChange
    data class KidsOn(val limit: KidsLimit) : GuardChange
    data object KidsOff : GuardChange
}

internal data class GuardFlowState(val prompt: String, val message: String? = null, val done: Boolean = false,
    /** Shown when the change cannot be made at all (no MDBList key, the main profile). */
    val refused: String? = null, val saving: Boolean = false)

/**
 * The PIN entries a change takes, one pad at a time:
 * - A profile's own PIN (set, change, remove) needs its current PIN, or the main profile's PIN (the recovery path for a
 *   forgotten PIN: the main profile's holder can remove it).
 * - Kids settings (on, limit, off) need the main profile's PIN; when the main profile has none, turning kids mode on
 *   first asks for one to be chosen, so the child cannot simply turn it off again.
 * - A new PIN is typed twice.
 */
internal class GuardFlow(private val guard: ProfileGuard, private val profile: String, profileName: String,
    private val main: String, private val mainName: String, private val change: GuardChange, hasMdbListKey: Boolean) {
    private sealed interface Step {
        data class Verify(val accepts: List<String>, val prompt: String) : Step
        data class Choose(val forProfile: String, val prompt: String) : Step
        data class Confirm(val forProfile: String, val first: String) : Step
    }
    private val steps = ArrayDeque<Step>()
    private val mutable: MutableStateFlow<GuardFlowState>
    val state: StateFlow<GuardFlowState> get() = mutable.asStateFlow()
    private var current: Step? = null
    private var chosen = HashMap<String, String>()

    init {
        val refusal = when {
            change is GuardChange.KidsOn && profile == main -> "The main profile can't be a kids profile."
            change is GuardChange.KidsOn && !hasMdbListKey -> "Needs an MDBList key (Settings > Service keys)."
            change == GuardChange.RemovePin && !guard.hasPin(profile) -> "This profile has no PIN."
            else -> null
        }
        when (change) {
            GuardChange.SetPin, GuardChange.RemovePin -> {
                // Only a profile that has a PIN can vouch: a main profile without one accepts nothing.
                val mainVouches = profile != main && guard.hasPin(main)
                if (guard.hasPin(profile)) steps += Step.Verify(if (mainVouches) listOf(profile, main) else listOf(profile),
                    if (mainVouches) "Enter $profileName's PIN or $mainName's PIN" else "Enter $profileName's PIN")
                if (change == GuardChange.SetPin) steps += Step.Choose(profile, "Choose a 4-digit PIN for $profileName")
            }
            is GuardChange.KidsOn, GuardChange.KidsOff -> {
                if (guard.hasPin(main)) steps += Step.Verify(listOf(main), "Enter $mainName's PIN")
                else if (change is GuardChange.KidsOn) steps += Step.Choose(main, "Choose a PIN for $mainName. It's needed to leave or change a kids profile.")
            }
        }
        mutable = MutableStateFlow(GuardFlowState("", refused = refusal))
        if (refusal == null) {
            // With no main PIN there is no pad submission to commit this change.
            if (change == GuardChange.KidsOff && steps.isEmpty()) guard.setKids(profile, false)
            advance(null)
        }
    }

    /** One complete PIN from the pad. */
    private val lock = kotlinx.coroutines.sync.Mutex()

    suspend fun enter(pin: String) {
        if (!lock.tryLock()) return
        try {
            accept(pin)
        } finally { lock.unlock() }
    }

    private suspend fun accept(pin: String) {
        val previous = mutable.value
        val stepBeforeSave = current ?: return
        when (val step = stepBeforeSave) {
            is Step.Verify -> {
                var last: PinResult? = null
                for (who in step.accepts) { last = guard.check(who, pin); if (last == PinResult.Right) break }
                if (last == PinResult.Right) advance(null) else mutable.value = mutable.value.copy(message = pinMessage(last!!, System.currentTimeMillis()))
            }
            is Step.Choose -> { steps.addFirst(Step.Confirm(step.forProfile, pin)); advance(null) }
            is Step.Confirm -> {
                if (pin != step.first) {
                    steps.addFirst(Step.Choose(step.forProfile, "The PINs didn't match. Choose a PIN again"))
                    advance("The PINs didn't match.")
                } else { chosen[step.forProfile] = pin; advance(null) }
            }
        }
        if (current == null) {
            mutable.value = previous.copy(saving = true, message = "Saving…")
            try {
                apply()
                mutable.value = GuardFlowState("", done = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                current = stepBeforeSave
                mutable.value = previous
                throw cancelled
            } catch (_: Exception) {
                current = stepBeforeSave
                mutable.value = previous.copy(message = "Couldn’t save changes. Enter the PIN again to retry.")
            }
        }
    }

    private fun advance(message: String?) {
        val next = steps.removeFirstOrNull()
        val initial = current == null
        current = next
        if (next == null && !initial) return
        mutable.value = when (next) {
            null -> GuardFlowState("", done = true)
            is Step.Verify -> GuardFlowState(next.prompt, message)
            is Step.Choose -> GuardFlowState(next.prompt, message)
            is Step.Confirm -> GuardFlowState("Enter the same PIN again", message)
        }
    }

    private suspend fun apply() {
        chosen.forEach { (who, pin) -> guard.setPin(who, pin) }
        when (change) {
            GuardChange.RemovePin -> guard.setPin(profile, null)
            is GuardChange.KidsOn -> guard.setKids(profile, true, change.limit)
            GuardChange.KidsOff -> guard.setKids(profile, false)
            GuardChange.SetPin -> Unit
        }
        chosen.clear()
    }
}
