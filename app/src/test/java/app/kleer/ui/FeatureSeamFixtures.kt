package app.kleer.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.kleer.features.FeatureEnv
import app.kleer.features.FeatureModule
import app.kleer.features.FeaturePane
import app.kleer.features.FeaturePaneEnv
import app.kleer.features.FeaturePaneScaffold
import app.kleer.features.SettingsSlot
import app.kleer.features.SettingsSlotEnv
import app.kleer.features.TitleAction
import app.kleer.features.TitleButton
import app.kleer.features.TitleTarget

/** A test-only feature module with one of each seam: a Settings card, a page and a title page button. */
internal class SeamTestModule : FeatureModule {
    /** Whether the Settings card has anything to show. */
    var cardShown by mutableStateOf(true)
    /** What the page last saw: whether it is a television. */
    var paneSawTelevision: Boolean? = null

    override val settings = listOf(object : SettingsSlot {
        override val id = "seam-test"
        @Composable override fun shows(env: SettingsSlotEnv) = cardShown
        @Composable override fun Content(env: SettingsSlotEnv) {
            SettingsCard("Test feature") {
                CinemaListRow(PAGE_ROW, env.opener(PAGE), supporting = PAGE_ROW_SUPPORTING, icon = KleerIcons.Folder,
                    onClick = { env.openPane(PAGE) })
            }
        }
    })

    override val panes = listOf(object : FeaturePane {
        override val id = PAGE
        @Composable override fun Content(env: FeaturePaneEnv) {
            paneSawTelevision = env.television
            paneArgument = env.argument
            // Numbered once per visit and kept in the visit's saved state: a visit given back keeps its number.
            paneVisit = rememberSaveable { paneVisits++ }
            var focus by rememberSaveable { mutableStateOf("open-title") }
            FeaturePaneScaffold("Test page", env, subtitle = "A page from a test module") {
                item(key = "open-title") {
                    CinemaButton(OPEN_TITLE, { env.openTitle("movie", "top-movie-0") },
                        restorationFocus("open-title", { focus }) { focus = it })
                }
                item(key = "missing") {
                    CinemaButton(OPEN_MISSING, { env.openPane("no-such-page") }, restorationFocus("missing", { focus }) { focus = it })
                }
                item(key = "self") {
                    CinemaButton(OPEN_SELF, { env.openPane(PAGE, env.argument) }, restorationFocus("self", { focus }) { focus = it })
                }
                item(key = "argument") {
                    CinemaButton(OPEN_ARGUMENT, { env.openPane(PAGE, "b?#&") }, restorationFocus("argument", { focus }) { focus = it })
                }
            }
        }
    })

    /** How many times [onStart] ran, and what it got. */
    var starts = 0
    var startEnv: app.kleer.features.FeatureStartEnv? = null
    override fun onStart(env: app.kleer.features.FeatureStartEnv) { starts++; startEnv = env }

    /** Labels of further title buttons after "Test action" ("Download", "Play on TV"). */
    var moreActions: List<String> = emptyList()
    /** The saved number of the page visit composed last (0, 1, ... in the order visits were made). */
    var paneVisit: Int? = null
    private var paneVisits = 0
    /** What the page last saw: its argument. */
    var paneArgument: String? = "(not opened)"
    /** What the extra buttons did, by label. */
    val pressed = mutableListOf<String>()

    override val titleActions: List<TitleAction> get() = listOf<TitleAction>(object : TitleAction {
        override val key = "seam-test"
        @Composable override fun button(target: TitleTarget, env: FeatureEnv) =
            TitleButton("Test action", Icons.Default.Star, "Test action for ${target.media.name}") { env.openPane(PAGE) }
    }) + moreActions.map { label -> object : TitleAction {
        override val key = "seam-test-$label"
        @Composable override fun button(target: TitleTarget, env: FeatureEnv) =
            TitleButton(label, Icons.Default.Star, "$label ${target.media.name}") { pressed += label }
    } }

    companion object {
        const val PAGE = "seam-test-page"
        const val PAGE_ROW = "Test page"
        const val PAGE_ROW_SUPPORTING = "Opens the test page"
        const val ROW_FOCUS = "$PAGE_ROW, $PAGE_ROW_SUPPORTING"
        const val OPEN_TITLE = "Open Film 1"
        const val OPEN_MISSING = "Open a missing page"
        const val OPEN_SELF = "Open this page again"
        const val OPEN_ARGUMENT = "Open this page for b"
    }
}
