package app.kleer.addons

import android.content.Context
import app.kleer.core.CoreFacade
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

/** One native runtime per process; rotation must not close or recreate the core. */
object AddonRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startup: RetryableStartup<CoreFacade>? = null
    private val firstSession = AtomicReference<CoreFacade?>()

    /** A new installation has no core directory. Check before the first read creates it, even on older versions
     * that had no welcome screen. Claim once per process so recreating the activity cannot bring it back. */
    internal fun takeFirstLaunch(core: CoreFacade) = firstSession.compareAndSet(core, null)

    @Synchronized fun core(context: Context, retryFailed: Boolean = false): Deferred<CoreFacade> {
        val owner = startup ?: RetryableStartup(scope) {
            val app = context.applicationContext
            val fresh = !app.noBackupFilesDir.resolve("kleer-core").exists()
            CoreFacade.open(app).also { if (fresh) firstSession.set(it) }
        }.also { startup = it }
        return owner.get(retryFailed)
    }
}

internal class RetryableStartup<T>(private val scope: CoroutineScope, private val open: suspend () -> T) {
    private var opening: Deferred<T>? = null
    @Synchronized fun get(retryFailed: Boolean = false): Deferred<T> {
        // Failed async opens are cancelled/completed. Never replace an in-flight or successful owner.
        if (retryFailed && opening?.isCancelled == true) opening = null
        return opening ?: scope.async { open() }.also { opening = it }
    }
}
