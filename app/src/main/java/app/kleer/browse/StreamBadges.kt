package app.kleer.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import app.kleer.ui.*

/** Quality signals scraped from a stream's name, description and title. Everything is optional. */
@Immutable data class StreamQuality(
    val resolution: Int? = null, val hdr: Boolean = false, val dolbyVision: Boolean = false,
    val hevc: Boolean = false, val av1: Boolean = false, val size: String? = null,
    val seeders: Int? = null, val instant: Boolean = false, val dualLayerDolbyVision: Boolean = false,
    /** The debrid service does not hold this release yet: playing it starts a download that can take many minutes. */
    val needsDownload: Boolean = false, val lowQuality: Boolean = false,
    /** The sound the release advertises, best track first: "TrueHD Atmos 7.1", "DD+ 5.1", "AAC 2.0". */
    val audio: String? = null,
    /** A fan re-encode with frames invented to reach 60 a second: sharp on paper, wrong in motion. */
    val interpolated: Boolean = false,
    /** Far too small to be the title: a sample, an advert or a site's calling card. */
    val tiny: Boolean = false,
    /** The file's size when the source states one: the largest size it mentions. */
    val sizeBytes: Long? = null,
    /** The languages the release says it carries (ISO 639-1); empty when it says nothing ([parseReleaseLanguages]). */
    val languages: Set<String> = emptySet(),
    /** It claims several languages without naming them all: "MULTi", "Dual Audio". */
    val multiLanguage: Boolean = false,
    /** Remux, Blu-ray or WEB, when the name says so ([parseReleaseKind]). */
    val releaseKind: ReleaseKind? = null) {
    val resolutionLabel: String? get() = resolution?.let { if (it >= 2160) "4K" else "${it}p" }
    /** 0 unknown, 1 SD, 2 720p, 3 1080p, 4 1440p, 5 4K. */
    val resolutionRank: Int get() = when {
        resolution == null -> 0; resolution >= 2160 -> 5; resolution >= 1440 -> 4
        resolution >= 1080 -> 3; resolution >= 720 -> 2; else -> 1
    }
}

private val resolutionPattern = Regex("""\b(2160p|4k|uhd|1440p|1080p|720p|576p|480p)\b""", RegexOption.IGNORE_CASE)
private val hdrPattern = Regex("""\bHDR(?:10\+?)?\b""", RegexOption.IGNORE_CASE)
private val dolbyPattern = Regex("""\b(?:DV|DoVi|Dolby[\s._-]*Vision)\b""", RegexOption.IGNORE_CASE)
/** UHD Blu-ray remuxes keep Dolby Vision profile 7, which Android TV decoders do not declare; P7/FEL/MEL name it. */
private val dualLayerPattern = Regex("""\b(?:(?:bd|uhd)?remux|P7|FEL|MEL)\b""", RegexOption.IGNORE_CASE)
private val hevcPattern =Regex("""\b(?:HEVC|x265|h[\s._-]?265)\b""", RegexOption.IGNORE_CASE)
private val av1Pattern = Regex("""\bAV1\b""", RegexOption.IGNORE_CASE)
private val sizePattern = Regex("""(\d+(?:[.,]\d+)?)\s*(TB|GB|GiB|MB|MiB)\b""", RegexOption.IGNORE_CASE)
private val seedersPattern = Regex("""(?:👤|\bseeders?\b|\bseeds?\b)\s*[:=]?\s*(\d+)""", RegexOption.IGNORE_CASE)
private val seedersSuffixPattern = Regex("""\b(\d+)\s*(?:seeders?|seeds?)\b""", RegexOption.IGNORE_CASE)
private val instantPattern = Regex("""⚡|\[[A-Za-z]{1,4}\+]|\b(?:cached|instant)\b""", RegexOption.IGNORE_CASE)
/**
 * Debrid addons mark releases the service has not cached: Comet "[RD⬇️]", Torrentio "[RD download]", MediaFusion "⏳",
 * or plain "Not cached"/"uncached" text. Checked before [instantPattern], which would read "Not cached" as cached.
 */
private val uncachedPattern = Regex("""⬇|⏳|\[[A-Za-z]{1,4}\s*download]|\b(?:not[\s_-]*cached|uncached)\b""", RegexOption.IGNORE_CASE)
/** Camera and telesync releases: recorded in a cinema, so their resolution label says nothing about the picture. */
private val lowQualityPattern = Regex("""\b(?:CAM(?:Rip)?|HD-?CAM|TS|HD-?TS|TeleSync|TC|TeleCine|SCR|Screener|DVDScr)\b""")

private val interpolatedPattern = Regex("""\b(?:48|50|60|120)[\s._-]?fps\b""", RegexOption.IGNORE_CASE)
/** Under this a "film" or an "episode" is a few seconds of something else. */
private const val TINY_BYTES = 40L * 1024 * 1024
private fun sizeBytes(amount: String, unit: String): Long? = amount.replace(',', '.').toDoubleOrNull()?.let { value ->
    (value * when (unit.uppercase().replace("IB", "B")) { "TB" -> 1e12; "GB" -> 1e9; "MB" -> 1e6; "KB" -> 1e3; else -> 1.0 }).toLong()
}
private val anySizePattern = Regex("""(\d+(?:[.,]\d+)?)\s*(TB|GB|GiB|MB|MiB|KB|KiB)\b""", RegexOption.IGNORE_CASE)

private val atmosPattern = Regex("""\bAtmos\b""", RegexOption.IGNORE_CASE)
private val trueHdPattern = Regex("""\bTrue[\s._-]?HD\b""", RegexOption.IGNORE_CASE)
private val dtsXPattern = Regex("""\bDTS[\s._:-]?X\b""", RegexOption.IGNORE_CASE)
private val dtsHdPattern = Regex("""\bDTS[\s._-]?HD(?:[\s._-]?(?:MA|HRA?))?\b|\bDTS[\s._-]?MA\b|\bDTS Lossless\b""", RegexOption.IGNORE_CASE)
private val dtsPattern = Regex("""\bDTS\b""", RegexOption.IGNORE_CASE)
private val ddPlusPattern = Regex("""\bDD\+|\bDDP(?:\b|\d)|\bE[\s._-]?AC[\s._-]?3\b|\bDolby Digital Plus\b""", RegexOption.IGNORE_CASE)
private val ddPattern = Regex("""\bDD(?:\b|\d)|\bAC[\s._-]?3\b|\bDolby Digital\b""", RegexOption.IGNORE_CASE)
private val aacPattern = Regex("""\bAAC(?:\b|\d)""", RegexOption.IGNORE_CASE)
private val opusPattern = Regex("""\bOpus\b""", RegexOption.IGNORE_CASE)
private val flacPattern = Regex("""\bFLAC\b""", RegexOption.IGNORE_CASE)
private val channelPattern = Regex("""(?<!\d)([257])[\s._]([01])(?!\d)""")
private val channelCountPattern = Regex("""\b([268])\s?CH\b""", RegexOption.IGNORE_CASE)

/** The best audio a release name or an addon's description advertises, or null when it says nothing about sound. */
internal fun parseStreamAudio(text: String): String? {
    val atmos = atmosPattern.containsMatchIn(text)
    val codec = when {
        trueHdPattern.containsMatchIn(text) -> if (atmos) "TrueHD Atmos" else "TrueHD"
        dtsXPattern.containsMatchIn(text) -> "DTS:X"
        dtsHdPattern.containsMatchIn(text) -> "DTS-HD"
        ddPlusPattern.containsMatchIn(text) -> if (atmos) "DD+ Atmos" else "DD+"
        dtsPattern.containsMatchIn(text) -> "DTS"
        ddPattern.containsMatchIn(text) -> "DD"
        atmos -> "Atmos"
        aacPattern.containsMatchIn(text) -> "AAC"
        opusPattern.containsMatchIn(text) -> "Opus"
        flacPattern.containsMatchIn(text) -> "FLAC"
        else -> null
    }
    val channels = channelPattern.findAll(text).map { "${it.groupValues[1]}.${it.groupValues[2]}" }
        .filter { it in setOf("7.1", "5.1", "2.0", "2.1") }.maxByOrNull { it.first() }
        ?: channelCountPattern.find(text)?.groupValues?.get(1)?.let { mapOf("8" to "7.1", "6" to "5.1", "2" to "2.0")[it] }
    return listOfNotNull(codec, channels).joinToString(" ").ifEmpty { null }
}

internal fun parseStreamQuality(text: String): StreamQuality {
    if (text.isBlank()) return StreamQuality()
    // A stated height is the picture's; "UHD" or "4K" beside it names the disc it was made from ("1080p UHD BluRay").
    val named = resolutionPattern.findAll(text).map { it.value.lowercase() }.toList()
    val resolution = named.mapNotNull { when (it) {
        "2160p" -> 2160; "1440p" -> 1440; "1080p" -> 1080; "720p" -> 720; "576p" -> 576; "480p" -> 480; else -> null
    } }.maxOrNull() ?: if (named.any { it == "4k" || it == "uhd" }) 2160 else null
    val size = (sizePattern.find(text) ?: anySizePattern.find(text))?.let { match ->
        val unit = match.groupValues[2].uppercase().replace("IB", "B")
        "${match.groupValues[1].replace(',', '.')} $unit"
    }
    val seeders = (seedersPattern.find(text) ?: seedersSuffixPattern.find(text))?.groupValues?.get(1)?.toIntOrNull()
    val dolbyVision = dolbyPattern.containsMatchIn(text)
    val needsDownload = uncachedPattern.containsMatchIn(text)
    // The largest size mentioned is the file's: a name can carry a smaller one of its own ("650MB").
    val bytes = anySizePattern.findAll(text).mapNotNull { sizeBytes(it.groupValues[1], it.groupValues[2]) }.maxOrNull()
    val tiny = bytes != null && bytes < TINY_BYTES
    val spoken = parseReleaseLanguages(text)
    return StreamQuality(resolution = resolution, hdr = hdrPattern.containsMatchIn(text),
        dolbyVision = dolbyVision, hevc = hevcPattern.containsMatchIn(text),
        av1 = av1Pattern.containsMatchIn(text), size = size, seeders = seeders,
        instant = !needsDownload && instantPattern.containsMatchIn(text),
        dualLayerDolbyVision = dolbyVision && dualLayerPattern.containsMatchIn(text),
        needsDownload = needsDownload, lowQuality = lowQualityPattern.containsMatchIn(text),
        audio = parseStreamAudio(text), interpolated = interpolatedPattern.containsMatchIn(text), tiny = tiny, sizeBytes = bytes,
        languages = spoken.declared, multiLanguage = spoken.multi, releaseKind = parseReleaseKind(text))
}

/**
 * A playable stream with the provider it came from; [key] is stable across result updates. [foreign]: the release was
 * made for another market than the viewer's and the title's own ([foreignRelease]).
 */
internal class RankedSource(val group: StreamGroup, val index: Int, val stream: StreamDescriptor, val display: StreamDisplay,
    val foreign: Boolean = false,
    /** Above the viewer's quality ceiling or size limit ([SourcePreferences]): Play takes it only when nothing fits. */
    val outsideLimits: Boolean = false) {
    val key: String get() = "${group.key}:$index"
}

/**
 * How soon a source can start: 2 instant (cached on the debrid service), 1 a direct link or torrent with no cache
 * signal, 0 a debrid release that still has to be downloaded or a torrent nobody seeds. A lower tier never outranks
 * a higher one, whatever its resolution, so instant and download-first sources are never interleaved.
 */
internal fun sourceTier(display: StreamDisplay): Int {
    val q = display.quality
    return when {
        q.needsDownload -> 0
        q.instant -> 2
        display.kind == "Torrent" && q.seeders == 0 -> 0
        else -> 1
    }
}

/**
 * Picture quality within a tier: resolution leads, then HDR and codec, with a small nudge from seeders. [foreign]
 * releases come after every release in a language the viewer wants, whatever their resolution.
 */
internal fun sourceScore(display: StreamDisplay, foreign: Boolean = false): Int {
    val q = display.quality
    var score = q.resolutionRank * 10
    // A release for another market is a dub, or carries that market's subtitles, sometimes in the picture itself.
    // Play started a Japanese release of an American series because it was the sharpest file on offer: more than the
    // whole range of resolutions, so the plainest release in the viewer's language comes first, and less than a
    // cinema recording loses, so it still plays when it is all there is.
    if (foreign) score -= 55
    // Cinema recordings carry the label of their container, not the picture: rank them under any real release.
    if (q.lowQuality) score -= 60
    // A file of a few megabytes is not the title at all; it must never be what Play starts.
    if (q.tiny) score -= 80
    // Invented frames: under every honest release of the same resolution, above the next resolution down.
    if (q.interpolated) score -= 5
    // Dolby Vision earns nothing by itself: whether it plays depends on the device's decoders and the profile.
    // A dual-layer remux plays only as its HDR10 base layer here, so a plain HDR source of that resolution comes first.
    if (q.hdr) score += 2
    if (q.dualLayerDolbyVision) score -= 3
    if (q.hevc || q.av1) score += 1
    val seeders = q.seeders
    if (seeders != null && display.kind == "Torrent") score += when {
        seeders >= 100 -> 3; seeders >= 20 -> 2; seeders >= 1 -> 1; else -> 0
    }
    return score
}

private val sourceOrder = compareByDescending<RankedSource> { sourceTier(it.display) }.thenByDescending { sourceScore(it.display, it.foreign) }

/**
 * Every playable stream of every provider in one list: instant sources first, then the rest, then sources that must be
 * downloaded; inside each, releases in a language the viewer wants before those made for another market, and the
 * highest resolution first. Ties keep provider and arrival order. [wanted]: the viewer's languages and the title's own
 * ([wantedLanguages]); a language most of the sources declare is the title's too ([commonLanguages]).
 * [preferences]: the viewer's quality ceiling, size limit and preferred kind of release; their full order of rules is
 * on [SourcePreferences]. At their defaults the order is the one above, unchanged.
 */
internal fun rankedSources(groups: List<StreamGroup>, wanted: Set<String> = wantedLanguages(),
    preferences: SourcePreferences = SourcePreferencesRuntime.live()): List<RankedSource> {
    val playable = groups.flatMap { group ->
        group.streams.mapIndexedNotNull { index, stream ->
            describeStream(stream).takeIf { it.playable }?.let { RankedSource(group, index, stream, it) }
        }
    }
    if (wanted.isEmpty() || playable.none { it.display.quality.languages.isNotEmpty() }) return orderSources(playable, preferences, sourceOrder)
    val accepted = wanted + commonLanguages(playable.map { it.display.quality })
    return playable.map { source ->
        if (foreignRelease(source.display.quality, accepted)) RankedSource(source.group, source.index, source.stream, source.display, true) else source
    }.let { orderSources(it, preferences, sourceOrder) }
}

/**
 * The source Play starts without showing the list: the first ranked source this device can decode, skipping
 * sources that must be downloaded first. [bingeGroup] keeps a series on the same release when that is still instant
 * and as good a tier as the best, unless it is a release for another market and one in the viewer's language is on
 * offer. Null when nothing can start now. [runtimeMs] is the title's length when the catalog gives one: a file too
 * small to hold that much video (a trailer or a sample filed under the title) is passed over while anything plausible
 * exists. [wanted]: see [rankedSources].
 */
internal fun bestSource(groups: List<StreamGroup>, bingeGroup: String? = null, runtimeMs: Long? = null,
    compatible: (StreamDescriptor) -> Boolean = { true }, wanted: Set<String> = wantedLanguages()): RankedSource? =
    bestSource(rankedSources(groups, wanted), bingeGroup, runtimeMs, compatible)

/** [bestSource] of a list already ranked. */
internal fun bestSource(ranked: List<RankedSource>, bingeGroup: String?, runtimeMs: Long?,
    compatible: (StreamDescriptor) -> Boolean): RankedSource? {
    val ready = ranked.filter { sourceTier(it.display) > 0 }
    val top = ready.firstOrNull() ?: return null
    fun fits(source: RankedSource) = compatible(source.stream) && !tooSmallFor(source.display.quality.sizeBytes, runtimeMs)
    if (bingeGroup != null) ready.firstOrNull { sourceTier(it.display) == sourceTier(top.display) && (!it.foreign || top.foreign) &&
        app.kleer.playback.streamBingeGroup(it.stream) == bingeGroup && fits(it) }?.let { return it }
    return ready.firstOrNull(::fits) ?: ready.firstOrNull { compatible(it.stream) } ?: top
}

/**
 * The release a video was last played from ([saved]), as [ranked] lists it now: what Play goes back to, so that
 * continuing a video is continuing the same file with the same sound and picture. Null when it is no longer listed,
 * can no longer start at once, or was made for another market while a release in the viewer's language is ready.
 */
internal fun rememberedSource(ranked: List<RankedSource>, saved: StreamDescriptor?, runtimeMs: Long?,
    compatible: (StreamDescriptor) -> Boolean): RankedSource? {
    saved ?: return null
    val again = ranked.firstOrNull { sameRelease(saved, it.stream) } ?: return null
    if (sourceTier(again.display) == 0 || !compatible(again.stream) || tooSmallFor(again.display.quality.sizeBytes, runtimeMs)) return null
    if (again.foreign && ranked.any { !it.foreign && sourceTier(it.display) > 0 && compatible(it.stream) }) return null
    return again
}

/** [foreignRelease] for a stream that may not be among [ranked], judged against what is. */
internal fun foreignAmong(ranked: List<RankedSource>, stream: StreamDescriptor, wanted: Set<String>): Boolean =
    wanted.isNotEmpty() && foreignRelease(describeStream(stream).quality, wanted + commonLanguages(ranked.map { it.display.quality }))

/** Under about 200 kbit/s for the whole running time, a file cannot be the title even at the lowest quality on offer. */
internal fun tooSmallFor(sizeBytes: Long?, runtimeMs: Long?): Boolean =
    sizeBytes != null && runtimeMs != null && runtimeMs > 0 && sizeBytes < runtimeMs / 60_000 * 1_500_000

private class BadgeSpec(val text: String, val tone: BadgeTone, val icon: ImageVector? = null)

private fun badgeSpecs(display: StreamDisplay, foreign: Boolean, outside: Boolean): List<BadgeSpec> = buildList {
    val q = display.quality
    if (q.instant) add(BadgeSpec("Instant", BadgeTone.Accent, KleerIcons.Bolt))
    // Why a sharp release sits low in the list: it was made for another market.
    if (foreign) languageLabel(q.languages)?.let { add(BadgeSpec(it, BadgeTone.Outline)) }
    // Why a source the viewer's own limits leave out is listed low: shown only when a limit is set.
    if (outside) add(BadgeSpec("Above your limit", BadgeTone.Outline))
    if (q.needsDownload) add(BadgeSpec("Needs download", BadgeTone.Outline))
    if (q.lowQuality) add(BadgeSpec("Cam", BadgeTone.Outline))
    q.resolutionLabel?.let { add(BadgeSpec(it, BadgeTone.Neutral)) }
    if (q.dolbyVision) add(BadgeSpec("Dolby Vision", BadgeTone.Outline))
    if (q.hdr) add(BadgeSpec("HDR", BadgeTone.Outline))
    if (q.hevc) add(BadgeSpec("HEVC", BadgeTone.Outline))
    if (q.av1) add(BadgeSpec("AV1", BadgeTone.Outline))
    q.audio?.let { add(BadgeSpec(it, BadgeTone.Outline)) }
    if (q.interpolated) add(BadgeSpec("60 fps re-encode", BadgeTone.Outline))
    q.size?.let { add(BadgeSpec(it, BadgeTone.Outline)) }
    q.seeders?.let { add(BadgeSpec(if (it == 1) "1 seed" else "$it seeds", BadgeTone.Outline)) }
    when (display.kind) {
        "Torrent" -> add(BadgeSpec("Torrent", BadgeTone.Outline))
        "Direct video" -> add(BadgeSpec("Direct", BadgeTone.Outline))
    }
}

/** The badges' words for [display], in order: what the list shows. */
internal fun sourceBadgeTexts(display: StreamDisplay, foreign: Boolean, outside: Boolean): List<String> =
    badgeSpecs(display, foreign, outside).map { it.text }

/** Badge that stays legible on the white focus fill of a TV row ([onLight]). */
@Composable private fun SourceBadge(spec: BadgeSpec, onLight: Boolean) {
    if (!onLight && spec.icon == null) { CinemaBadge(spec.text, tone = spec.tone); return }
    val (fill, fg, line) = when {
        onLight -> Triple(Color.Transparent, CinemaColors.OnLight, CinemaColors.OnLight.copy(alpha = .35f))
        spec.tone == BadgeTone.Accent -> Triple(CinemaColors.AccentContainer, CinemaColors.Accent, null)
        else -> Triple(Color.Transparent, CinemaColors.TextSecondary, CinemaColors.OutlineStrong)
    }
    Row(Modifier.clip(RoundedCornerShape(5.dp)).background(fill)
        .then(line?.let { Modifier.border(1.dp, it, RoundedCornerShape(5.dp)) } ?: Modifier)
        .padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        spec.icon?.let { Icon(it, null, Modifier.size(11.dp), tint = fg) }
        CinemaText(spec.text.uppercase(), style = CinemaStyle.LabelS, color = fg, maxLines = 1)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun SourceBadges(display: StreamDisplay, modifier: Modifier = Modifier, onLight: Boolean = false,
    foreign: Boolean = false, outside: Boolean = false) {
    val specs = badgeSpecs(display, foreign, outside)
    if (specs.isEmpty()) return
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        specs.forEach { SourceBadge(it, onLight) }
    }
}

/**
 * Spoken name of a source. It starts with the pinned "Select X from provider for title" and then adds what a
 * listener needs to tell identical names apart: the release headline, resolution, size, seeders and type.
 */
internal fun sourceDescription(display: StreamDisplay, provider: String, contextTitle: String, best: Boolean = false,
    outside: Boolean = false): String {
    val q = display.quality
    val facts = listOfNotNull(
        if (best) "best match" else null,
        display.headline.takeIf { it.isNotBlank() && it != display.title },
        display.release, q.resolutionLabel, if (q.hdr) "HDR" else null, if (q.dolbyVision) "Dolby Vision" else null, q.audio, q.size,
        q.seeders?.let { if (it == 1) "1 seed" else "$it seeds" }, if (q.instant) "instant" else null,
        if (q.needsDownload) "needs download before it plays" else null, display.kind.takeIf { display.playable },
        // The "Above your limit" badge, said too ([SourcePreferences]).
        if (outside) "above your limit" else null)
    return "Select ${display.title} from $provider for $contextTitle" + if (facts.isEmpty()) "" else ", " + facts.joinToString(", ")
}

/**
 * One ranked source. The whole row is the control. Its spoken name is [sourceDescription] and its merged text
 * includes "Select X" so existing lookups keep working.
 */
@Composable internal fun SourceRow(source: RankedSource, provider: String, contextTitle: String, onClick: () -> Unit,
    modifier: Modifier = Modifier) {
    val tv = LocalTelevision.current
    val display = source.display
    val state = rememberControlState()
    val focusedTv = state.focused && tv
    val primary = if (focusedTv) CinemaColors.OnLight else CinemaColors.TextPrimary
    val secondary = if (focusedTv) CinemaColors.OnLight.copy(alpha = .7f) else CinemaColors.TextTertiary
    Row(modifier.fillMaxWidth().actionDescription(sourceDescription(display, provider, contextTitle, outside = source.outsideLimits))
        .lookupText("Select ${display.title}")
        .cinemaControl(state, CinemaShapes.L, if (focusedTv) CinemaColors.FocusFill else CinemaColors.Surface1.copy(alpha = .86f),
            null, true, Role.Button, null, onClick, focusScale = 1.02f, glow = false)
        .padding(horizontal = 16.dp, vertical = if (tv) 10.dp else 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        if (tv) Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // A television row is three single lines (about 80dp), so five or six fit on the screen: the headline with
            // its addon, the file's own name (what tells rows from one addon apart) and any note, then the badges.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CinemaText(display.headline, Modifier.weight(1f, fill = false), style = CinemaStyle.TitleS, color = primary, maxLines = 1)
                CinemaText(provider, style = CinemaStyle.Caption, color = secondary, maxLines = 1)
            }
            listOfNotNull(display.release, compatibilityNote(source)).takeIf { it.isNotEmpty() }?.let {
                CinemaText(it.joinToString("  ·  "), style = CinemaStyle.Caption, color = secondary, maxLines = 1)
            }
            SourceBadges(display, Modifier.heightIn(max = 22.dp).clipToBounds(), onLight = focusedTv, foreign = source.foreign, outside = source.outsideLimits)
        } else Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CinemaText(display.headline, style = CinemaStyle.TitleS, color = primary, maxLines = 2)
            // The file's own name: with one addon every row carries the same headline, and this is what tells them apart.
            display.release?.let { CinemaText(it, style = CinemaStyle.Caption, color = secondary, maxLines = 2) }
            SourceBadges(display, onLight = focusedTv, foreign = source.foreign, outside = source.outsideLimits)
            compatibilityNote(source)?.let { CinemaText(it, style = CinemaStyle.Caption, color = secondary, maxLines = 2) }
            CinemaText(provider, style = CinemaStyle.Caption, color = secondary, maxLines = 1)
        }
        Icon(Icons.Default.PlayArrow, null, Modifier.size(26.dp), tint = if (focusedTv) CinemaColors.OnLight else CinemaColors.TextSecondary)
    }
}

/** The recommended source: a featured card with the one primary action of the picker. */
@Composable internal fun BestMatchCard(source: RankedSource, provider: String, contextTitle: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, buttonModifier: Modifier = Modifier) {
    val display = source.display
    val tv = LocalTelevision.current
    Column(modifier.fillMaxWidth().clip(CinemaShapes.L).background(CinemaColors.Surface2.copy(alpha = .92f))
        .border(1.dp, CinemaColors.Accent.copy(alpha = .45f), CinemaShapes.L).padding(if (tv) 16.dp else 20.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 6.dp else 10.dp)) {
        if (tv) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CinemaBadge("Best match", tone = BadgeTone.Accent)
            CinemaText(provider, style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, maxLines = 1)
        } else CinemaBadge("Best match", tone = BadgeTone.Accent)
        CinemaText(display.headline, style = CinemaStyle.TitleM, maxLines = if (tv) 1 else 2)
        if (tv) listOfNotNull(display.release, compatibilityNote(source)).takeIf { it.isNotEmpty() }?.let {
            CinemaText(it.joinToString("  ·  "), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary, maxLines = 1)
        } else display.release?.let { CinemaText(it, style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary, maxLines = 2) }
        SourceBadges(display, if (tv) Modifier.heightIn(max = 22.dp).clipToBounds() else Modifier, foreign = source.foreign, outside = source.outsideLimits)
        if (!tv) {
            compatibilityNote(source)?.let { CinemaText(it, style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary, maxLines = 2) }
            CinemaText(provider, style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, maxLines = 1)
        }
        CinemaButton("Play best match", onClick,
            buttonModifier.padding(top = 4.dp).actionDescription(sourceDescription(display, provider, contextTitle, best = true, outside = source.outsideLimits))
                .lookupText("Select ${display.title}"),
            variant = ButtonVariant.Primary, size = if (tv) ButtonSize.Regular else ButtonSize.Large, icon = Icons.Default.PlayArrow)
    }
}

/** What this device may struggle with in a playable source (codec, HDR, resolution), from the cached decoder probe. */
@Composable private fun compatibilityNote(source: RankedSource): String? = remember(source.stream) {
    if (!source.display.playable) null
    else app.kleer.playback.DeviceVideoSupport.cached()?.let { app.kleer.playback.compatibilityNote(app.kleer.playback.streamTraits(source.stream), it) }
}

@Composable internal fun SourceRowSkeleton(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(84.dp).shimmer(CinemaShapes.L))
}
