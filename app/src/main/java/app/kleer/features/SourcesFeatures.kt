package app.kleer.features

import app.kleer.browse.SourcePreferencesRuntime

/** Sources lane: addons, sources and source choice. */
internal object SourcesFeatures : FeatureModule {
    override val settings: List<SettingsSlot> = listOf(SourcePreferencesSettings)
    /** Play's ranking reads the viewer's source preferences from this device's settings from now on. */
    override fun onStart(env: FeatureStartEnv) = SourcePreferencesRuntime.bind(env.settings)
}
