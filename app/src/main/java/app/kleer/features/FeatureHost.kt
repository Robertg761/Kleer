package app.kleer.features

import android.content.Context
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import app.kleer.browse.BrowseUiState
import app.kleer.browse.BrowseViewModel
import app.kleer.core.CoreFacade
import app.kleer.playback.PlaybackController
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import app.kleer.settings.currentProfileId
import app.kleer.settings.profileIdFlow
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaIconButton
import app.kleer.ui.CinemaToast
import app.kleer.ui.toastPlace
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

/**
 * The shell's side of the feature seams: what [FeatureEnv]s reach, and the shell actions they call. Made once by
 * `BrowseShell`, which binds the actions to its navigation on every composition. Absent (null [LocalFeatureHost]) in a
 * screen shown on its own, where no feature surface is drawn at all.
 */
internal class FeatureHost(val television: Boolean, val core: CoreFacade, private val context: Context,
    val playback: PlaybackController, val model: BrowseViewModel) {
    /** Created on first use, so a build with no feature reading settings never opens the file. */
    val settings: AppSettings by lazy { AppSettingsRuntime.get(context) }
    /** Created on first use, like [settings]. */
    val secrets: SecretStore by lazy { SecretStoreRuntime.get(context) }

    init { FeatureStarter.startOnce(context, core, playback, television) }

    var recentProfile by mutableStateOf<String?>(null)
    var recent by mutableStateOf<List<app.kleer.core.MediaItem>>(emptyList())
    @Composable fun TrackTitles(details: app.kleer.core.MediaItem?) {
        val profile = env.rememberProfileId()
        LaunchedEffect(profile) { recent = emptyList(); recentProfile = profile }
        LaunchedEffect(profile, details?.type, details?.id) {
            if (details != null && !app.kleer.features.kids.KidsGate.kidsNow()) {
                recent = (listOf(details) + recent).distinctBy { it.type to it.id }.take(12)
            }
        }
    }

    // Bound by the shell.
    var openPane: (id: String, argument: String?) -> Unit = { _, _ -> }
    /** Opens [paneId] from Settings, remembering the row (`feature:<slot>\n<pane>`) for Back. */
    var openPaneFromSettings: (slotId: String, paneId: String, argument: String?) -> Unit = { _, pane, argument -> openPane(pane, argument) }
    var back: () -> Unit = {}
    var openTitle: (type: String, id: String) -> Unit = { _, _ -> }
    var play: (type: String, metaId: String, videoId: String) -> Unit = { _, _, _ -> }
    var handoff: (String, String, String, Long) -> Unit = { _, _, _, _ -> }
    var playDirect: (app.kleer.playback.DirectSource) -> Unit = {}
    var state: () -> BrowseUiState = { model.state.value }

    /** The message [FeatureEnv.showMessage] put up, shown by [FeatureToast]. */
    var message by mutableStateOf<FeatureMessage?>(null)
    /** The episode actions sheet open now ([episodeHold]). */
    var episodeSheet by mutableStateOf<EpisodeSheet?>(null)

    private open inner class Env : FeatureEnv {
        override val television get() = this@FeatureHost.television
        override val core get() = this@FeatureHost.core
        override val settings get() = this@FeatureHost.settings
        override val secrets get() = this@FeatureHost.secrets
        override val profileId get() = currentProfileId(core)
        override fun profileIds(): Flow<String> = profileIdFlow(core)
        override val playback get() = this@FeatureHost.playback
        override fun openPane(id: String, argument: String?) = this@FeatureHost.openPane(id, argument)
        override fun showMessage(text: String, undo: (() -> Unit)?) { message = FeatureMessage(text, undo) }
    }

    /** For title buttons and anything else drawn inside the shell's sections. */
    val env: FeatureEnv = Env()

    /** The env of the page shown at [route], with that route's argument. */
    fun paneEnv(route: String): FeaturePaneEnv = object : Env(), FeaturePaneEnv {
        override val argument = featurePaneArgument(route)
        override val model get() = this@FeatureHost.model
        override val state get() = this@FeatureHost.state()
        override fun back() = this@FeatureHost.back()
        override fun openTitle(type: String, id: String) = this@FeatureHost.openTitle(type, id)
        override fun play(type: String, metaId: String, videoId: String) = this@FeatureHost.play(type, metaId, videoId)
        override fun playDirect(source: app.kleer.playback.DirectSource) = this@FeatureHost.playDirect(source)
    }

    fun settingsEnv(slotId: String, rows: FeatureSettingsFocus): SettingsSlotEnv = object : Env(), SettingsSlotEnv {
        override fun openPane(id: String, argument: String?) {
            if (FeatureRegistry.pane(id) != null) openPaneFromSettings(slotId, id, argument)
        }
        override fun opener(paneId: String): Modifier = rows.row(settingsReturnKey(slotId, paneId))
    }
}

/** The feature host of the shell this composable is in; null outside the shell (desktop, a screen tested alone). */
internal val LocalFeatureHost = staticCompositionLocalOf<FeatureHost?> { null }

/** [FeatureEnv.profileId] as state. */
@Composable internal fun FeatureEnv.rememberProfileId(): String {
    val flow = remember(this) { profileIds() }
    return flow.collectAsState(profileId).value
}

/** A message from a feature; a new one (even with the same words) starts its time again. */
internal class FeatureMessage(val text: String, val undo: (() -> Unit)?)

private const val FeatureMessageMs = 6_000L

/** [FeatureEnv.showMessage]'s toast: the app's usual one, with Undo when offered. */
@Composable internal fun BoxScope.FeatureToast(host: FeatureHost, hidden: Boolean, phonePadding: PaddingValues) {
    // Over the player (or in picture-in-picture) no message shows, and one put up before does not come back after.
    if (hidden) { if (host.message != null) LaunchedEffect(Unit) { host.message = null }; return }
    val message = host.message
    LaunchedEffect(message) { if (message != null) { delay(FeatureMessageMs); if (host.message === message) host.message = null } }
    val undo = message?.undo
    CinemaToast(message != null, message?.text.orEmpty(), toastPlace(phonePadding = phonePadding), borrowsFocus = undo != null) {
        if (undo != null) CinemaButton("Undo", { host.message = null; undo() }, variant = ButtonVariant.Primary, size = ButtonSize.Compact)
        CinemaIconButton(Icons.Default.Close, "Dismiss", { host.message = null }, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
    }
}

// ---- Settings: where a feature card's rows are, for Back from the pages they open ----

internal const val FeatureSectionPrefix = "feature:"
/** The Settings section key of a slot's card. */
internal fun featureSection(slotId: String) = FeatureSectionPrefix + slotId
/** What `settingsReturn` holds for a row of slot [slotId] that opened [paneId]. */
internal fun settingsReturnKey(slotId: String, paneId: String) = "${featureSection(slotId)}\n$paneId"
/** `section in FeatureSettingsSections`: whether a Settings section is a feature card. */
internal object FeatureSettingsSections { operator fun contains(section: String) = section.startsWith(FeatureSectionPrefix) }

/** The focus requesters of feature rows in Settings, by their return key, and the restoration state they report to. */
internal class FeatureSettingsFocus {
    private val requesters = mutableMapOf<String, FocusRequester>()
    /** Settings' current `restoreRow`, and where to say whether that row holds focus. Set on every composition. */
    var restoreRow: String? = null
    var onRowFocused: (Boolean) -> Unit = {}

    /** The requester for a return key, or null when [row] is not a feature row. */
    fun requester(row: String): FocusRequester? = if (row in FeatureSettingsSections) requesters.getOrPut(row) { FocusRequester() } else null
    /** The section a feature row's return key is in. */
    fun section(row: String): String? = if (row in FeatureSettingsSections) row.substringBefore('\n') else null

    fun row(key: String): Modifier = Modifier.focusRequester(requesters.getOrPut(key) { FocusRequester() })
        .onFocusChanged { if (restoreRow == key) onRowFocused(it.isFocused) }
}

/** The section keys of the feature cards Settings shows now, in module order. Empty outside the shell. */
@Composable internal fun featureSettingsSections(focus: FeatureSettingsFocus): List<String> {
    val host = LocalFeatureHost.current ?: return emptyList()
    var shown: MutableList<String>? = null
    for (module in FeatureRegistry.modules) {
        for (slot in module.settings) androidx.compose.runtime.key(slot.id) {
            val env = remember(host, focus) { host.settingsEnv(slot.id, focus) }
            if (slot.shows(env)) (shown ?: mutableListOf<String>().also { shown = it }) += featureSection(slot.id)
        }
    }
    return shown ?: emptyList()
}

/** The card of the slot behind [section]. */
@Composable internal fun FeatureSettingsCard(section: String, focus: FeatureSettingsFocus) {
    val host = LocalFeatureHost.current ?: return
    val slot = FeatureRegistry.modules.firstNotNullOfOrNull { module -> module.settings.firstOrNull { featureSection(it.id) == section } } ?: return
    val env = remember(host, focus, slot.id) { host.settingsEnv(slot.id, focus) }
    slot.Content(env)
}

// ---- pages ----

/** The page behind a `feature:<id>` route, kept apart by [FeaturePane.id]. Unknown ids go back to the root. */
@Composable internal fun FeaturePaneContent(route: String, host: FeatureHost, onUnknown: () -> Unit) {
    val pane = remember(route) { FeatureRegistry.paneForRoute(route) }
    if (pane == null) { LaunchedEffect(route) { onUnknown() }; return }
    val env = remember(host, route) { host.paneEnv(route) }
    pane.Content(env)
}
