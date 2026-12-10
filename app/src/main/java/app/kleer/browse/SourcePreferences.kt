package app.kleer.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.settings.AppSettings

/**
 * The kind of release a source's name says it is, for the viewer's preferred kind ([SourcePreferences.kind]). Only
 * the well-known scene tags are read: "REMUX"/"BDRemux", "BluRay"/"Blu-ray"/"BDRip"/"BRRip", "WEB-DL"/"WEBRip"/"WEB".
 */
enum class ReleaseKind(val label: String) { REMUX("Remux"), BLURAY("Blu-ray"), WEB("WEB") }

private val remuxPattern = Regex("""(?<![\p{L}\p{N}])(?:bd|uhd)?remux(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
private val bluRayPattern = Regex("""(?<![\p{L}\p{N}])(?:blu[\s._-]?ray|bdrip|brrip)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
private val webPattern = Regex("""(?<![\p{L}\p{N}])web[\s._-]?(?:dl|rip)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
/** A bare "WEB" counts only in capitals, as release names write it ("1080p.WEB.h264"); "web" in prose does not. */
private val bareWebPattern = Regex("""(?<![\p{L}\p{N}])WEB(?![\p{L}\p{N}])""")

/** What kind of release [text] names, or null when it names none. A remux is also a Blu-ray release: Remux wins. */
internal fun parseReleaseKind(text: String): ReleaseKind? = when {
    remuxPattern.containsMatchIn(text) -> ReleaseKind.REMUX
    bluRayPattern.containsMatchIn(text) -> ReleaseKind.BLURAY
    webPattern.containsMatchIn(text) || bareWebPattern.containsMatchIn(text) -> ReleaseKind.WEB
    else -> null
}

/** Highest quality Play picks by itself. [rank] is [StreamQuality.resolutionRank]'s scale; null: no limit. */
enum class QualityCeiling(val label: String, val rank: Int?) {
    NONE("No limit", null), UHD("4K", 5), FHD("1080p", 3), HD("720p", 2)
}

/**
 * Largest file Play picks by itself. One choice with two numbers: an episode is a quarter of a film's length or less,
 * so one number would either never matter for episodes or rule out most films. Bytes as addons print them (1 GB = 10^9).
 */
enum class SizeLimit(val label: String, val filmBytes: Long?, val episodeBytes: Long?) {
    NONE("No limit", null, null),
    LARGE("Films 40 GB, episodes 10 GB", 40 * GB, 10 * GB),
    MEDIUM("Films 20 GB, episodes 5 GB", 20 * GB, 5 * GB),
    SMALL("Films 8 GB, episodes 2 GB", 8 * GB, 2 * GB),
    SMALLEST("Films 4 GB, episodes 1 GB", 4 * GB, 1 * GB);
    fun bytesFor(type: String): Long? = if (type == "series") episodeBytes else filmBytes
}
private const val GB = 1_000_000_000L

/**
 * The viewer's source preferences on this device, as one value: what Play picks by itself, never what the viewer picks
 * from the source list. Read it with [current] (settings given) or [SourcePreferencesRuntime.live] (the ranking's own).
 *
 * The order Play ranks sources in ([rankedSources]) when any preference is set:
 * 1. How soon it starts ([sourceTier]): instant, then other links and torrents, then ones that must be downloaded.
 * 2. What a source is: a real release in a language the viewer wants, then one made for another market
 *    ([RankedSource.foreign]), then a cinema recording, then a file far too small to be the title. So a release in the
 *    viewer's language over the limits still comes before a foreign one inside them.
 * 3. Inside the quality ceiling and the size limit before outside them. A source of unknown resolution or size is
 *    inside. Outside, the closest comes first: the least above the ceiling, then the least over the size limit.
 * 4. Higher resolution first.
 * 5. The preferred kind of release first (so it decides between sources of the same resolution, never for a lower one).
 * 6. Today's picture score ([sourceScore]): HDR, codec, seeders. Ties keep provider and arrival order.
 * With every preference at its default the order is exactly the one Play used before preferences existed.
 *
 * After ranking, [bestSource] still keeps a series on the previous episode's release (its binge group) when that is
 * as quick to start, and the source a video was last played from ([rememberedSource]) is still started again first:
 * both are the viewer's own earlier choice, which these preferences never override.
 */
@Immutable data class SourcePreferences(val ceiling: QualityCeiling = QualityCeiling.NONE,
    val size: SizeLimit = SizeLimit.NONE, val kind: ReleaseKind? = null) {
    val isDefault: Boolean get() = this == Default

    companion object {
        val Default = SourcePreferences()
        internal val CeilingKey = stringPreferencesKey("source_quality_ceiling")
        internal val SizeKey = stringPreferencesKey("source_size_limit")
        internal val KindKey = stringPreferencesKey("source_preferred_kind")

        @Volatile private var cache: Pair<Preferences, SourcePreferences>? = null

        /** The preferences [settings] hold now: three reads of memory, cached while nothing in the file changed. */
        internal fun current(settings: AppSettings): SourcePreferences {
            val values = settings.values.value
            cache?.let { (seen, prefs) -> if (seen === values) return prefs }
            fun text(key: Preferences.Key<String>) = settings.raw(values, key) as? String
            val prefs = SourcePreferences(
                QualityCeiling.entries.firstOrNull { it.name == text(CeilingKey) } ?: QualityCeiling.NONE,
                SizeLimit.entries.firstOrNull { it.name == text(SizeKey) } ?: SizeLimit.NONE,
                ReleaseKind.entries.firstOrNull { it.name == text(KindKey) })
            cache = values to prefs
            return prefs
        }

        /** Stores [prefs] in [settings]; a default is removed rather than written. */
        internal fun store(settings: AppSettings, prefs: SourcePreferences) {
            settings.set(CeilingKey, prefs.ceiling.takeIf { it != QualityCeiling.NONE }?.name)
            settings.set(SizeKey, prefs.size.takeIf { it != SizeLimit.NONE }?.name)
            settings.set(KindKey, prefs.kind?.name)
        }
    }
}

/** The settings Play's ranking reads its preferences from: the app's own, bound when the shell first shows. */
internal object SourcePreferencesRuntime {
    @Volatile private var settings: AppSettings? = null
    /** Binds [settings] (null: no preferences, every default). Tests bind their own and unbind after. */
    fun bind(settings: AppSettings?) { this.settings = settings }
    /** The preferences now: a read of memory. Defaults until bound. */
    fun live(): SourcePreferences = settings?.let(SourcePreferences::current) ?: SourcePreferences.Default
    /** The preferences as they change, for a screen that shows them at work (the source list follows a change). */
    @Composable fun observed(): SourcePreferences {
        val bound = settings ?: return SourcePreferences.Default
        val values by bound.values.collectAsState()
        return remember(bound, values) { SourcePreferences.current(bound) }
    }
}

/** True when [source] is inside [prefs]' quality ceiling and size limit for a title of [type]. */
internal fun SourcePreferences.allows(quality: StreamQuality, type: String): Boolean =
    overCeiling(quality) == 0 && overSize(quality, type) == 0L

private fun SourcePreferences.overCeiling(quality: StreamQuality): Int =
    ceiling.rank?.let { (quality.resolutionRank - it).coerceAtLeast(0) } ?: 0

private fun SourcePreferences.overSize(quality: StreamQuality, type: String): Long {
    val limit = size.bytesFor(type) ?: return 0
    val bytes = quality.sizeBytes ?: return 0 // An unknown size never rules a source out.
    return (bytes - limit).coerceAtLeast(0)
}

/** Step 2 of [SourcePreferences]' order: 0 a real release in a wanted language, 1 foreign, 2 a cam, 3 tiny. */
private fun standing(source: RankedSource): Int {
    val q = source.display.quality
    return when { q.tiny -> 3; q.lowQuality -> 2; source.foreign -> 1; else -> 0 }
}

/** Ranking keys worked out once per source, not once per comparison. */
private class Keyed(val source: RankedSource, val tier: Int, val standing: Int, val overRank: Int, val overBytes: Long,
    val resolution: Int, val preferred: Boolean, val score: Int) {
    val outside: Boolean get() = overRank > 0 || overBytes > 0
}

private val preferredOrder = compareByDescending<Keyed> { it.tier }.thenBy { it.standing }.thenBy { it.outside }
    .thenBy { it.overRank }.thenBy { it.overBytes }.thenByDescending { it.resolution }
    .thenByDescending { it.preferred }.thenByDescending { it.score }

/**
 * [playable] in [prefs]' order (see [SourcePreferences]); sources outside the limits come back marked
 * ([RankedSource.outsideLimits]) for the list's badge. With default preferences, [today] decides alone.
 */
internal fun orderSources(playable: List<RankedSource>, prefs: SourcePreferences, today: Comparator<RankedSource>): List<RankedSource> {
    if (prefs.isDefault) return playable.sortedWith(today)
    val keyed = ArrayList<Keyed>(playable.size)
    for (source in playable) {
        val q = source.display.quality
        keyed += Keyed(source, sourceTier(source.display), standing(source), prefs.overCeiling(q),
            prefs.overSize(q, source.group.type), q.resolutionRank, prefs.kind != null && q.releaseKind == prefs.kind,
            sourceScore(source.display, source.foreign))
    }
    keyed.sortWith(preferredOrder)
    return keyed.map { key ->
        val s = key.source
        if (key.outside) RankedSource(s.group, s.index, s.stream, s.display, s.foreign, outsideLimits = true) else s
    }
}
