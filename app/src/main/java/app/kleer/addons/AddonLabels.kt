package app.kleer.addons

import app.kleer.core.SafeDiagnostics

/** Labels are public display text, so redact pasted links before rendering the editor. */
internal fun safeAddonLabelInput(value: String): String = SafeDiagnostics.displayText(value)
    .replace(Regex("\\s+"), " ").take(60)
