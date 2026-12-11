package app.kleer.features.kids

import app.kleer.settings.AppSettings
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Title requests from outside the browse lists (a link, Google TV search, Continue watching on the TV home screen, a
 * play-on-TV command): in a kids profile a title that is not allowed (rating unknown or above the limit) is refused
 * with a plain message instead of opening. One function for the shell and other lanes to call: [refuses].
 */
internal object KidsGate {
    const val Refusal = "This title isn't available in this profile."
    @Volatile private var settings: AppSettings? = null
    @Volatile private var profile: () -> String = { "guest" }
    @Volatile private var lookup: CertificationLookup? = null
    private val refusals = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** The words to show when a request was refused (the shell shows them as its usual message). */
    val messages: SharedFlow<String> = refusals.asSharedFlow()

    const val NotForKids = "This isn't available in a kids profile."
    const val Starting = "One moment: Kleer is still starting."

    fun install(settings: AppSettings?, profile: () -> String, lookup: CertificationLookup?) {
        this.settings = settings; this.profile = profile; this.lookup = lookup
        // A phone's Play on TV or Open is answered with the same refusal, before anything opens on the TV.
        app.kleer.features.TvLinkCommands.commandGate = if (settings == null) { { null } } else { command -> commandRefusal(command) }
        // Real-Debrid files carry no rating: a kids profile never sees the section (nor before the settings are read).
        app.kleer.features.RealDebridSection.rule = if (settings == null) { { true } }
            else { profile -> settings.loaded.value && !KidsRuntime.isKids(settings, profile) }
    }

    /** Downloads (device-wide, every profile's) that the profile watching now may see and play. */
    fun downloads(records: List<app.kleer.features.DownloadRecord>): List<app.kleer.features.DownloadRecord> =
        if (settings == null) records else records.filter { shows(it.type, it.metaId) }

    /** The answer a paired phone gets for [command] in the profile watching now, or null to let it through. */
    fun commandRefusal(command: app.kleer.features.TvCommand): app.kleer.features.TvReply? = when (command) {
        is app.kleer.features.TvCommand.Open -> refusal(command.type, command.id)
        // The video must be the title itself or one of its episodes: an allowed title cannot carry another one.
        is app.kleer.features.TvCommand.Play -> if (!videoBelongs(command.id, command.videoId ?: command.id)) Refusal else refusal(command.type, command.id)
        else -> null
    }?.let { app.kleer.features.TvReply(false, it) }

    /** True when [videoId] is the title [id] itself or one of its episodes (`id:season:episode`). */
    fun videoBelongs(id: String, videoId: String): Boolean = videoId == id || videoId.startsWith("$id:")

    /** Waits until it is known whether the profile watching now is a kids profile (for requests at cold start). */
    suspend fun awaitReady() { settings?.awaitLoaded() }

    /**
     * True when the profile watching now is a kids profile, or when that is not known yet (settings not read):
     * imports, addons and the account are closed to it.
     */
    fun kidsNow(): Boolean {
        val s = settings ?: return false
        if (!s.loaded.value) return true
        return KidsRuntime.isKids(s, profile())
    }

    /** Like [refuses] for tools a kids profile may not use (imports, addons, the account): true and a message when closed. */
    fun refusesTool(): Boolean {
        if (!kidsNow()) return false
        refusals.tryEmit(if (settings?.loaded?.value == false) Starting else NotForKids)
        return true
    }

    /**
     * [state] with its library (Continue watching, Library) cut to what the profile watching now may open; untouched
     * outside a kids profile. [lookups] only makes a composable read it again when certifications arrive.
     */
    fun library(state: app.kleer.browse.BrowseUiState, @Suppress("UNUSED_PARAMETER") lookups: Int): app.kleer.browse.BrowseUiState =
        if (!kidsNow()) state else state.copy(library = state.library.filter { shows(it.type, it.id) })

    /** Whether a library entry (Continue watching, Library) is shown in the profile now; no message. */
    fun shows(type: String, id: String): Boolean = refusal(type, id) == null

    /** True (and the message is sent) when the profile watching now may not open this title. */
    fun refuses(type: String, id: String): Boolean {
        val words = refusal(type, id) ?: return false
        refusals.tryEmit(words)
        return true
    }

    /** The refusal's words, or null when the title may open. Before the settings are read every title is refused ([Starting]). */
    fun refusal(type: String, id: String): String? {
        val s = settings ?: return null
        val l = lookup ?: return null
        // Before the settings are read nobody knows whether this is a kids profile: refuse rather than guess.
        if (!s.loaded.value) return Starting
        return if (kidsAllows(s, profile(), l, type, id)) null else Refusal
    }

    /** Asks for the certifications of titles shown outside the filtered lists (Continue watching, Library). */
    suspend fun want(items: Collection<Pair<String, String>>) {
        val l = lookup ?: return
        val missing = items.filter { (type, id) -> l.known(type, id) == null }
        if (missing.isNotEmpty() && kidsNow()) runCatching { l.request(missing) }
    }
    /** Emits when certifications arrive. */
    val lookupChanges: kotlinx.coroutines.flow.Flow<Unit> get() = lookup?.changes ?: kotlinx.coroutines.flow.emptyFlow()
}
