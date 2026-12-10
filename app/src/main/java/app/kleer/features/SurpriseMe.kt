package app.kleer.features

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import app.kleer.core.LibraryEntry
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaIconButton
import app.kleer.ui.LocalTelevision
import kotlin.random.Random

/** The words shown when the Library has nothing left to pick from. */
internal const val NothingUnwatched = "Nothing unwatched in your Library"

/** Where "Surprise me" draws its randomness: tests put a seeded one here. */
internal object SurpriseRandom {
    @Volatile var random: Random = Random.Default
}

/** Material Symbols "shuffle" (Apache-2.0), 24 dp. */
private val ShuffleIcon: ImageVector by lazy {
    ImageVector.Builder("Shuffle", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(PathParser().parsePathString("M10.59,9.17L5.41,4 4,5.41l5.17,5.17 1.42,-1.41zM14.5,4l2.04,2.04L4,18.59 5.41,20 17.96,7.46 20,9.5L20,4h-5.5zM14.83,13.41l-1.41,1.41 3.13,3.13L14.5,20L20,20v-5.5l-2.04,2.04 -3.13,-3.13z").toNodes(),
            fill = SolidColor(Color.Black))
    }.build()
}

/**
 * The Library's "Surprise me": opens the title page of one unwatched title ([SurprisePicker]), within the Library's
 * Movies or Series chip when one is chosen. It never starts playing. With nothing to pick it says so.
 */
@Composable internal fun SurpriseMeButton(library: List<LibraryEntry>, libraryFilter: String, onOpen: (String, String) -> Unit,
    modifier: Modifier = Modifier) {
    val host = LocalFeatureHost.current
    // The last picks, newest last: kept with the Library's own saved state, so a title page and Back keep them.
    var recent by rememberSaveable { mutableStateOf("") }
    val pick: () -> Unit = {
        val last = recent.split('\n').filter { it.isNotEmpty() }
        val picked = SurprisePicker.pick(library, SurprisePicker.typeOf(libraryFilter), last, SurpriseRandom.random)
        if (picked == null) host?.env?.showMessage(NothingUnwatched)
        else {
            recent = SurprisePicker.remember(last, picked).joinToString("\n")
            onOpen(picked.type, picked.id)
        }
    }
    // TV: an icon with its name for the screen reader, so the Library's chips row stays one line.
    if (LocalTelevision.current) CinemaIconButton(ShuffleIcon, "Surprise me", pick, modifier, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
    else CinemaButton("Surprise me", pick, modifier, variant = ButtonVariant.Ghost, size = ButtonSize.Compact, icon = ShuffleIcon)
}
