package app.kleer.imports

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import app.kleer.addons.AddonIntentInput

object ImportIntentInput {
    const val MIME = "application/x-bittorrent"
    @Suppress("DEPRECATION")
    fun read(intent: Intent?): ImportInput? {
        val text = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> if (intent.type == "text/plain") intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else null
            else -> null
        }?.trim()
        if (text?.startsWith("magnet:", true) == true) return ImportInput.Magnet(text)
        if (intent?.type != MIME) return null
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            else -> null
        }
        return uri?.takeIf { it.scheme == "content" }?.let { ImportInput.Document(it.toString()) }
    }
}

/** Activity-scoped and never SavedState-backed: private pending inputs survive rotation only. */
class PendingInputs : ViewModel() {
    var addon by mutableStateOf<String?>(null); private set
    var imported by mutableStateOf<ImportInput?>(null); private set
    /** A title the TV home screen's Continue watching row asked to resume, as type and id. */
    var resume by mutableStateOf<Pair<String, String>?>(null); private set
    fun consumeResume() { resume = null }
    fun accept(intent: Intent?) {
        app.kleer.account.AccountRuntime.readTvLink(intent)?.let {
            app.kleer.account.AccountRuntime.pendingTvCode.value = it
            intent?.data = null
            return
        }
        app.kleer.home.WatchNext.read(intent)?.let {
            resume = it
            intent?.removeExtra(app.kleer.home.WatchNext.EXTRA_ID)
            return
        }
        imported = ImportIntentInput.read(intent)
        addon = if (imported == null) AddonIntentInput.read(intent)?.takeUnless {
            it.startsWith("content:", true) || it.startsWith("file:", true)
        } else null
        intent?.data = null
        intent?.removeExtra(Intent.EXTRA_TEXT)
        intent?.removeExtra(Intent.EXTRA_STREAM)
        intent?.clipData = null
    }
    fun consumeAddon() { addon = null }
    fun consumeImport() { imported = null }
}
