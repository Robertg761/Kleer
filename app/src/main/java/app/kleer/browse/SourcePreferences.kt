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
 * the well-known scene tags are read: "REMUX"/"BDRemux", "BluRay"/"Blu-ray"/"BDRip"/"BRRip"/"BR-Rip", anime's "BD"
 * before a resolution ("BD 1080p"), "WEB-DL"/"WEBRip", and a bare "WEB" only after a resolution on the same line
 * ("1080p.WEB.h264"; not "DARK.WEB.S01E01" or an addon called "WEB Player"). A full disc ("COMPLETE.BLURAY", "BD50",
 * "BDMV") is not a Blu-ray release here: it is left unrecognised.
 */
enum class ReleaseKind(val label: String) { REMUX("Remux"), BLURAY("Blu-ray"), WEB("WEB") }

private val remuxPattern = Regex("""(?<![\p{L}\p{N}])(?:bd|uhd)?remux(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
private val bluRayPattern = Regex("""(?<![\p{L}\p{N}])(?:blu[\s._-]?ray|bd[\s._-]?rip|br[\s._-]?rip)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
/** Anime's "(BD 1080p HEVC)": a bare "BD" in capitals right before a resolution. */
private val bareBdPattern = Regex("""(?<![\p{L}\p{N}])BD[\s._-]?(?:2160p|1080p|720p|576p|480p)(?![\p{L}\p{N}])""")
private val fullDiscPattern = Regex("""(?<![\p{L}\p{N}])(?:complete[\s._-]+(?:uhd[\s._-]+)?blu[\s._-]?ray|bd(?:25|50|66|100)|bdmv)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
private val webPattern = Regex("""(?<![\p{L}\p{N}])web[\s._-]?(?:dl|rip)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
/**
 * A bare "WEB" ("1080p.WEB.h264", "2160p.Web.x265") counts only after a resolution on the same line, where release
 * names put it; "web" in prose, a title word ("DARK.WEB.S01E01") or an addon's name ("WEB Player") does not.
 */
private val bareWebPattern = Regex("""(?<![\p{L}\p{N}])(?i:2160p|1440p|1080p|720p|576p|480p|4k|uhd)(?![\p{L}\p{N}])[^\n]*?(?<![\p{L}\p{N}])(?:WEB|Web)(?![\p{L}\p{N}])""")

/** What kind of release [text] names, or null when it names none. A remux is also a Blu-ray release: Remux wins. */
internal fun parseReleaseKind(text: String): ReleaseKind? = when {
    remuxPattern.containsMatchIn(text) -> ReleaseKind.REMUX
    fullDiscPattern.containsMatchIn(text) -> null
    bluRayPattern.containsMatchIn(text) || bareBdPattern.containsMatchIn(text) -> ReleaseKind.BLURAY
    webPattern.containsMatchIn(text) || bareWebPattern.containsMatchIn(text) -> ReleaseKind.WEB
    else -> null
}

/** Highest quality Play picks by itself. [rank] is [StreamQuality.resolutionRank]'s scale; null: no limit. */
enum class QualityCeiling(val label: String, val rank: Int?) {
    // No "4K": nothing above it is recognised, so it would limit nothing. A stored "UHD" reads as No limit.
    NONE("No limit", null), FHD("1080p", 3), HD("720p", 2)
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
    /** The limit for a title of [type]: a film's for "movie" and any type not known to have episodes. */
    fun bytesFor(type: String): Long? = if (type in episodic) episodeBytes else filmBytes
}
private val episodic = setOf("series", "anime", "tv", "channel")
private const val GB = 1_000_000_000L

/**
 * The viewer's source preferences on this device, as one value: what Play picks by itself, never what the viewer picks
 * from the source list. Read it with [current] (settings given) or [SourcePreferencesRuntime.live] (the ranking's own).
 *
 * The order Play ranks sources in ([rankedSources]) when any preference is set: today's order, with the preferences
 * applied only inside each run of sources today's order already puts side by side with the same start speed
 * ([sourceTier]) and the same penalties (made for another market ([RankedSource.foreign]), a cinema recording, a file
 * far too small to be the title). So a preference never lifts a source over one it does not outrank today across those
 * penalties: a foreign release or a recording stays exactly where today's order puts it among the others.
 * Inside a run:
 * 1. Inside the quality ceiling and the size limit before outside them. Inside, a size that is known comes before an
 *    unknown one (a size the source does not print is not guessed, whatever its resolution or kind). A source of
 *    unknown resolution counts as inside the ceiling. Outside, the closest comes first: the least above the ceiling,
 *    then the least over the size limit.
 * 2. Higher resolution first.
 * 3. The preferred kind of release first (so it decides between sources of the same resolution, never for a lower one).
 * 4. Today's picture score ([sourceScore]): HDR, codec, seeders. Ties keep today's order.
 * The size is the stream's own file size when the addon gives it (behaviorHints.videoSize: the file, not a season
 * pack), otherwise the largest the text prints. Episodes get the episode limit when the title's type has episodes.
 * With every preference at a value that limits nothing the order is exactly the one Play used before preferences existed.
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

/** True when a source of [quality] and [bytes] is inside [prefs]' quality ceiling and size limit for a title of [type]. */
internal fun SourcePreferences.allows(quality: StreamQuality, type: String, bytes: Long? = quality.sizeBytes): Boolean =
    overCeiling(quality) == 0 && overSize(bytes, type).let { it == null || it == 0L }

private fun SourcePreferences.overCeiling(quality: StreamQuality): Int =
    ceiling.rank?.let { (quality.resolutionRank - it).coerceAtLeast(0) } ?: 0

/** How far [bytes] is over the size limit: 0 inside (or no limit), null unknown. */
private fun SourcePreferences.overSize(bytes: Long?, type: String): Long? {
    val limit = size.bytesFor(type) ?: return 0
    return bytes?.let { (it - limit).coerceAtLeast(0) }
}

/** The stream's own file size as its addon states it (behaviorHints.videoSize), else the largest size its text prints. */
internal fun fileBytes(source: RankedSource): Long? =
    ((source.stream.payload["behaviorHints"] as? kotlinx.serialization.json.JsonObject)?.get("videoSize")
        as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it > 0 }
        ?: source.display.quality.sizeBytes

/** The penalties today's score gives: a run of sources side by side in today's order with equal ones is reordered. */
private fun penalties(source: RankedSource): Int {
    val q = source.display.quality
    return (if (source.foreign) 1 else 0) or (if (q.lowQuality) 2 else 0) or (if (q.tiny) 4 else 0)
}

/** Ranking keys worked out once per source, not once per comparison. */
private class Keyed(val source: RankedSource, val tier: Int, val penalties: Int, val overRank: Int, val overBytes: Long?,
    val resolution: Int, val preferred: Boolean, val score: Int) {
    val outside: Boolean get() = overRank > 0 || (overBytes ?: 0) > 0
    /** 0 known inside, 1 unknown, 2 known outside. */
    val sizeState: Int get() = when { overBytes == null -> 1; overBytes > 0 -> 2; else -> 0 }
}

private val preferredOrder = compareBy<Keyed> { it.outside }.thenBy { it.overRank }.thenBy { it.sizeState }
    .thenBy { it.overBytes ?: 0 }.thenByDescending { it.resolution }.thenByDescending { it.preferred }
    .thenByDescending { it.score }

/**
 * [playable] in [prefs]' order (see [SourcePreferences]); sources outside the limits come back marked
 * ([RankedSource.outsideLimits]) for the list's badge. [today] is today's order: with default preferences it decides
 * alone, otherwise it is the base the preferences reorder runs of.
 */
internal fun orderSources(playable: List<RankedSource>, prefs: SourcePreferences, today: Comparator<RankedSource>): List<RankedSource> {
    val base = playable.sortedWith(today)
    if (prefs.isDefault) return base
    val keyed = base.map { source ->
        val q = source.display.quality
        Keyed(source, sourceTier(source.display), penalties(source), prefs.overCeiling(q),
            prefs.overSize(fileBytes(source), source.group.type), q.resolutionRank,
            prefs.kind != null && q.releaseKind == prefs.kind, sourceScore(source.display, source.foreign))
    }
    val ordered = ArrayList<Keyed>(keyed.size)
    var start = 0
    while (start < keyed.size) {
        var end = start + 1
        while (end < keyed.size && keyed[end].tier == keyed[start].tier && keyed[end].penalties == keyed[start].penalties) end++
        ordered += keyed.subList(start, end).sortedWith(preferredOrder) // Stable: ties keep today's order.
        start = end
    }
    return ordered.map { key ->
        val s = key.source
        if (key.outside) RankedSource(s.group, s.index, s.stream, s.display, s.foreign, outsideLimits = true) else s
    }
}
