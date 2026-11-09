package app.kleer.playback

import java.util.Locale

/** Where a Kleer-rendered subtitle comes from, in menu and automatic-choice order. */
internal enum class SubtitleTier { SOURCE, TORRENT, ADDON }

internal val ExternalSubtitle.tier: SubtitleTier get() = subtitleTier(id)

internal fun subtitleTier(id: String): SubtitleTier = when {
    id.startsWith("stream:") -> SubtitleTier.SOURCE
    id.startsWith("torrent:") -> SubtitleTier.TORRENT
    else -> SubtitleTier.ADDON
}

/**
 * Source subtitles first as the source listed them, then files inside the torrent, then addon subtitles.
 * Torrent and addon entries are ordered by remembered language (its regional variant first), device language,
 * then language name; the sort is stable, so each language keeps the torrent match ranking or the addon's own ranking.
 */
internal fun orderExternalSubtitles(subtitles: List<ExternalSubtitle>, preferred: String?,
    deviceLanguage: String = Locale.getDefault().language): List<ExternalSubtitle> {
    val comparator = compareByDescending<ExternalSubtitle> { preferred != null && sameVariant(it.language, preferred) }
        .thenByDescending { preferred != null && sameLanguage(it.language, preferred) }
        .thenByDescending { sameLanguage(it.language, deviceLanguage) }
        .thenBy { languageDisplayName(it.language) ?: "￿" }
    return subtitles.filter { it.tier == SubtitleTier.SOURCE } +
        subtitles.filter { it.tier == SubtitleTier.TORRENT }.sortedWith(comparator) +
        subtitles.filter { it.tier == SubtitleTier.ADDON }.sortedWith(comparator)
}

/** Menu labels for [ordered]: "English · Source", "English · SDH · Torrent", "French · Addon", numbered when equal. */
internal fun externalSubtitleLabels(ordered: List<ExternalSubtitle>, locale: Locale = Locale.getDefault()): List<String> =
    disambiguateLabels(ordered.map { subtitle ->
        if (subtitle.tier == SubtitleTier.TORRENT) {
            // A file without a recognisable language is named by its file name, never "Unknown language (7)".
            val known = languageDisplayName(subtitle.language, locale) != null
            val description = TrackDescription(TrackKind.TEXT, language = subtitle.language.takeIf { known },
                label = if (known) null else subtitle.name?.let(::fileLabel), forced = subtitle.forced, hearingImpaired = subtitle.hearingImpaired)
            "${trackLabel(description, locale)} · Torrent"
        } else {
            val language = languageDisplayName(subtitle.language, locale)
                ?: subtitle.language.takeIf { it.isNotBlank() && it.length <= 32 } ?: "Unknown language"
            if (subtitle.tier == SubtitleTier.SOURCE) "$language · Source" else "$language · Addon"
        }
    })

/** A torrent's file name as a label: no control or bidi formatting characters, at most 40 characters. */
internal fun fileLabel(name: String): String? {
    val clean = name.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim()
    val end = if (clean.length > 40 && Character.isHighSurrogate(clean[39])) 39 else minOf(clean.length, 40)
    return clean.substring(0, end).trim().takeIf { it.isNotEmpty() }
}

/** Automatic attempts per tier: slow torrent reads cannot use up the tries an addon subtitle needs. */
internal const val MAX_AUTOMATIC_TRIES_PER_TIER = 3

/**
 * The subtitle to show automatically in [preferred]: source, then torrent, then addon subtitles, skipping forced
 * files (signs only), those already [tried] and tiers tried [MAX_AUTOMATIC_TRIES_PER_TIER] times. Within a tier, in
 * list order: full subtitles in the preferred regional variant ("zh-Hant", "pt-BR"), then in the base language,
 * then SDH ones the same way. After a torrent file failed ([torrentFailed]: usually a slow swarm), the other
 * torrent files wait until no addon subtitle is left.
 */
internal fun automaticExternalCandidate(subtitles: List<ExternalSubtitle>, preferred: String, tried: Set<String>,
    torrentFailed: Boolean = false): ExternalSubtitle? {
    val tiers = if (torrentFailed) SubtitleTier.entries.sortedBy { it == SubtitleTier.TORRENT } else SubtitleTier.entries
    return tiers.firstNotNullOfOrNull { tier ->
        if (tried.count { subtitleTier(it) == tier } >= MAX_AUTOMATIC_TRIES_PER_TIER) return@firstNotNullOfOrNull null
        subtitles.filter { it.tier == tier && !it.forced && it.id !in tried && sameLanguage(it.language, preferred) }
            .minWithOrNull(compareBy<ExternalSubtitle> { it.hearingImpaired }.thenBy { !sameVariant(it.language, preferred) })
    }
}

/**
 * Adds an addon emission to the current list; nothing is ever removed and source/torrent entries keep their
 * place. Unranked (the first request) keeps first-seen order. Ranked (the request with the video hash) puts
 * the new emission first, so hash-matched results lead, and keeps earlier entries after them.
 */
internal fun mergeAddonSubtitles(current: List<ExternalSubtitle>, latest: List<ExternalSubtitle>, ranked: Boolean): List<ExternalSubtitle> {
    if (!ranked) return (current + latest).distinctBy { it.url }
    val fixed = current.filter { it.tier != SubtitleTier.ADDON } + latest.filter { it.tier != SubtitleTier.ADDON }
    return (fixed + latest.filter { it.tier == SubtitleTier.ADDON } + current.filter { it.tier == SubtitleTier.ADDON }).distinctBy { it.url }
}

/** "addon:<key>:<id>" (SubtitleResolver) → key. */
internal fun addonKeyOf(subtitle: ExternalSubtitle): String? =
    subtitle.id.takeIf { subtitle.tier == SubtitleTier.ADDON && it.startsWith("addon:") }?.removePrefix("addon:")
        ?.substringBefore(':')?.takeIf { it.isNotEmpty() }

/** True once [latest] holds answers from the addon that provided [active]: the one upgrade check can run. */
internal fun addonAnswered(latest: List<ExternalSubtitle>, active: ExternalSubtitle?): Boolean {
    val key = active?.let(::addonKeyOf) ?: return false
    return latest.any { addonKeyOf(it) == key }
}

/**
 * After the request with the video hash: that addon's new first non-forced subtitle in [preferred], when it
 * differs from [active]. Only for an automatic choice from the same addon (an addon that ignores the hash
 * cannot cause a swap), with no manual subtitle choice and no timing adjustment. Null otherwise.
 */
internal fun hashUpgrade(latest: List<ExternalSubtitle>, active: ExternalSubtitle?, activeAutomatic: Boolean, manualChoice: Boolean,
    delayMs: Long, preferred: String?): ExternalSubtitle? {
    if (active == null || !activeAutomatic || manualChoice || delayMs != 0L || preferred == null) return null
    val key = addonKeyOf(active) ?: return null
    val best = latest.firstOrNull { addonKeyOf(it) == key && !it.forced && sameLanguage(it.language, preferred) } ?: return null
    return best.takeIf { it.url != active.url }
}
