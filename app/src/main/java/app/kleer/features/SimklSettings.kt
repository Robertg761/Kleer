package app.kleer.features

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.booleanPreferencesKey
import app.kleer.addons.configurationQr
import app.kleer.settings.collectAsState
import app.kleer.settings.profileKeyName
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.CinemaTextField
import app.kleer.ui.LocalTelevision
import app.kleer.ui.QrCode
import app.kleer.ui.SettingsCard
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val SimklPrivacyLine = "Simkl gets only what this profile watched and when. Nothing else leaves Kleer."

/**
 * Settings, "Simkl": with no client id one quiet row (press it to paste one); then Connect, the code with its QR code
 * while Simkl waits for approval, and "Connected as" with Disconnect. Per profile.
 */
internal object SimklSettings : SettingsSlot {
    override val id = "simkl"
    // Hidden in a kids profile: connecting an outside account is the grown-ups' choice.
    @Composable override fun shows(env: SettingsSlotEnv) = !app.kleer.features.kids.KidsMode.rememberActive(env)
    @Composable override fun Content(env: SettingsSlotEnv) {
        val accounts = remember(env.secrets) { SimklRuntime.get(env.secrets) }
        val profile = env.rememberProfileId()
        val status by accounts.status(profile).collectAsState()
        val changes by accounts.changes.collectAsState()
        LaunchedEffect(profile, changes) { accounts.refreshStatus(profile) }
        val scope = rememberCoroutineScope()
        var job by remember { mutableStateOf<Job?>(null) }
        var pasting by remember { mutableStateOf(false) }
        fun connect() {
            job?.cancel()
            job = scope.launch {
                val api = accounts.api() ?: return@launch accounts.setStatus(profile, SimklStatus.NoClientId)
                accounts.setStatus(profile, SimklStatus.Starting)
                val result = try {
                    SimklDeviceSignIn(api, System::currentTimeMillis, { delay(it) }).run { accounts.setStatus(profile, it) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    // Settings closed (or Cancel) while the code showed: nothing polls any more, so the card must not
                    // keep showing a code that would never connect.
                    accounts.abandonSignIn(profile)
                    throw cancelled
                }
                accounts.setStatus(profile, when (result) {
                    is SimklDeviceSignIn.Result.Approved -> {
                        accounts.save(profile, result.grant)
                        env.settings.set(booleanPreferencesKey(profileKeyName(profile, "simkl_history_offered")), false)   // offer once
                        SimklStatus.Connected(result.grant.name)
                    }
                    SimklDeviceSignIn.Result.Expired -> SimklStatus.Problem("The code ran out before it was approved. Connect again for a new one.")
                    SimklDeviceSignIn.Result.BadClient -> SimklStatus.Problem("Simkl doesn't accept this client ID. Check it on simkl.com, Settings, Developer.")
                    is SimklDeviceSignIn.Result.Failed -> SimklStatus.Problem(result.message)
                })
            }
        }
        val offeredKey = remember(profile) { booleanPreferencesKey(profileKeyName(profile, "simkl_history_offered")) }
        val offered by env.settings.collectAsState(offeredKey, true)
        SimklCard(status, pasting,
            onPaste = { pasting = !pasting },
            onSaveClientId = { value -> scope.launch { accounts.setClientId(value); pasting = false; accounts.refreshStatus(profile) } },
            onConnect = ::connect,
            onCancel = { job?.cancel(); job = null; scope.launch { accounts.setStatus(profile, SimklStatus.NotConnected); accounts.refreshStatus(profile) } },
            onDisconnect = { scope.launch { accounts.disconnect(profile); env.showMessage("Simkl disconnected") } },
            offerHistory = !offered,
            onHistory = { yes ->
                env.settings.set(offeredKey, true)
                if (yes) scope.launch { val n = SimklSync.sendHistory(profile, env.core.state.value.library); env.showMessage(if (n == 0) "Nothing to send yet" else "Sending $n films to Simkl") }
            })
    }
}

/** A status refresh can replace the focused row while the viewer is moving down Settings. */
@Composable private fun SimklFocus(status: SimklStatus, pasting: Boolean, offerHistory: Boolean, content: @Composable () -> Unit) {
    if (!LocalTelevision.current) {
        content()
        return
    }
    val card = remember { FocusRequester() }
    val inside = remember { booleanArrayOf(false) }
    // Capture focus before replacing the controls. Leave other Settings rows and surviving controls alone.
    val restore = remember(status, pasting, offerHistory) { inside[0] }
    LaunchedEffect(status, pasting, offerHistory) {
        if (restore && !inside[0]) card.requestFocus()
    }
    Box(Modifier.focusRequester(card).onFocusChanged { inside[0] = it.hasFocus }.focusGroup()) { content() }
}

/** The card itself, from a [SimklStatus]: drawn the same on TV and phone. */
@Composable internal fun SimklCard(status: SimklStatus, pasting: Boolean, onPaste: () -> Unit, onSaveClientId: (String?) -> Unit,
    onConnect: () -> Unit, onCancel: () -> Unit, onDisconnect: () -> Unit, offerHistory: Boolean = false, onHistory: (Boolean) -> Unit = {}
) = SimklFocus(status, pasting, offerHistory) {
    if (status == SimklStatus.NoClientId) {
        SettingsCard {
            CinemaListRow("Simkl: needs a client ID", supporting = if (pasting) null else "Press to paste one", chevron = false, onClick = onPaste)
            if (pasting) ClientIdField(onSaveClientId)
        }
        return@SimklFocus
    }
    SettingsCard("Simkl", footer = SimklPrivacyLine) {
        when (status) {
            SimklStatus.NotConnected -> CinemaListRow("Connect Simkl", supporting = "Watched marks also go to your Simkl account, and its watchlist shows on Home",
                onClick = onConnect)
            SimklStatus.Starting -> CinemaListRow("Asking Simkl for a code…", chevron = false, onClick = onCancel)
            is SimklStatus.ShowingCode -> SimklCode(status, onCancel)
            is SimklStatus.Connected -> {
                CinemaListRow(status.name?.let { "Connected as $it" } ?: "Connected", supporting = "Watched marks go to Simkl", chevron = false, onClick = {})
                if (offerHistory) {
                    CinemaListRow("Send your Kleer history to Simkl?", supporting = "Films this profile already watched", chevron = false, onClick = { onHistory(true) })
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CinemaButton("Yes", { onHistory(true) }, variant = ButtonVariant.Primary)
                        CinemaButton("Not now", { onHistory(false) }, variant = ButtonVariant.Secondary)
                    }
                }
                CinemaListRow("Disconnect", chevron = false, onClick = onDisconnect)
            }
            SimklStatus.SignedOut -> CinemaListRow("Connect again", supporting = "Simkl stopped accepting this connection", onClick = onConnect)
            is SimklStatus.Problem -> CinemaListRow("Try again", supporting = status.message, onClick = onConnect)
            SimklStatus.NoClientId -> Unit
        }
        if (status != SimklStatus.NoClientId && status !is SimklStatus.ShowingCode && status !is SimklStatus.Connected)
            CinemaListRow("Change client ID", supporting = if (pasting) null else "Used to talk to Simkl", chevron = false, onClick = onPaste)
        if (pasting && status !is SimklStatus.ShowingCode) ClientIdField(onSaveClientId)
    }
}

@Composable private fun SimklCode(status: SimklStatus.ShowingCode, onCancel: () -> Unit) {
    val qr = remember(status.completeAddress) { runCatching { configurationQr(status.completeAddress) }.getOrNull() }
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
        if (qr != null) QrCode(qr, "Simkl sign-in QR code", Modifier.size(180.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CinemaText("On your phone, open ${status.address.removePrefix("https://")} and enter", style = CinemaStyle.BodyL)
            CinemaText(status.userCode, style = CinemaStyle.TitleL)
            CinemaText("Or scan the code. Kleer connects as soon as you allow it.", muted = true, style = CinemaStyle.BodyM)
            CinemaButton("Cancel", onCancel, variant = ButtonVariant.Secondary)
        }
    }
}

@Composable private fun ClientIdField(onSave: (String?) -> Unit) {
    var text by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CinemaTextField(text, { text = it.take(200) }, "Simkl client ID", imeAction = ImeAction.Done, onImeAction = { onSave(text) })
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CinemaButton("Save", { onSave(text) }, variant = ButtonVariant.Primary)
            CinemaButton("Remove", { onSave(null) }, variant = ButtonVariant.Secondary)
        }
    }
}
