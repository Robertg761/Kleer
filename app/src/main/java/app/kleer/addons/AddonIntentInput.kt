package app.kleer.addons

import android.content.Intent

/** A single manifest link is accepted. Share payloads are never persisted or printed. */
object AddonIntentInput {
    fun read(intent: Intent?): String? = when (intent?.action) {
        Intent.ACTION_VIEW -> intent.dataString
        Intent.ACTION_SEND -> if (intent.type == "text/plain") intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else null
        else -> null
    }?.trim()?.takeIf { it.isNotBlank() }
}
