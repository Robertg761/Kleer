package app.kleer.features

import app.kleer.features.keys.ServiceKeysSettings
import app.kleer.features.ratings.RatingsLine
import app.kleer.features.ratings.TitleFacts
import app.kleer.features.series.FilmSeries
import app.kleer.features.series.FilmSeriesShelf
import app.kleer.features.trailers.TrailerAction
import app.kleer.features.trailers.TrailerPage
import java.io.File

/** Title page lane: a title's page and its actions. */
internal object TitlePageFeatures : FeatureModule, TitleFactsSource, TitleShelvesSource {
    override val settings: List<SettingsSlot> = listOf(ServiceKeysSettings)
    override val panes: List<FeaturePane> = listOf(TrailerPage)
    override val titleActions: List<TitleAction> = listOf(TrailerAction)
    override val titleFacts: List<TitleFactLine> = listOf(RatingsLine)
    override val titleShelves: List<TitleShelf> = listOf(FilmSeriesShelf)
    override fun onStart(env: FeatureStartEnv) {
        TitleFacts.useFolder(File(env.context.cacheDir, "title-facts"))
        FilmSeries.useFolder(File(env.context.cacheDir, "film-series"))
    }
}
