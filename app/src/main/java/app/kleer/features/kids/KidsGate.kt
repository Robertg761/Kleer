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

    fun install(settings: AppSettings?, profile: () -> String, lookup: CertificationLookup?) {
        this.settings = settings; this.profile = profile; this.lookup = lookup
    }

    /** True (and the message is sent) when the profile watching now may not open this title. */
    fun refuses(type: String, id: String): Boolean {
        val words = refusal(type, id) ?: return false
        refusals.tryEmit(words)
        return true
    }

    /** The refusal's words, or null when the title may open. Before the settings are read a title is refused only in a kids profile (unknown = false). */
    fun refusal(type: String, id: String): String? {
        val s = settings ?: return null
        val l = lookup ?: return null
        return if (kidsAllows(s, profile(), l, type, id)) null else Refusal
    }
}
