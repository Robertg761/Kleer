package app.kleer.features

import app.kleer.features.keys.ServiceKeysSettings
import app.kleer.features.ratings.RatingsLine
import app.kleer.features.ratings.TitleFacts
import java.io.File

/** Title page lane: a title's page and its actions. */
internal object TitlePageFeatures : FeatureModule, TitleFactsSource {
    override val settings: List<SettingsSlot> = listOf(ServiceKeysSettings)
    override val titleFacts: List<TitleFactLine> = listOf(RatingsLine)
    override fun onStart(env: FeatureStartEnv) { TitleFacts.useFolder(File(env.context.cacheDir, "title-facts")) }
}
