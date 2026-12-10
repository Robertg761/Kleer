package app.kleer.platform

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Where the TV's search and the remote's microphone reach Kleer: a result chosen in the TV's search, "search for X
 * on Kleer" and "play X on Kleer". It shows nothing: it reads the request, passes it on, and brings Kleer's own
 * screen forward (started, or the one already running), so Back and the recent apps behave as they always have.
 */
class PlatformEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            SearchIntents.read(intent)?.let(PlatformInbox::post)
            runCatching {
                startActivity(Intent().setClassName(this, "app.kleer.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
        finish()
    }
}
