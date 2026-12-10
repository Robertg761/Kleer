package app.kleer.features

import app.kleer.browse.parseStreamQuality
import java.util.Locale

/** What the section lists of a torrent's files: only videos, no samples, no tiny files, in natural name order. */
internal object RealDebridFiles {
    private val videoExtensions = setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "wmv", "mpg", "mpeg")
    /** Anything smaller is a sample, a trailer or an extra. */
    const val MIN_BYTES = 30L * 1024 * 1024
    private val sample = Regex("(^|[^a-z])(sample|trailer)([^a-z]|$)", RegexOption.IGNORE_CASE)

    fun isVideo(name: String, bytes: Long): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in videoExtensions && bytes >= MIN_BYTES && !sample.containsMatchIn(name)
    }

    /** The torrent's video files (selected), naturally sorted by name. One without a link is listed as unplayable. */
    fun playable(info: RdTorrentInfo): List<RdFile> =
        info.files.filter { it.selected && isVideo(it.name, it.bytes) }.sortedWith(compareBy(naturalOrder) { it.name })

    /** "Episode 2" before "Episode 10": digit runs compare as numbers. */
    val naturalOrder: Comparator<String> = Comparator { a, b ->
        val x = chunks(a); val y = chunks(b)
        for (i in 0 until minOf(x.size, y.size)) {
            val p = x[i]; val q = y[i]
            val c = if (p[0].isDigit() && q[0].isDigit()) p.trimStart('0').length.compareTo(q.trimStart('0').length)
                .takeIf { it != 0 } ?: p.trimStart('0').compareTo(q.trimStart('0'))
            else p.lowercase(Locale.ROOT).compareTo(q.lowercase(Locale.ROOT))
            if (c != 0) return@Comparator c
        }
        x.size.compareTo(y.size)
    }
    private fun chunks(s: String) = Regex("\\d+|\\D+").findAll(s).map { it.value }.toList()
}

/** A release file name made readable: title, season/episode, year; quality and size on a second line. */
internal class ReadableName(val title: String, val episode: String?, val year: String?, val detail: String) {
    val headline: String get() = listOfNotNull(title, episode, year?.let { "($it)" }).joinToString(" ")
    override fun toString() = "ReadableName([private])"

    companion object {
        private val seasonEpisode = Regex("(?i)\\bS(\\d{1,2})[ ._-]?E(\\d{1,3})\\b")
        private val crossEpisode = Regex("(?i)\\b(\\d{1,2})x(\\d{2,3})\\b")
        private val seasonOnly = Regex("(?i)\\b(?:S(\\d{1,2})|Season[ ._-]?(\\d{1,2}))\\b")
        private val year = Regex("\\b(19[2-9]\\d|20[0-4]\\d)\\b")

        fun of(fileName: String, bytes: Long): ReadableName {
            val base = fileName.substringAfterLast('/').let { n -> if ('.' in n && n.substringAfterLast('.').length <= 4) n.substringBeforeLast('.') else n }
            val ep = seasonEpisode.find(base)
            val cross = if (ep == null) crossEpisode.find(base) else null
            val season = if (ep == null && cross == null) seasonOnly.find(base) else null
            val yearMatch = year.findAll(base).firstOrNull { it.range.first > 0 }
            val cut = listOfNotNull(ep?.range?.first, cross?.range?.first, season?.range?.first, yearMatch?.range?.first).minOrNull() ?: base.length
            val title = base.substring(0, cut).replace(Regex("[._]+"), " ").replace(Regex("[\\[(\\-\\s]+$"), "").trim()
                .ifEmpty { base.replace(Regex("[._]+"), " ").trim() }
            val episode = when {
                ep != null -> "S%02dE%02d".format(Locale.ROOT, ep.groupValues[1].toInt(), ep.groupValues[2].toInt())
                cross != null -> "S%02dE%02d".format(Locale.ROOT, cross.groupValues[1].toInt(), cross.groupValues[2].toInt())
                season != null -> "Season " + (season.groupValues[1].ifEmpty { season.groupValues[2] }).toInt()
                else -> null
            }
            val quality = parseStreamQuality(base)
            val detail = listOfNotNull(quality.resolution?.let { if (it == 2160) "4K" else "${it}p" },
                "HDR".takeIf { quality.hdr }, "Dolby Vision".takeIf { quality.dolbyVision }, size(bytes)).joinToString(" · ")
            return ReadableName(title, episode, yearMatch?.value, detail)
        }

        fun size(bytes: Long): String = when {
            bytes >= 1_000_000_000 -> String.format(Locale.ROOT, "%.1f GB", bytes / 1_000_000_000.0)
            else -> "${(bytes / 1_000_000).coerceAtLeast(1)} MB"
        }
    }
}
