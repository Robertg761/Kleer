package app.kleer.addons

import android.content.Context
import app.kleer.core.CoreFacade
import kotlinx.coroutines.*

/** One native runtime per process; rotation must not close or recreate the core. */
object AddonRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var opening: Deferred<CoreFacade>? = null
    @Synchronized fun core(context: Context): Deferred<CoreFacade> = opening ?: scope.async {
        CoreFacade.open(context.applicationContext)
    }.also { opening = it }
}
