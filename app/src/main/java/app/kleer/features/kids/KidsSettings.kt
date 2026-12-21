package app.kleer.features.kids

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import app.kleer.account.AccountRuntime
import app.kleer.features.FeatureEnv
import app.kleer.features.FeaturePane
import app.kleer.features.FeaturePaneEnv
import app.kleer.features.SettingsSlot
import app.kleer.features.SettingsSlotEnv
import app.kleer.features.rememberProfileId
import app.kleer.features.keys.Service
import app.kleer.features.keys.serviceKeys
import app.kleer.settings.collectAsState
import app.kleer.ui.CinemaListRow
import app.kleer.ui.SettingsCard
import kotlinx.coroutines.launch

internal const val ProfileLockPaneId = "profile-lock"

/** The guard this app uses (the process's one, over the app's settings and secrets). */
@Composable private fun rememberGuard(): ProfileGuard { val context = LocalContext.current; return remember { ProfileGuardRuntime.get(context) } }

/**
 * Settings, "PIN and kids": per profile, signed in with profiles only. A PIN row (set, change, remove) and the kids
 * rows (off, or one of the limits). Every change opens the PIN pad page ([ProfileLockPage]) for the PINs it needs.
 */
internal object KidsSettings : SettingsSlot {
    override val id = "pin-and-kids"
    @Composable override fun shows(env: SettingsSlotEnv): Boolean {
        val list by AccountRuntime.sync(env.core).profiles.collectAsState()
        return list.currentProfile != null
    }
    @Composable override fun Content(env: SettingsSlotEnv) {
        val profile = env.rememberProfileId()
        val hasPin by env.settings.collectAsState(ProfileGuard.pinSetKey(profile), false)
        val kids by env.settings.collectAsState(ProfileGuard.kidsKey(profile), false)
        val rung by env.settings.collectAsState(ProfileGuard.limitKey(profile), KidsLimit.Kids.ordinal)
        val key by env.serviceKeys.state(Service.MdbList).collectAsState()
        val main = AccountRuntime.sync(env.core).profiles.collectAsState().value.profiles.firstOrNull { it.main }
        SettingsCard("PIN and kids", footer = "A PIN keeps a profile private on this household's devices. It isn't strong security.") {
            CinemaListRow(if (hasPin) "Change PIN" else "Set a PIN", env.opener(ProfileLockPaneId).testTag("pin-row"),
                supporting = if (hasPin) "This profile asks for its PIN" else "Anyone can open this profile",
                onClick = { env.openPane(ProfileLockPaneId, "pin") })
            if (hasPin) CinemaListRow("Remove PIN", onClick = { env.openPane(ProfileLockPaneId, "pin-remove") })
            if (main != null && main.id != profile) {
                val usable = key?.usable == true
                CinemaListRow("Kids profile", Modifier.testTag("kids-row"),
                    supporting = when {
                        kids -> "On: " + (KidsLimit.entries.getOrNull(rung) ?: KidsLimit.Kids).label
                        !usable -> "Needs an MDBList key"
                        else -> "Off"
                    }, enabled = kids || usable,
                    onClick = { env.openPane(ProfileLockPaneId, if (kids) "kids-off" else "kids-${KidsLimit.Kids.ordinal}") })
                if (kids || usable) KidsLimit.entries.forEach { limit ->
                    if (!(kids && limit.ordinal == rung)) CinemaListRow(limit.label, supporting = "Only titles rated up to this. Titles with no rating are hidden.",
                        onClick = { env.openPane(ProfileLockPaneId, "kids-${limit.ordinal}") })
                }
            }
        }
    }
}

/** The PIN pad page for one change ("pin", "pin-remove", "kids-<rung>", "kids-off"). */
internal object ProfileLockPage : FeaturePane {
    override val id = ProfileLockPaneId
    @Composable override fun Content(env: FeaturePaneEnv) {
        val guard = rememberGuard()
        val list = AccountRuntime.sync(env.core).profiles.collectAsState().value
        val me = list.currentProfile
        val main = list.profiles.firstOrNull { it.main }
        val keyUsable = env.serviceKeys.state(Service.MdbList).collectAsState().value?.usable == true
        val change = when (val a = env.argument) {
            "pin" -> GuardChange.SetPin
            "pin-remove" -> GuardChange.RemovePin
            "kids-off" -> GuardChange.KidsOff
            else -> a?.removePrefix("kids-")?.toIntOrNull()?.let { KidsLimit.entries.getOrNull(it) }?.let { GuardChange.KidsOn(it) }
        }
        if (me == null || main == null || change == null) { LaunchedEffect(Unit) { env.back() }; return }
        val flow = remember(me.id, change) { GuardFlow(guard, me.id, me.name, main.id, main.name, change, keyUsable) }
        val state by flow.state.collectAsState()
        val scope = rememberCoroutineScope()
        LaunchedEffect(state.done, state.refused) {
            state.refused?.let { env.showMessage(it); env.back() }
            if (state.done) { env.showMessage(doneMessage(change)); env.back() }
        }
        if (state.refused == null && !state.done) PinPad(state.prompt, state.message, enabled = !state.saving, onPin = { scope.launch { flow.enter(it) } }, onCancel = env::back)
    }

    private fun doneMessage(change: GuardChange) = when (change) {
        GuardChange.SetPin -> "PIN saved."
        GuardChange.RemovePin -> "PIN removed."
        is GuardChange.KidsOn -> "Kids profile: ${change.limit.label}."
        GuardChange.KidsOff -> "Kids profile turned off."
    }
}

/**
 * For other lanes: whether the profile watching now is a kids profile, so a section that changes addons, keys, the
 * account, Real-Debrid, Simkl or play-on-TV pairing can hide itself. `if (KidsMode.active(env)) return false` in `shows`.
 */
internal object KidsMode {
    fun active(env: FeatureEnv): Boolean = env.settings.get(ProfileGuard.kidsKey(env.profileId), false)
    @Composable fun rememberActive(env: FeatureEnv): Boolean {
        val profile = env.rememberProfileId()
        return env.settings.collectAsState(ProfileGuard.kidsKey(profile), false).value
    }
}
