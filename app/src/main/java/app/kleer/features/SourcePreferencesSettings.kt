package app.kleer.features

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import app.kleer.browse.QualityCeiling
import app.kleer.browse.ReleaseKind
import app.kleer.browse.SizeLimit
import app.kleer.browse.SourcePreferences
import app.kleer.ui.ChoiceRow
import app.kleer.ui.KleerIcons
import app.kleer.ui.SettingsCard

/** Names of the rows, shared by the card and its tests. */
internal object SourcePreferenceNames {
    const val CARD = "Sources"
    const val QUALITY = "Highest quality"
    const val SIZE = "Largest file"
    const val KIND = "Preferred release"
    const val NO_PREFERENCE = "No preference"
    const val FOOTER = "Used when Play picks a source by itself. A source that starts at once still comes before " +
        "a slower one inside your limits, and a series you are already watching keeps its release. " +
        "The source list still shows everything."
}

/** The viewer's source preferences ([SourcePreferences]): three choices, each a sheet of radio rows. */
internal object SourcePreferencesSettings : SettingsSlot {
    override val id = "source-preferences"
    @Composable override fun Content(env: SettingsSlotEnv) {
        val values by env.settings.values.collectAsState()
        val prefs = remember(values) { SourcePreferences.current(env.settings) }
        fun store(next: SourcePreferences) = SourcePreferences.store(env.settings, next)
        SettingsCard(SourcePreferenceNames.CARD, footer = SourcePreferenceNames.FOOTER) {
            ChoiceRow(SourcePreferenceNames.QUALITY, prefs.ceiling, QualityCeiling.entries.map { it.label to it }, KleerIcons.Movie) {
                store(prefs.copy(ceiling = it))
            }
            ChoiceRow(SourcePreferenceNames.SIZE, prefs.size, SizeLimit.entries.map { it.label to it }, KleerIcons.Download) {
                store(prefs.copy(size = it))
            }
            ChoiceRow(SourcePreferenceNames.KIND, prefs.kind,
                listOf<Pair<String, ReleaseKind?>>(SourcePreferenceNames.NO_PREFERENCE to null) + ReleaseKind.entries.map { it.label to it },
                KleerIcons.VideoLibrary) { store(prefs.copy(kind = it)) }
        }
    }
}
