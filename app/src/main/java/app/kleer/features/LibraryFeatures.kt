package app.kleer.features

/** Library lane: the Library and what is saved or watched. */
internal object LibraryFeatures : FeatureModule {
    override val settings: List<SettingsSlot> = listOf(BrowsingSettings)
    override val filters: List<ContentFilter> = listOf(HideWatchedTitles)
    override val panes: List<FeaturePane> = listOf(RealDebridPane, RealDebridKeyPane)
}
