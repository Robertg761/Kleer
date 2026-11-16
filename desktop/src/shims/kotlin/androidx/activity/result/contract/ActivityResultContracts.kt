package androidx.activity.result.contract

import android.net.Uri

abstract class ActivityResultContract<I, O> internal constructor() { internal abstract fun run(input: I): O }

object ActivityResultContracts {
    /** Opens the desktop file chooser; the MIME types narrow it to .torrent files when one of them is a torrent type. */
    class OpenDocument : ActivityResultContract<Array<String>, Uri?>() {
        override fun run(input: Array<String>): Uri? = app.kleer.desktop.FileChooser.open(
            title = "Open torrent", extensions = if (input.any { "torrent" in it }) listOf("torrent") else emptyList())?.let(Uri::fromFile)
    }
}

fun <I, O> runContract(contract: ActivityResultContract<I, O>, input: I): O = contract.run(input)
