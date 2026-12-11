package app.kleer.features

import java.io.File
import java.security.MessageDigest

/** One line of the viewing log: on [day] (epoch day, the device's time zone) [ms] of [id] ([type]) were watched. */
internal data class ViewingLogEntry(val day: Int, val type: String, val id: String, val ms: Long) {
    override fun toString() = "ViewingLogEntry([private])"
}

/**
 * The on-device viewing log, one small file per profile under [dir]: what was watched on which day. The synced history
 * says how much of a title was watched and when it was last watched, not when each hour was; this is the dated record
 * that "this year", "this month" and "Your year" are counted from. It never leaves the device.
 *
 * Lines are coalesced per title per day. Bounds: a profile keeps the last [keepDays] days and at most [maxEntries]
 * lines (the oldest go first); a profile file untouched for [orphanDays] days (a profile removed elsewhere, a Guest
 * history from long ago) is deleted, and at most [maxProfiles] files are kept (the least recently written go).
 *
 * Memory changes at once ([add]); [flush] writes changed profiles (atomically: a temporary file synced to the disk,
 * then a rename). Every call reads or writes files: call them all off the main thread (the recorder credits through
 * the IO dispatcher, and the current profile's file is [preload]ed on IO).
 */
internal class ViewingLog(private val dir: File, private val keepDays: Int = 800, private val maxEntries: Int = 4000,
    private val orphanDays: Int = 400, private val maxProfiles: Int = 12) {
    private val profiles = HashMap<String, LinkedHashMap<Pair<Int, String>, ViewingLogEntry>>()
    private val dirty = HashSet<String>()

    /** The day counting started on this device: the day this was first asked (kept in the log's folder). */
    @Synchronized fun since(today: Int): Int {
        val file = File(dir, "since")
        file.takeIf { it.isFile }?.let { runCatching { it.readText().trim().toInt() }.getOrNull() }?.let { return it }
        runCatching { dir.mkdirs(); file.writeText(today.toString()) }
        return today
    }

    @Synchronized fun add(profile: String, day: Int, type: String, id: String, ms: Long) {
        if (ms <= 0 || id.isEmpty() || id.any { it == '\t' || it == '\n' || it == '\r' } || type.any { it == '\t' || it == '\n' }) return
        onTouch?.invoke("add")
        val lines = load(profile)
        val key = day to id
        val before = lines[key]
        lines[key] = ViewingLogEntry(day, type, id, (before?.ms ?: 0) + ms)
        dirty += profile
        bound(lines)
    }

    @Synchronized fun entries(profile: String): List<ViewingLogEntry> = load(profile).values.toList()

    /** Reads [profile]'s file into memory if it is not there yet (on IO, at start and on a profile change). */
    @Synchronized fun preload(profile: String) { load(profile) }

    /** Tests: told the thread each time a file is read or a credit added ("read" or "add"). */
    @Volatile internal var onTouch: ((String) -> Unit)? = null

    /**
     * Writes every profile changed since the last flush. The lines are copied under the lock and written outside it,
     * so [add] on the main thread never waits for the disk. A failed write keeps them for the next flush.
     */
    fun flush() {
        val pending = synchronized(this) {
            dirty.toList().mapNotNull { profile -> profiles[profile]?.let { profile to it.values.toList() } }
                .also { dirty.clear() }
        }
        if (pending.isEmpty()) return
        synchronized(writing) {
            dir.mkdirs()
            for ((profile, lines) in pending) {
                val text = buildString {
                    append(HEADER).append('\n')
                    lines.forEach { append(it.day).append('\t').append(it.type).append('\t').append(it.id).append('\t').append(it.ms).append('\n') }
                }
                val target = fileOf(profile)
                val temp = File(dir, target.name + ".tmp")
                // Synced to the disk before the rename, so a TV unplugged at that moment keeps the old file or the new.
                val written = runCatching {
                    java.io.FileOutputStream(temp).use { out -> out.write(text.toByteArray()); out.fd.sync() }
                    temp.renameTo(target) || run { target.delete(); temp.renameTo(target) }
                }.getOrDefault(false)
                if (!written) synchronized(this) { dirty += profile }
            }
        }
    }
    private val writing = Any()

    /** Deletes the files of profiles nobody has watched on for [orphanDays] days, and keeps at most [maxProfiles]. */
    fun prune(nowMs: Long, current: String? = null) = synchronized(writing) { synchronized(this) { pruneLocked(nowMs, current) } }
    private fun pruneLocked(nowMs: Long, current: String?) {
        val files = dir.listFiles { f -> f.name.startsWith(PREFIX) && f.name.endsWith(SUFFIX) }?.toList().orEmpty()
        val keep = current?.let(::fileOf)?.name
        val stale = files.filter { it.name != keep && nowMs - it.lastModified() > orphanDays * DAY_MS }
        val tooMany = (files - stale.toSet()).sortedByDescending { if (it.name == keep) Long.MAX_VALUE else it.lastModified() }.drop(maxProfiles)
        (stale + tooMany).forEach { file ->
            file.delete()
            profiles.keys.filter { fileOf(it).name == file.name }.forEach { profiles.remove(it); dirty.remove(it) }
        }
    }

    /** Deletes one profile's log (the profile was removed from the account). */
    fun forget(profile: String) {
        synchronized(this) { profiles.remove(profile); dirty.remove(profile) }
        synchronized(writing) { fileOf(profile).delete() }
    }

    private fun bound(lines: LinkedHashMap<Pair<Int, String>, ViewingLogEntry>) {
        val newest = lines.keys.maxOfOrNull { it.first } ?: return
        lines.keys.filter { it.first < newest - keepDays }.forEach { lines.remove(it) }
        if (lines.size > maxEntries) lines.values.sortedBy { it.day }.take(lines.size - maxEntries).forEach { lines.remove(it.day to it.id) }
    }

    private fun load(profile: String): LinkedHashMap<Pair<Int, String>, ViewingLogEntry> = profiles.getOrPut(profile) {
        val lines = LinkedHashMap<Pair<Int, String>, ViewingLogEntry>()
        val file = fileOf(profile)
        if (file.isFile) onTouch?.invoke("read")
        if (file.isFile) runCatching {
            file.useLines { all ->
                all.drop(1).forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size != 4) return@forEach
                    val day = parts[0].toIntOrNull() ?: return@forEach
                    val ms = parts[3].toLongOrNull()?.takeIf { it > 0 } ?: return@forEach
                    lines[day to parts[2]] = ViewingLogEntry(day, parts[1], parts[2], ms)
                }
            }
        }
        bound(lines)
        lines
    }

    /** Profile ids are hashed into file names: no account id sits in a file name. */
    private fun fileOf(profile: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(profile.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, PREFIX + digest.take(32) + SUFFIX)
    }

    companion object {
        private const val HEADER = "kleer-viewing-log 1"
        private const val PREFIX = "profile-"
        private const val SUFFIX = ".tsv"
        private const val DAY_MS = 86_400_000L
        @Volatile private var shared: ViewingLog? = null
        /** The app's one log, in its private files (never backed up as shared storage). */
        fun get(context: android.content.Context): ViewingLog = shared ?: synchronized(this) {
            shared ?: ViewingLog(File(context.filesDir, "viewing-log")).also { shared = it }
        }
        internal fun installForTests(log: ViewingLog?) { shared = log }
    }
}
