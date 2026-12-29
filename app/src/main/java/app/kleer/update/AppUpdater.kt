package app.kleer.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class UpdatePhase { IDLE, DOWNLOADING, VERIFYING, READY, ERROR }

data class UpdateState(val checking: Boolean = false, val available: ReleaseInfo? = null,
    val phase: UpdatePhase = UpdatePhase.IDLE, val progress: Float = 0f, val message: String = "",
    val automatic: Boolean = true, val installedVersion: String = "", val supported: Boolean = true,
    val signingProblem: String? = null)

private class SigningMismatch(message: String) : IllegalStateException(message)

/** Another check can update the release notes without changing the APK we already inspected. */
internal fun UpdateState.checkedRelease(info: ReleaseInfo?, installed: Set<String>?, manual: Boolean): UpdateState {
    val sameApk = info != null && info.sha256 == available?.sha256
    val problem = signingProblem?.takeIf { sameApk } ?: info?.let { AppUpdater.releaseSigningProblem(installed) }
    val keepDownload = sameApk && problem == null
    return copy(available = info, signingProblem = problem, phase = if (keepDownload) phase else UpdatePhase.IDLE,
        progress = if (keepDownload) progress else 0f, message = if (manual && info == null) "Kleer is up to date." else "")
}

/**
 * In-app updates from Kleer's GitHub releases, like Sonder's: a daily check of the latest release when the app comes to
 * the front, and on request from Settings. The APK is downloaded into the app's cache, checked against GitHub's
 * SHA-256, its package, version and signing certificate, and handed to Android's installer, which asks to confirm.
 * Debuggable builds never update themselves.
 */
class AppUpdater private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val installed = context.packageManager.getPackageInfo(context.packageName, 0)
    private val installedCode = installed.longVersionCode
    private val mutable = MutableStateFlow(UpdateState(automatic = prefs.getBoolean(AUTOMATIC, true),
        installedVersion = installed.versionName.orEmpty().substringBefore("-dev").ifBlank { "0.0.0" }, supported = !debuggable))
    val state: StateFlow<UpdateState> = mutable.asStateFlow()
    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    private val sheet = MutableStateFlow(false)
    /** Whether the update card is open; one card serves the automatic prompt and Settings. */
    val sheetOpen: StateFlow<Boolean> = sheet.asStateFlow()
    fun openSheet() { if (mutable.value.available != null) sheet.value = true }
    fun closeSheet() { sheet.value = false }
    /** Opens the card the first time a release is found, and never again for that release. */
    fun promptOnce(info: ReleaseInfo) {
        if (prefs.getString(PROMPTED, null) == info.version) return
        prefs.edit().putString(PROMPTED, info.version).apply()
        sheet.value = true
    }

    private fun file() = File(context.cacheDir, "updates/kleer-update.apk")

    fun automatic(enabled: Boolean) {
        prefs.edit().putBoolean(AUTOMATIC, enabled).apply()
        mutable.value = mutable.value.copy(automatic = enabled)
    }

    /** The app came to the front: check at most once a day, when automatic checks are on. */
    @Synchronized fun foreground() {
        if (debuggable || !mutable.value.automatic) return
        if (System.currentTimeMillis() - prefs.getLong(CHECKED, 0) > DAY_MS) check(manual = false)
    }

    @Synchronized fun check(manual: Boolean = true) {
        if (checkJob?.isActive == true || mutable.value.phase in BUSY) return
        if (debuggable) {
            mutable.value = mutable.value.copy(message = "This is a development build. Updates come to builds installed from GitHub releases.")
            return
        }
        mutable.value = mutable.value.copy(checking = true, message = "")
        checkJob = scope.launch {
            try {
                val info = fetchLatest()
                // A sideloaded build may use a different key. Check before offering a large download.
                val signers = info?.let { installedSigners(context) }
                prefs.edit().putLong(CHECKED, System.currentTimeMillis()).apply()
                mutable.value = mutable.value.checkedRelease(info, signers, manual)
                if (manual && info != null) sheet.value = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mutable.value = mutable.value.copy(message = if (manual) e.message ?: "Could not check for updates." else "")
                // A failed automatic check tries again in about an hour rather than tomorrow.
                if (!manual) prefs.edit().putLong(CHECKED, System.currentTimeMillis() - DAY_MS + HOUR_MS).apply()
            } finally { mutable.value = mutable.value.copy(checking = false) }
        }
    }

    private fun fetchLatest(): ReleaseInfo? {
        val connection = URL(ReleaseInfo.API).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000; connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "Kleer/${mutable.value.installedVersion}")
            val code = connection.responseCode
            if (code == 404) return null
            check(code == 200) {
                if (code == 403 || code == 429) "GitHub is limiting update checks. Try again later." else "Could not check for updates. Try again later."
            }
            val bytes = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer); if (count < 0) break
                    check(output.size() + count <= 1_000_000) { "Release response is too large." }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            return ReleaseInfo.parse(bytes.toString(Charsets.UTF_8), installedCode)
        } finally { connection.disconnect() }
    }

    @Synchronized fun download() {
        if (debuggable || mutable.value.checking || mutable.value.signingProblem != null || downloadJob?.isActive == true ||
            mutable.value.phase in BUSY + UpdatePhase.READY) return
        val info = mutable.value.available ?: return
        mutable.value = mutable.value.copy(phase = UpdatePhase.DOWNLOADING, progress = 0f, message = "")
        downloadJob = scope.launch {
            val target = file()
            try {
                ReleaseInfo.validate(info)
                target.parentFile?.mkdirs(); target.delete()
                val connection = URL(info.url).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = 15_000; connection.readTimeout = 30_000
                    connection.setRequestProperty("User-Agent", "Kleer/${mutable.value.installedVersion}")
                    check(connection.responseCode == 200) { "Download failed. Check the connection and try again." }
                    connection.inputStream.use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(65_536); var total = 0L
                            while (true) {
                                ensureActive()
                                val count = input.read(buffer); if (count < 0) break
                                total += count
                                check(total <= info.size) { "Update size doesn't match the release." }
                                output.write(buffer, 0, count)
                                mutable.value = mutable.value.copy(progress = (total.toFloat() / info.size).coerceIn(0f, 1f))
                            }
                        }
                    }
                } finally { connection.disconnect() }
                mutable.value = mutable.value.copy(phase = UpdatePhase.VERIFYING)
                verify(context, target, info)
                ensureActive()
                mutable.value = mutable.value.copy(phase = UpdatePhase.READY, progress = 1f)
            } catch (e: CancellationException) { target.delete(); throw e }
            catch (e: SigningMismatch) {
                target.delete()
                mutable.value = mutable.value.copy(phase = UpdatePhase.IDLE, progress = 0f, signingProblem = e.message)
            }
            catch (e: Exception) {
                target.delete()
                mutable.value = mutable.value.copy(phase = UpdatePhase.ERROR,
                    message = e.message?.takeIf { it.endsWith('.') } ?: "Download failed. Check the connection and try again.")
            }
        }
    }

    fun cancel() {
        downloadJob?.cancel(); downloadJob = null; file().delete()
        mutable.value = mutable.value.copy(phase = UpdatePhase.IDLE, progress = 0f, message = "")
    }

    /**
     * Opens Android's installer for the downloaded update. When Kleer may not install apps yet, opens the screen that
     * allows it instead (where the device has one); the person comes back and presses Install again.
     */
    suspend fun install(launch: (Intent) -> Unit) = withContext(Dispatchers.IO) {
        val info = mutable.value.available ?: error("Check for updates first.")
        check(mutable.value.phase == UpdatePhase.READY) { "Download the update first." }
        try { verify(context, file(), info) }
        catch (e: SigningMismatch) {
            file().delete()
            mutable.value = mutable.value.copy(phase = UpdatePhase.IDLE, progress = 0f, signingProblem = e.message)
            return@withContext
        }
        val installer = Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.updates", file()), APK_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        withContext(Dispatchers.Main) {
            if (!context.packageManager.canRequestPackageInstalls()) {
                val allow = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                try { launch(allow); return@withContext } catch (_: ActivityNotFoundException) {}
            }
            // Some TVs have no screen for the permission; their installer asks for it itself.
            try { launch(installer) }
            catch (_: ActivityNotFoundException) { error("This device has no app installer Kleer can open.") }
        }
    }

    companion object {
        const val INSTALL_HINT = "Updates come from Kleer's releases on GitHub. Android asks before installing one."
        const val AUTOMATIC_HINT = "Once a day when Kleer opens"
        private const val AUTOMATIC = "automatic"
        private const val CHECKED = "checked"
        private const val PROMPTED = "prompted"
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        private const val HOUR_MS = 60 * 60 * 1000L
        private const val APK_TYPE = "application/vnd.android.package-archive"
        // The release workflow pins this exact certificate. Preflight only, never a substitute for verifying the APK.
        private const val RELEASE_SIGNER = "f9219fe6ac028d8214a1b77b49733bbb673574733c0dd0cf96188ebc70e87527"
        private val BUSY = setOf(UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING)

        @Volatile private var instance: AppUpdater? = null
        fun get(context: Context): AppUpdater =
            instance ?: synchronized(this) { instance ?: AppUpdater(context.applicationContext).also { instance = it } }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(65_536)
                while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Throws unless [file] is exactly [info]'s APK: a newer Kleer signed with the installed app's certificate. */
        fun verify(context: Context, file: File, info: ReleaseInfo) {
            ReleaseInfo.validate(info)
            check(file.length() == info.size) { "Update size doesn't match the release." }
            check(sha256(file) == info.sha256) { "Update checksum doesn't match. Download it again." }
            val pm = context.packageManager
            val archive = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: error("This update is not a valid app.")
            val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            check(archive.packageName == context.packageName && archive.longVersionCode > installed.longVersionCode &&
                archive.versionName == info.version) { "This download is not a newer Kleer release." }
            val expected = installedSigners(context, installed) ?: error("Kleer couldn't read its own signing key.")
            // Some Android builds leave an archive's signingInfo empty; GET_SIGNATURES reads the same certificate.
            @Suppress("DEPRECATION")
            val actual = signers(archive) ?: pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES)?.let(::signers)
            // Unreadable here is not proof of a mismatch: Android's installer checks the key itself and refuses a
            // different one, so the person still gets a clear answer from it.
            if (actual != null) signerMismatch(expected, actual)?.let { throw SigningMismatch(it) }
        }

        @Suppress("DEPRECATION")
        private fun installedSigners(context: Context, info: android.content.pm.PackageInfo =
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)): Set<String>? =
            signers(info) ?: signers(context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES))

        internal fun releaseSigningProblem(installed: Set<String>?): String? =
            installed?.takeIf { it.isNotEmpty() }?.let { signerMismatch(it, setOf(RELEASE_SIGNER)) }

        /** SHA-256 fingerprints (hex) of the certificates [info] was signed with, or null when Android didn't say. */
        @Suppress("DEPRECATION")
        private fun signers(info: android.content.pm.PackageInfo): Set<String>? =
            (info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: info.signatures)?.takeIf { it.isNotEmpty() }
                ?.map { fingerprint(it.toByteArray()) }?.toSet()

        fun fingerprint(certificate: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it) }

        /**
         * Why an update signed with [update] can't replace an app signed with [installed], or null when the keys
         * match. The short fingerprints tell which build is on the device (every GitHub release is signed f9219fe6).
         */
        fun signerMismatch(installed: Set<String>, update: Set<String>): String? =
            if (installed == update) null
            else "Android cannot install this update over your copy of Kleer. The signing keys differ (update " +
                update.joinToString("/") { it.take(8) } + ", installed " + installed.joinToString("/") { it.take(8) } +
                "). Use an update from the same source as your installed copy. Uninstalling Kleer deletes data stored only on this device."
    }
}
