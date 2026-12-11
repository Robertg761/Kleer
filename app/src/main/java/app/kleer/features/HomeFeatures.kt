package app.kleer.features

/** Home lane: the Home screen, its rows and its hero. */
internal object HomeFeatures : FeatureModule {
    override val settings: List<SettingsSlot> = listOf(HomeRowsSettings)
    override val panes: List<FeaturePane> = listOf(HomeRowsPage, UpcomingPage)
    // Rows other Home features add go before HomeRowsArrangement (it runs after every transform anyway).
    override val homeRows: List<HomeRowsTransform> = listOf(HistoryRows, UpcomingRows, HomeRowsArrangement)

    override fun onStart(env: FeatureStartEnv) {
        HistoryRowsStore.installed.compareAndSet(null, HistoryRowsStore(java.io.File(env.context.filesDir, "history-rows")))
        UpcomingStore.installed.compareAndSet(null, UpcomingStore(java.io.File(env.context.filesDir, "upcoming")))
    }
}
