package app.kleer.features.keys

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kleer.addons.HandoffForm
import app.kleer.addons.SendFromPhoneAction
import app.kleer.features.SettingsSlot
import app.kleer.features.SettingsSlotEnv
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.FeedbackTone
import app.kleer.ui.FieldInput
import app.kleer.ui.InlineBanner
import app.kleer.ui.SettingsCard
import app.kleer.ui.TvSafeTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** What each service's key unlocks and where a viewer gets one, in the app's words. */
internal object ServiceKeyCopy {
    fun title(service: Service) = "${service.displayName} key"
    fun unlocks(service: Service) = when (service) {
        Service.MdbList -> "Shows IMDb, Rotten Tomatoes and Metacritic scores on title pages."
        Service.Tmdb -> "Shows the rest of a film's series, in watching order, on its page."
    }
    /** TMDB's required notice for apps that use its data (developer.themoviedb.org/docs/faq). */
    const val TmdbNotice = "This product uses the TMDB API but is not endorsed or certified by TMDB."
    fun credit(service: Service): String? = if (service == Service.Tmdb) TmdbNotice else null
    fun where(service: Service) = when (service) {
        Service.MdbList -> "Free at mdblist.com: sign in, open Preferences, and copy the key under API Access."
        Service.Tmdb -> "Free at themoviedb.org: sign in, open Settings, then API, and copy the API key (or the API read access token)."
    }
    fun state(state: KeyState?) = when {
        state == null -> "…"
        !state.set -> "Not set"
        state.check == KeyCheck.NotAccepted -> "Not accepted, ends in …${state.lastFour}. Replace it."
        else -> "Set, ends in …${state.lastFour}"
    }
    const val NotAccepted = "This key was not accepted. Check it and try again."
    const val Checking = "Checking the key…"
    const val Saved = "Key saved."
    const val SavedUnchecked = "Key saved. It will be checked the first time it is used."
    const val Removed = "Key removed."
    const val NotStored = "The key could not be saved on this device. Try again."
}

/**
 * Settings card "Service keys": one row per service, its state (never more than the last four characters), and in
 * place an editor to set, replace or remove the key. On a TV the key can come from a phone ("Send from phone": a QR
 * code for a one-time page on the home network); the remote's keyboard stays as a fallback.
 */
internal object ServiceKeysSettings : SettingsSlot {
    override val id = "service-keys"
    @Composable override fun shows(env: SettingsSlotEnv) = !app.kleer.features.kids.KidsMode.rememberActive(env)

    @Composable override fun Content(env: SettingsSlotEnv) {
        var editing by remember { mutableStateOf<Service?>(null) }
        SettingsCard("Service keys", footer = "Keys stay on this device. Kleer sends each key only to its own service.") {
            Service.entries.forEach { service ->
                ServiceKeyRow(service, env, open = editing == service, onToggle = { editing = if (editing == service) null else service })
            }
        }
    }
}

/** The result of saving a key, worded for the viewer. */
internal suspend fun saveServiceKey(keys: ServiceKeys, service: Service, text: String, http: ServiceHttp = ServiceHttp.current): Pair<Boolean, String> {
    val key = text.trim()
    if (key.isEmpty()) return false to "Paste the key first."
    val check = try { KeyChecker.check(service, key, http) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { KeyCheck.Unchecked }
    if (check == KeyCheck.NotAccepted) return false to ServiceKeyCopy.NotAccepted
    try {
        keys.set(service, key)
        if (check == KeyCheck.Accepted) keys.markChecked(service, accepted = true)
    } catch (_: IllegalStateException) { return false to ServiceKeyCopy.NotStored }
    return true to if (check == KeyCheck.Accepted) ServiceKeyCopy.Saved else ServiceKeyCopy.SavedUnchecked
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ServiceKeyRow(service: Service, env: SettingsSlotEnv, open: Boolean, onToggle: () -> Unit) {
    val keys = env.serviceKeys
    val state by keys.state(service).collectAsState()
    val scope = rememberCoroutineScope()
    // The draft is never saved state: it must not outlive this screen or reach a bundle.
    var draft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    fun save(text: String) {
        if (busy) return
        busy = true; message = true to ServiceKeyCopy.Checking
        scope.launch {
            val result = try { saveServiceKey(keys, service, text) } finally { busy = false }
            message = result
            if (result.first) { draft = ""; env.showMessage("${service.displayName} key saved") }
        }
    }

    CinemaListRow(ServiceKeyCopy.title(service), supporting = ServiceKeyCopy.unlocks(service) + "\n" + ServiceKeyCopy.state(state),
        chevron = false, onClick = { message = null; draft = ""; onToggle() })
    ServiceKeyCopy.credit(service)?.let { CinemaText(it, Modifier.padding(horizontal = 12.dp), style = CinemaStyle.Caption, muted = true) }
    if (!open) return
    Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CinemaText(ServiceKeyCopy.where(service), style = CinemaStyle.BodyS, muted = true)
        TvSafeTextField(draft, { draft = it }, label = if (state?.set == true) "New ${service.displayName} key" else "${service.displayName} key",
            placeholder = "Paste the key", input = FieldInput.Link, enabled = !busy,
            onClear = if (draft.isEmpty()) null else ({ draft = "" }), onImeAction = { if (draft.isNotBlank()) save(draft) })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CinemaButton(if (state?.set == true) "Replace key" else "Save key", { save(draft) },
                variant = ButtonVariant.Primary, size = ButtonSize.Compact, enabled = draft.isNotBlank() && !busy)
            // A key is long and exact: on a TV a phone pastes it (issue #67's hand-off, one-time page, home network only).
            if (env.television) SendFromPhoneAction(true,
                HandoffForm.Link("Send your ${service.displayName} key to Kleer",
                    "Paste your ${service.displayName} key and send it to the TV. It is kept on the TV only.", "${service.displayName} key"),
                title = "Send a key from your phone",
                noNetwork = "This TV isn't on a home network Kleer can share. Type the key with the remote instead.",
                enabled = !busy) { key -> save(key) }
            if (state?.set == true) CinemaButton("Remove key", {
                scope.launch { runCatching { keys.clear(service) }; message = true to ServiceKeyCopy.Removed; draft = "" }
            }, variant = ButtonVariant.Danger, size = ButtonSize.Compact, enabled = !busy)
        }
        message?.let { (ok, text) ->
            InlineBanner(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                tone = if (!ok) FeedbackTone.Error else if (text == ServiceKeyCopy.Checking) FeedbackTone.Info else FeedbackTone.Success)
        }
    }
}
