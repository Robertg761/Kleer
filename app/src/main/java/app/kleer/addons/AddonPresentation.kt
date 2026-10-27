package app.kleer.addons

import java.util.Locale
import kotlin.math.abs

/** Human wording for manifest vocabulary. Unknown values are shown capitalised, never as raw schema tokens. */
internal fun resourceLabel(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
    "catalog" -> "Catalogs"
    "stream" -> "Streams"
    "subtitles" -> "Subtitles"
    "meta" -> "Details"
    "addon_catalog" -> "Providers"
    else -> friendly(raw)
}

internal fun typeLabel(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
    "movie" -> "Movies"
    "series" -> "Series"
    "channel" -> "Channels"
    "tv" -> "TV"
    "anime" -> "Anime"
    else -> friendly(raw)
}

internal fun catalogSummary(count: Int): String = when (count) {
    0 -> "No catalogs"
    1 -> "1 catalog"
    else -> "$count catalogs"
}

/** One quiet line under an installed addon's name: state only when off, then catalogs and content types. */
internal fun addonSummary(enabled: Boolean, catalogs: Int, types: List<String>): String =
    (listOfNotNull("Off".takeIf { !enabled }, catalogSummary(catalogs)) + types.map(::typeLabel).distinct()).joinToString(" · ")

/** Stable per provider name, so every configuration of one provider shares a tint. */
internal fun addonHue(name: String): Float = (abs(name.trim().lowercase(Locale.ROOT).hashCode().toLong()) % 360L).toFloat()

internal fun addonInitial(name: String): String =
    safeAddonText(name).firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"

private fun friendly(raw: String): String = safeAddonText(raw).trim().replace('_', ' ').take(24)
    .replaceFirstChar { it.titlecase(Locale.ROOT) }.ifBlank { "Other" }
