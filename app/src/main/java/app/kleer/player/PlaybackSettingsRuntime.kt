package app.kleer.player

import android.content.Context
import app.kleer.core.CoreFacade
import app.kleer.playback.PlaybackRuntime
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** One settings file, DataStore, collector and owner scope for the application process.
 * Access from Main.immediate; obtaining the controller does not create an engine or a view. */
internal object PlaybackSettingsRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var owner: PlaybackSettingsCoordinator? = null

    fun coordinator(context: Context, core: CoreFacade): PlaybackSettingsCoordinator {
        owner?.let { return it }
        val application = context.applicationContext
        val controller = PlaybackRuntime.controller(application, core)
        val store = DataStorePlaybackPreferenceStore(createPlaybackPreferenceDataStore(
            File(application.filesDir, "datastore/playback.preferences_pb"),
            // DataStore reads, writes and syncs in the scope it is given: keep that off the UI thread.
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ))
        val preferences = controller.state.map { it.preferences }
            .distinctUntilChanged()
        return PlaybackSettingsCoordinator(
            scope, preferences, { controller.state.value.preferences },
            controller::updatePreferences, store::load, store::save,
        ).also { owner = it }
    }
}
